package by.beloil.ai.mdm.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.util.List;

/**
 * Structured JSON response returned by the Ollama LLM verifier.
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class VerificationBatchResponse {

    @JsonProperty("decisions")
    private List<DecisionItem> decisions = List.of();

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

        /** Brief explanation of the decision for audit/debugging. */
        @JsonProperty("reason")
        private String reason;
    }
}
