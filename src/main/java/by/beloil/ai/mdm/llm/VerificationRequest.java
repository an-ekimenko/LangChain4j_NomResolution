package by.beloil.ai.mdm.llm;

import by.beloil.ai.mdm.retrieval.CandidateMatch;

import java.util.List;

/**
 * Input item sent to the LLM verifier containing the raw nomenclature name,
 * optional CGI code, and top-K pre-filtered reference candidates.
 */
public record VerificationRequest(
        int itemIndex,
        String rawName,
        String rawCgi,
        List<CandidateMatch> candidates
) {}
