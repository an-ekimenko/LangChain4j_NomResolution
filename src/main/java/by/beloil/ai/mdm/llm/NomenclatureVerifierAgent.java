package by.beloil.ai.mdm.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * LLM-as-a-Judge verifier that evaluates top-K retrieved candidates for unnormalized nomenclature items
 * and returns structured match decisions in compact JSON format.
 *
 * <pre>
 * Verdict taxonomy:
 *   - MATCH     : exact product, grade, dimensions, and packaging equivalence (selected_candidate >= 1)
 *   - UNCERTAIN : plausible match lacking complete attributes; routed to NEEDS_REVIEW quarantine
 *   - NO_MATCH  : no valid canonical match among candidates (selected_candidate = 0)
 * </pre>
 */
@Slf4j
@Singleton
@RequiredArgsConstructor(onConstructor_ = @Inject)
public class NomenclatureVerifierAgent {

    private static final String SYSTEM_PROMPT = """
            Ты — строгий эксперт по нормализации справочников MDM (сопутствующие товары на АЗС, нефтепродукты/ГСМ).
            Твоя задача: для каждой исходной учетной позиции выбрать ровно одного точного эталонного кандидата из её пронумерованного списка.
            ЖЕСТКИЕ ПРАВИЛА СОПОСТАВЛЕНИЯ:
            1. Ставь совпадение ТОЛЬКО если исходная позиция и кандидат обозначают абсолютно один и тот же товар, марку, модель, типоразмер, фасовку (вес/объем) и технические характеристики.
            2. НИКОГДА не объединяй позиции с разными физическими размерами, резьбой, напряжением, весом, объемом или маркой топлива (например: М12 != М16, 100 г != 200 г, АИ-92 != АИ-95).
            3. НИКОГДА не сопоставляй тару, упаковку, этикетки, контрэтикетки, наклейки или комплектующие с самим товаром (например: «Контрэтикетка Керосин 200 л», «Этикетка...», «Канистра из-под...» != «Керосин КО-200л.»).
            4. Допустимы незначительные суффиксы варианта поставщика/упаковки в идентичном артикуле товара (например: «арт. № DC108-72» и «арт. № DC108-35»), если все остальные атрибуты продукта совпадают.
            5. Допустимы разный порядок слов, общепринятые сокращения («неочищ.» = «неочищенный», «т/м» = «ТМ», «оцинк.» = «оцинкованный») и незначительные опечатки при совпадении всех технических параметров.
            6. Код или группу классификатора (CGI) используй как вспомогательную подсказку, но не как безусловное доказательство.

            ПРАВИЛА ФОРМИРОВАНИЯ ВЕРДИКТА:
            - Кандидат однозначно подходит -> verdict = "MATCH", selected_candidate = <номер кандидата с 1>.
            - Кандидат близок, но есть сомнения или не хватает ключевых характеристик для 100% уверенности -> verdict = "UNCERTAIN", selected_candidate = <номер ближайшего кандидата>.
            - Ни один кандидат не соответствует исходной позиции -> verdict = "NO_MATCH", selected_candidate = 0.

            Отвечай ТОЛЬКО валидным JSON, строго по схеме:
            {
              "decisions": [
                {
                  "item_index": 1,
                  "selected_candidate": 1,
                  "verdict": "MATCH"
                }
              ]
            }
            """;

    private final ChatLanguageModel chatModel;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * Evaluates a batch of nomenclature items against their retrieved candidates using the LLM.
     *
     * @param requests batch of items to verify (keep size aligned with {@code llm.batch_size}, e.g., 5)
     * @return map from {@code itemIndex} to the LLM's {@link VerificationBatchResponse.DecisionItem}
     */
    public Map<Integer, VerificationBatchResponse.DecisionItem> verifyBatch(List<VerificationRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return Collections.emptyMap();
        }

        String userPrompt = buildUserPrompt(requests);
        ChatResponse response = chatModel.chat(
                SystemMessage.from(SYSTEM_PROMPT),
                UserMessage.from(userPrompt)
        );

