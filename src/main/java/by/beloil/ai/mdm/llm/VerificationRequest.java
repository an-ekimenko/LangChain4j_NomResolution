package by.beloil.ai.mdm.llm;

import by.beloil.ai.mdm.retrieval.CandidateMatch;

import java.util.List;

/**
 * Input item sent to the LLM verifier containing the raw nomenclature name,
 * optional CGI code, and top-K pre-filtered reference candidates.
 *
 * @param itemIndex  1-based batch sequence index used to correlate LLM decisions back to input items
 * @param rawName    unnormalized source nomenclature name from 1C ERP staging
 * @param rawCgi     optional classifier group index code from source records (may be {@code null})
 * @param candidates top-K canonical matches retrieved by the hybrid search stage
 */
public record VerificationRequest(
        int itemIndex,
        String rawName,
        String rawCgi,
        List<CandidateMatch> candidates
) {}
