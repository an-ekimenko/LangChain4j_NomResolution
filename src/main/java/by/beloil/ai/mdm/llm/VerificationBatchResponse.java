package by.beloil.ai.mdm.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.List;

/**
 * Structured JSON response returned by the Ollama LLM verifier.
 *
 * <pre>
 * Expected JSON payload:
 * {
 *   "decisions": [
 *     {
 *       "item_index": 1,
 *       "selected_candidate": 1,
 *       "verdict": "MATCH"
 *     }
 *   ]
 * }
 * </pre>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class VerificationBatchResponse {

    /**
     * List of per-item verification decisions corresponding to the input batch.
     */
    @JsonProperty("decisions")
    private List<DecisionItem> decisions = List.of();

    /**
     * Single nomenclature item verification decision produced by the LLM judge.
     */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DecisionItem {

        /** 1-based item index from the input prompt. */
        @JsonProperty("item_index")
        private int itemIndex;

        /**
         * 1-based candidate index chosen from the provided list, or {@code 0} if none match.
         */
        @JsonProperty("selected_candidate")
        private int selectedCandidate;

        /**
         * Verification verdict: {@code MATCH}, {@code UNCERTAIN}, or {@code NO_MATCH}.
         */
        @JsonProperty("verdict")
        private String verdict;

        /** Brief optional explanation of the decision for audit/debugging. */
        @JsonProperty("reason")
        private String reason;
    }
}