        String rawJson = response.aiMessage().text();
        return parseResponse(rawJson, requests);
    }

    private String buildUserPrompt(List<VerificationRequest> requests) {
        StringBuilder sb = new StringBuilder(requests.size() * 256);
        sb.append("Evaluate the following nomenclature items:\n\n");

        for (VerificationRequest req : requests) {
            sb.append("ITEM ").append(req.itemIndex()).append(": \"")
              .append(sanitizeForPrompt(req.rawName())).append("\"");
            if (req.rawCgi() != null && !req.rawCgi().isBlank()) {
                sb.append(" [CGI: ").append(sanitizeForPrompt(req.rawCgi())).append("]");
            }
            sb.append("\nCandidates:\n");

            var candidates = req.candidates();
            for (int i = 0; i < candidates.size(); i++) {
                var c = candidates.get(i);
                sb.append("  ").append(i + 1).append(". [")
                  .append(c.catalogType()).append("] ")
                  .append(sanitizeForPrompt(c.canonicalName()));
                if (c.cgi() != null && !c.cgi().isBlank()) {
                    sb.append(" (CGI: ").append(sanitizeForPrompt(c.cgi())).append(")");
                }
                sb.append(String.format(" [score=%.2f]%n", c.score()));
            }
            sb.append("\n");
        }

        return sb.toString();
    }

    /**
     * Sanitizes raw text before embedding it into an LLM prompt to prevent JSON breakage and prompt injection.
     *
     * <pre>
     * Why this is critical:
     *   Raw 1C accounting names often contain unescaped double quotes (e.g., Заготовки из кладовки с/в "...),
     *   backslashes (e.g., б\у, с\в), or line breaks. Small local models like qwen2.5:7b tend to echo those
     *   characters verbatim inside JSON strings without escaping, breaking JSON syntax and causing parser failures.
     * </pre>
     *
     * @param text raw string from 1C / database (nullable)
     * @return single-line string with quotes and backslashes neutralized, or empty string if {@code null}
     */
    private static String sanitizeForPrompt(String text) {
        if (text == null) {
            return "";
        }
        // Neutralize double quotes and backslashes so echoed substrings cannot break JSON string literals,
        // and flatten newlines/tabs to preserve prompt structure
        return text.replace('"', '\'')
                   .replace('\\', '/')
                   .replace('\n', ' ')
                   .replace('\r', ' ')
                   .replace('\t', ' ')
                   .trim();
    }

    private Map<Integer, VerificationBatchResponse.DecisionItem> parseResponse(
            String rawJson,
            List<VerificationRequest> requests
    ) {
        if (rawJson == null || rawJson.isBlank()) {
            log.warn("LLM returned empty response for batch of {} items", requests.size());
            return Collections.emptyMap();
        }

        try {
            VerificationBatchResponse parsed = objectMapper.readValue(rawJson, VerificationBatchResponse.class);
            if (parsed == null || parsed.getDecisions() == null) {
                return Collections.emptyMap();
            }

            Map<Integer, VerificationRequest> requestByIndex = new HashMap<>(requests.size());
            for (VerificationRequest req : requests) {
                requestByIndex.put(req.itemIndex(), req);
            }

            Map<Integer, VerificationBatchResponse.DecisionItem> result = new HashMap<>(parsed.getDecisions().size());
            for (VerificationBatchResponse.DecisionItem item : parsed.getDecisions()) {
                VerificationRequest req = requestByIndex.get(item.getItemIndex());
                if (req == null) {
                    continue;
                }
                // Guard against out-of-bounds candidate index hallucinated by the LLM
                int selected = item.getSelectedCandidate();
                if (selected < 0 || selected > req.candidates().size()) {
                    log.warn("LLM returned out-of-range selected_candidate={} for item '{}'. Downgrading to NO_MATCH.",
                            selected, req.rawName());
                    item.setSelectedCandidate(0);
                    item.setVerdict("NO_MATCH");
                }
                result.put(item.getItemIndex(), item);
            }
            return result;
        } catch (JsonProcessingException e) {
            log.error("Failed to parse LLM JSON response: {}", rawJson, e);
            return Collections.emptyMap();
        }
    }
}

