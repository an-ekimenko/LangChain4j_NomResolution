package by.beloil.ai.mdm.service;

import by.beloil.ai.mdm.config.AppConfig;
import by.beloil.ai.mdm.llm.NomenclatureVerifierAgent;
import by.beloil.ai.mdm.llm.VerificationBatchResponse;
import by.beloil.ai.mdm.llm.VerificationRequest;
import by.beloil.ai.mdm.model.CanonicalGoodsItem;
import by.beloil.ai.mdm.model.CanonicalOilItem;
import by.beloil.ai.mdm.model.DictionaryStatus;
import by.beloil.ai.mdm.model.NomenclatureDictEntity;
import by.beloil.ai.mdm.model.RawNomenclatureItem;
import by.beloil.ai.mdm.repository.NomenclatureRepository;
import by.beloil.ai.mdm.retrieval.CandidateMatch;
import by.beloil.ai.mdm.retrieval.CatalogType;
import by.beloil.ai.mdm.retrieval.NomenclatureIndex;
import by.beloil.ai.mdm.retrieval.TextNormalizer;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import by.beloil.ai.mdm.retrieval.QdrantSemanticRetriever;


/**
 * End-to-end orchestration pipeline for normalizing raw 1C nomenclature items
 * against canonical goods and fuel dictionaries.
 *
 * <pre>
 * Resolution pipeline stages:
 *   1. Reference Indexing : loads goods & active fuel catalogs into {@link NomenclatureIndex}
 *   2. Fast-Path A        : rejects queries with no candidates >= {@code needs_review_min_score}
 *   3. Fast-Path B        : auto-verifies exact normalized matches (score == 1.0) after guardrail check
 *   4. Stage C (LLM Judge): batches borderline items to {@link NomenclatureVerifierAgent} (JSON mode)
 *                           with batch-level {@code NEEDS_REVIEW} fallback on parse/inference failures
 *   5. Guardrails & Save  : blocks packaging/label collisions and persists transactional checkpoints
 * </pre>
 */
@Slf4j
@Singleton
@RequiredArgsConstructor(onConstructor_ = @Inject)
public class NomenclatureResolutionService {
	
	

    /** Maximum column length of {@code Name} in {@code dbo.MDM_Nomenclature_Dictionary}. */
    private static final int MAX_NAME_LENGTH = 100;

    /** Stemmed markers indicating labels, packaging, or container accessories rather than the contained product. */
    private static final Set<String> PACKAGING_OR_LABEL_MARKERS = Set.of(
            "этикетк", "контрэтикетк", "наклейк", "стикер",
            "ярлык", "бирк", "крышк", "пробк", "коробк", "упаковк"
    );

    private final TextNormalizer markerNormalizer = new TextNormalizer();

    private final AppConfig appConfig;
    private final NomenclatureRepository repository;
    private final NomenclatureIndex nomenclatureIndex;
    private final QdrantSemanticRetriever qdrantRetriever;
    private final NomenclatureVerifierAgent verifierAgent;


    /**
     * Executes the full nomenclature entity resolution pipeline.
     *
     * @param incrementalOnly {@code true} for incremental 32-hour delta view; {@code false} for full historical backlog
     * @return total number of dictionary records persisted to {@code dbo.MDM_Nomenclature_Dictionary}
     */
    public int execute(boolean incrementalOnly) {
        // 1. Load canonical reference catalogs and build in-memory & vector search indexes
        List<CanonicalGoodsItem> goods = repository.loadAllCanonicalGoods();
        List<CanonicalOilItem> oils = repository.loadAllCanonicalOil();
        nomenclatureIndex.build(goods, oils);
        qdrantRetriever.syncCatalogIfNeeded(goods, oils);

        if (nomenclatureIndex.size() == 0) {
            log.warn("Reference dictionaries are empty. Aborting resolution pipeline.");
            return 0;
        }

        // 2. Load unprocessed unnormalized items
        List<RawNomenclatureItem> rawItems = repository.loadUnprocessedNomenclature(incrementalOnly);
        log.info("Loaded {} unprocessed nomenclature items (incrementalOnly={})", rawItems.size(), incrementalOnly);

        if (rawItems.isEmpty()) {
            return 0;
        }

        var cfg = appConfig.getNomenclature();
        int topK = cfg.getMatching().getTopKCandidates();
        double autoVerifyMinScore = cfg.getMatching().getAutoVerifyMinScore();
        double needsReviewMinScore = cfg.getMatching().getNeedsReviewMinScore();
        int dbCheckpointSize = Math.max(1, cfg.getMatching().getDbCheckpointSize());
        int llmBatchSize = Math.max(1, cfg.getLlm().getBatchSize());

        List<NomenclatureDictEntity> pendingDbBatch = new ArrayList<>(dbCheckpointSize);
        List<PendingLlmItem> pendingLlmQueue = new ArrayList<>(llmBatchSize);

        int totalSaved = 0;
        int fastExactCount = 0;
        int fastRejectedCount = 0;
        int llmVerifiedCount = 0;

        for (RawNomenclatureItem raw : rawItems) {
            String name = raw.name();
            if (name == null || name.isBlank()) {
                continue;
            }
            if (name.length() > MAX_NAME_LENGTH) {
                log.warn("Skipping nomenclature item exceeding {} chars (len={}): '{}'",
                        MAX_NAME_LENGTH, name.length(), name);
                continue;
            }

            List<CandidateMatch> candidates = retrieveHybridCandidates(name, raw.cgi(), topK);

            // Fast-path A: No candidates above minimum threshold -> immediate REJECTED without LLM call
            if (candidates.isEmpty() || candidates.get(0).score() < needsReviewMinScore) {
                pendingDbBatch.add(NomenclatureDictEntity.rejected(name));
                fastRejectedCount++;
            }
            // Fast-path B: Exact normalized match (score == 1.0) -> immediate AUTO_VERIFIED without LLM call
            else if (candidates.get(0).score() >= 0.9999) {
                CandidateMatch exactCandidate = candidates.get(0);
                if (hasPackagingOrLabelConflict(name, exactCandidate.canonicalName())) {
                    log.warn("Guardrail blocked exact match due to packaging/label conflict: '{}' -> '{}'",
                            name, exactCandidate.canonicalName());
                    pendingDbBatch.add(NomenclatureDictEntity.rejected(name));
                    fastRejectedCount++;
                } else {
                    pendingDbBatch.add(toEntity(name, exactCandidate, DictionaryStatus.AUTO_VERIFIED));
                    fastExactCount++;
                }
            }
            // Stage C: Enqueue for LLM-as-a-Judge verification
            else {
                pendingLlmQueue.add(new PendingLlmItem(name, raw.cgi(), candidates));
                if (pendingLlmQueue.size() >= llmBatchSize) {
                    List<NomenclatureDictEntity> llmResolved = processLlmBatch(pendingLlmQueue, autoVerifyMinScore);
                    pendingDbBatch.addAll(llmResolved);
                    llmVerifiedCount += llmResolved.size();
                    pendingLlmQueue.clear();
                }
            }

            // Periodic checkpoint flush to database
            if (pendingDbBatch.size() >= dbCheckpointSize) {
                totalSaved += repository.saveResolvedBatch(List.copyOf(pendingDbBatch));
                pendingDbBatch.clear();
                log.info("Checkpoint progress: {} records saved (exact={}, llm={}, fastRejected={})",
                        totalSaved, fastExactCount, llmVerifiedCount, fastRejectedCount);
            }
        }

        // Flush remaining LLM queue items
        if (!pendingLlmQueue.isEmpty()) {
            List<NomenclatureDictEntity> llmResolved = processLlmBatch(pendingLlmQueue, autoVerifyMinScore);
            pendingDbBatch.addAll(llmResolved);
            llmVerifiedCount += llmResolved.size();
            pendingLlmQueue.clear();
        }

        // Flush remaining DB records
        if (!pendingDbBatch.isEmpty()) {
            totalSaved += repository.saveResolvedBatch(pendingDbBatch);
            pendingDbBatch.clear();
        }

        log.info("Resolution completed. Total saved: {} (exact={}, llm={}, fastRejected={})",
                totalSaved, fastExactCount, llmVerifiedCount, fastRejectedCount);
        return totalSaved;
    }

    private List<NomenclatureDictEntity> processLlmBatch(
            List<PendingLlmItem> batch,
            double autoVerifyMinScore
    ) {
        List<VerificationRequest> requests = new ArrayList<>(batch.size());
        for (int i = 0; i < batch.size(); i++) {
            PendingLlmItem item = batch.get(i);
            requests.add(new VerificationRequest(i + 1, item.rawName(), item.rawCgi(), item.candidates()));
        }

        Map<Integer, VerificationBatchResponse.DecisionItem> decisions;
        try {
            decisions = verifierAgent.verifyBatch(requests);
        } catch (Exception e) {
            log.error("LLM batch verification failed for {} items. Falling back to NEEDS_REVIEW.", batch.size(), e);
            decisions = Map.of();
        }

        // Batch-level fallback when LLM failed or returned unparseable JSON: quarantine top-1 candidate for manual review
        if (decisions.isEmpty()) {
            log.warn("Empty or unparseable LLM decisions for batch of {} items. Routing to NEEDS_REVIEW.", batch.size());
            List<NomenclatureDictEntity> fallback = new ArrayList<>(batch.size());
            for (PendingLlmItem item : batch) {
                CandidateMatch top = item.candidates().get(0);
                if (hasPackagingOrLabelConflict(item.rawName(), top.canonicalName())) {
                    fallback.add(NomenclatureDictEntity.rejected(item.rawName()));
                } else {
                    fallback.add(toEntity(item.rawName(), top, DictionaryStatus.NEEDS_REVIEW));
                }
            }
            return fallback;
        }

        List<NomenclatureDictEntity> resolved = new ArrayList<>(batch.size());

        for (int i = 0; i < batch.size(); i++) {
            int itemIndex = i + 1;
            PendingLlmItem item = batch.get(i);
            VerificationBatchResponse.DecisionItem decision = decisions.get(itemIndex);

            if (decision == null
                    || decision.getSelectedCandidate() <= 0
                    || decision.getSelectedCandidate() > item.candidates().size()) {
                resolved.add(NomenclatureDictEntity.rejected(item.rawName()));
                continue;
            }

            CandidateMatch chosen = item.candidates().get(decision.getSelectedCandidate() - 1);

            if (hasPackagingOrLabelConflict(item.rawName(), chosen.canonicalName())) {
                log.warn("Guardrail blocked LLM match due to packaging/label conflict: '{}' -> '{}'",
                        item.rawName(), chosen.canonicalName());
                resolved.add(NomenclatureDictEntity.rejected(item.rawName()));
                continue;
            }

            String verdict = decision.getVerdict() != null
                    ? decision.getVerdict().trim().toUpperCase(Locale.ROOT)
                    : "UNCERTAIN";

            DictionaryStatus status = switch (verdict) {
                case "MATCH" -> (chosen.score() >= autoVerifyMinScore)
                        ? DictionaryStatus.AUTO_VERIFIED
                        : DictionaryStatus.NEEDS_REVIEW;
                case "UNCERTAIN" -> DictionaryStatus.NEEDS_REVIEW;
                default -> DictionaryStatus.REJECTED;
            };

            if (status == DictionaryStatus.REJECTED) {
                resolved.add(NomenclatureDictEntity.rejected(item.rawName()));
            } else {
                resolved.add(toEntity(item.rawName(), chosen, status));
            }
        }
        return resolved;
    }

    private NomenclatureDictEntity toEntity(String rawName, CandidateMatch match, DictionaryStatus status) {
        String safeCandidateName = truncateToMax(match.canonicalName(), MAX_NAME_LENGTH);
        if (match.catalogType() == CatalogType.OIL) {
            return NomenclatureDictEntity.forOil(rawName, (int) match.id(), safeCandidateName, status);
        }
        return NomenclatureDictEntity.forGoods(rawName, match.id(), safeCandidateName, status);
    }

    private static String truncateToMax(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() > maxLen ? value.substring(0, maxLen) : value;
    }

    /**
     * Returns {@code true} if one string explicitly refers to packaging, a label, or a cap/lid
     * while the other does not (e.g., "Контрэтикетка Керосин 200 л" vs "Керосин КО-200л.").
     *
     * @param rawName       unnormalized source nomenclature name
     * @param candidateName canonical candidate name
     * @return {@code true} if packaging/label markers differ between the two names
     */
    private boolean hasPackagingOrLabelConflict(String rawName, String candidateName) {
        Set<String> rawMarkers = extractMarkers(rawName);
        Set<String> candMarkers = extractMarkers(candidateName);
        return !rawMarkers.equals(candMarkers);
    }

    private Set<String> extractMarkers(String text) {
        if (text == null || text.isBlank()) {
            return Set.of();
        }
        List<String> tokens = markerNormalizer.tokenize(text);
        Set<String> found = new HashSet<>();
        for (String token : tokens) {
            if (PACKAGING_OR_LABEL_MARKERS.contains(token)) {
                found.add(token);
            }
        }
        return found;
    }

    private record PendingLlmItem(
            String rawName,
            String rawCgi,
            List<CandidateMatch> candidates
    ) {}
    
    private List<CandidateMatch> retrieveHybridCandidates(String rawName, String rawCgi, int topK) {
        List<CandidateMatch> sparse = nomenclatureIndex.findTopCandidates(rawName, rawCgi, topK);

        // Preserve O(1) exact normalized match fast-path
        if (!sparse.isEmpty() && sparse.get(0).score() >= 0.9999) {
            return sparse;
        }

        List<CandidateMatch> dense = qdrantRetriever.search(rawName, topK);
        if (dense.isEmpty()) {
            return sparse;
        }

        double denseWeight = appConfig.getNomenclature().getQdrant().getDenseWeight();
        double sparseWeight = 1.0 - denseWeight;

        Map<String, CandidateMatch> sparseMap = new java.util.LinkedHashMap<>();
        for (CandidateMatch s : sparse) {
            sparseMap.put(s.catalogType().name() + ":" + s.id(), s);
        }

        Map<String, CandidateMatch> denseMap = new java.util.LinkedHashMap<>();
        for (CandidateMatch d : dense) {
            denseMap.put(d.catalogType().name() + ":" + d.id(), d);
        }

        java.util.Set<String> allKeys = new java.util.LinkedHashSet<>();
        allKeys.addAll(sparseMap.keySet());
        allKeys.addAll(denseMap.keySet());

        List<CandidateMatch> merged = new ArrayList<>(allKeys.size());
        for (String key : allKeys) {
            CandidateMatch s = sparseMap.get(key);
            CandidateMatch d = denseMap.get(key);

            double finalScore;
            CandidateMatch base;
            if (s != null && d != null) {
                // Present in both sparse and dense retrieval -> weighted hybrid fusion
                finalScore = Math.min(1.0, (s.score() * sparseWeight) + (d.score() * denseWeight));
                base = s;
            } else if (s != null) {
                // Found only in sparse lexical index (e.g., rare SKU/code) -> preserve sparse score
                finalScore = s.score();
                base = s;
            } else {
                // Found only in dense vector search (e.g., pure synonym) -> preserve semantic score
                finalScore = d.score();
                base = d;
            }

            merged.add(new CandidateMatch(
                    base.catalogType(), base.id(), base.canonicalName(), base.cgi(), finalScore));
        }

        merged.sort(java.util.Comparator.comparingDouble(CandidateMatch::score).reversed());
        return merged.size() > topK ? merged.subList(0, topK) : merged;
    }


}
