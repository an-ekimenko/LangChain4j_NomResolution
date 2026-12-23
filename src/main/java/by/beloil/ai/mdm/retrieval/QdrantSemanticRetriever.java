package by.beloil.ai.mdm.retrieval;

import by.beloil.ai.mdm.config.AppConfig;
import by.beloil.ai.mdm.model.CanonicalGoodsItem;
import by.beloil.ai.mdm.model.CanonicalOilItem;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import io.qdrant.client.grpc.Collections;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.grpc.Points.PointId;

import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/**
 * Dense semantic retriever backed by Docker Qdrant and local Ollama embeddings.
 *
 * <pre>
 * Key design guarantees:
 *   - Deterministic point IDs ({@code UUID.nameUUIDFromBytes("GOODS:123")}) prevent duplicate vectors on re-runs
 *   - Auto-provisions the Qdrant Cosine collection on first startup if missing
 *   - Graceful degradation: logs warnings and returns empty results if Qdrant/Ollama embeddings are unreachable
 * </pre>
 */
@Slf4j
@Singleton
public class QdrantSemanticRetriever {

    private static final String META_CATALOG_TYPE = "catalog_type";
    private static final String META_ID = "id";
    private static final String META_CGI = "cgi";

    private final AppConfig appConfig;
    private final EmbeddingModel embeddingModel;
    private final EmbeddingStore<TextSegment> embeddingStore;
    private final TextNormalizer textNormalizer;

    @Inject
    public QdrantSemanticRetriever(
            AppConfig appConfig,
            EmbeddingModel embeddingModel,
            EmbeddingStore<TextSegment> embeddingStore,
            TextNormalizer textNormalizer
    ) {
        this.appConfig = appConfig;
        this.embeddingModel = embeddingModel;
        this.embeddingStore = embeddingStore;
        this.textNormalizer = textNormalizer;
    }

    /**
     * Ensures the target Qdrant collection exists and synchronizes catalog entries if missing or outdated.
     *
     * <p>Lifecycle:
     * <pre>
     * 1. Checks if dense retrieval is enabled and input catalogs are non-empty.
     * 2. Creates the Qdrant collection with Cosine distance if it does not exist yet.
     * 3. Compares existing point count against expected catalog size (accounting for skipped/blank items)
     *    to avoid redundant 20+ minute full re-indexing on every restart.
     * 4. Runs batched embedding generation and upsert with retry protection.
     * </pre>
     *
     * @param goods canonical goods items from MDM (nullable)
     * @param oils  canonical fuel/oil items from MDM (nullable)
     */
    public void syncCatalogIfNeeded(List<CanonicalGoodsItem> goods, List<CanonicalOilItem> oils) {
        var qdrantCfg = appConfig.getNomenclature().getQdrant();
        if (!qdrantCfg.isEnabled()) {
            log.info("Qdrant dense retrieval is disabled in configuration.");
            return;
        }

        long expectedTotal = (goods != null ? goods.size() : 0L) + (oils != null ? oils.size() : 0L);
        if (expectedTotal == 0) {
            log.info("No canonical catalog items provided. Skipping Qdrant synchronization.");
            return;
        }

        String collectionName = qdrantCfg.getCollectionName();
        try (QdrantClient client = new QdrantClient(
                QdrantGrpcClient.newBuilder(qdrantCfg.getHost(), qdrantCfg.getPort(), false).build())) {

            boolean exists = client.collectionExistsAsync(collectionName).get();
            if (!exists) {
                log.info("Creating Qdrant collection '{}' (dim={}, distance=Cosine)...",
                        collectionName, qdrantCfg.getVectorDimension());
                client.createCollectionAsync(
                        collectionName,
                        Collections.VectorParams.newBuilder()
                                .setSize(qdrantCfg.getVectorDimension())
                                .setDistance(Collections.Distance.Cosine)
                                .build()
                ).get();
            } else {
                long currentPoints = client.countAsync(collectionName).get();
                long minAcceptablePoints = (long) (expectedTotal * 0.995);
                if (currentPoints >= minAcceptablePoints) {
                    log.info("Qdrant collection '{}' already indexed ({}/{} points). Skipping sync.",
                            collectionName, currentPoints, expectedTotal);
                    return;
                }
                log.info("Qdrant collection '{}' has {}/{} points. Resuming incremental sync...",
                        collectionName, currentPoints, expectedTotal);
            }

            // Pass the active client down to skip already indexed point IDs before calling Ollama
            upsertAll(client, collectionName, goods, oils, Math.max(1, qdrantCfg.getUpsertBatchSize()));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            log.warn("Qdrant catalog synchronization was interrupted. Continuing with sparse-only retrieval.");
        } catch (Exception e) {
            log.warn("Failed to synchronize Qdrant catalog. Pipeline will continue with sparse-only retrieval. Cause: {}",
                    e.getMessage());
        }
    }



    /**
     * Searches Qdrant for top-K semantically similar canonical items.
     *
     * <pre>
     * Example search flow:
     *   Input:      rawName = "Омывайка зимняя -20C 4л", topK = 5
     *   Normalized: "омывайка зимняя 20c 4л" -> embedded via bge-m3 -> Cosine search in Qdrant (minScore = 0.50)
     *   Output:     [
     *                 CandidateMatch(GOODS, 550123, "Жидкость стеклоомывающая низкозамерзающая -20 4 л", null, 0.88),
     *                 CandidateMatch(GOODS, 550129, "Стеклоомыватель зимний -20С 4л", "Автохимия", 0.84)
     *               ]
     * </pre>
     *
     * @param rawName unnormalized nomenclature name
     * @param topK    maximum number of semantic matches to return
     * @return list of {@link CandidateMatch} scored by cosine similarity, or empty list on failure
     */
    public List<CandidateMatch> search(String rawName, int topK) {
        var qdrantCfg = appConfig.getNomenclature().getQdrant();
        if (!qdrantCfg.isEnabled() || rawName == null || rawName.isBlank() || topK <= 0) {
            return List.of();
        }

        String normalized = textNormalizer.normalizeString(rawName);
        if (normalized.isEmpty()) {
            return List.of();
        }

        try {
            Embedding queryEmbedding = embeddingModel.embed(normalized).content();
            float[] vector = (queryEmbedding != null) ? queryEmbedding.vector() : null;
            int expectedDim = qdrantCfg.getVectorDimension();

            // Guard against empty or malformed vectors returned when Ollama is overloaded/restarting
            if (vector == null || vector.length != expectedDim) {
                log.warn("Invalid embedding vector (length={}, expected={}) for '{}'. Falling back to sparse candidates.",
                        vector != null ? vector.length : 0, expectedDim, rawName);
                return List.of();
            }

            EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                    .queryEmbedding(queryEmbedding)
                    .maxResults(topK)
                    .minScore(0.50)
                    .build();

            List<EmbeddingMatch<TextSegment>> matches = embeddingStore.search(request).matches();
            List<CandidateMatch> results = new ArrayList<>(matches.size());

            for (EmbeddingMatch<TextSegment> match : matches) {
                TextSegment segment = match.embedded();
                if (segment == null) {
                    continue;
                }
                Metadata meta = segment.metadata();
                CatalogType type = CatalogType.valueOf(meta.getString(META_CATALOG_TYPE));
                long id = Long.parseLong(meta.getString(META_ID));
                String cgi = meta.getString(META_CGI);

                results.add(new CandidateMatch(type, id, segment.text(), cgi, match.score()));
            }
            return results;
        } catch (Exception e) {
            log.warn("Qdrant semantic search failed for '{}'. Falling back to sparse candidates. Cause: {}",
                    rawName, e.getMessage());
            return List.of();
        }
    }



    /**
     * Normalizes, batches, and upserts all canonical goods and oil records into Qdrant.
     * Logs progress periodically and retries transient Ollama runner failures per batch.
     */
    /**
     * Normalizes, batches, and upserts missing canonical goods and oil records into Qdrant.
     * Existing point IDs are filtered out in {@link #flushBatchCore} before calling Ollama,
     * making interrupted syncs fast and resumable.
     */
    private void upsertAll(
            QdrantClient client,
            String collectionName,
            List<CanonicalGoodsItem> goods,
            List<CanonicalOilItem> oils,
            int batchSize
    ) throws Exception {
        int effectiveBatchSize = Math.max(1, batchSize);
        List<String> batchIds = new ArrayList<>(effectiveBatchSize);
        List<TextSegment> batchSegments = new ArrayList<>(effectiveBatchSize);

        int totalItems = (goods != null ? goods.size() : 0) + (oils != null ? oils.size() : 0);
        int processed = 0;

        if (goods != null) {
            for (CanonicalGoodsItem item : goods) {
                processed += appendAndFlushIfReady(
                        client, collectionName,
                        CatalogType.GOODS, item.id(), item.name(), item.cgi(),
                        batchIds, batchSegments, effectiveBatchSize, processed, totalItems
                );
            }
        }

        if (oils != null) {
            for (CanonicalOilItem item : oils) {
                processed += appendAndFlushIfReady(
                        client, collectionName,
                        CatalogType.OIL, item.id(), item.name(), null,
                        batchIds, batchSegments, effectiveBatchSize, processed, totalItems
                );
            }
        }

        if (!batchSegments.isEmpty()) {
            flushBatchWithRetry(client, collectionName, batchIds, batchSegments);
            log.info("Qdrant sync progress: {}/{} items (100%)", totalItems, totalItems);
        }
    }

    private int appendAndFlushIfReady(
            QdrantClient client,
            String collectionName,
            CatalogType type,
            long id,
            String rawName,
            String cgi,
            List<String> batchIds,
            List<TextSegment> batchSegments,
            int batchSize,
            int processedSoFar,
            int totalItems
    ) throws Exception {
        String normalized = textNormalizer.normalizeString(rawName);
        if (normalized.isEmpty()) {
            return 1; // Skip blank entries but count toward progress
        }

        Metadata meta = new Metadata();
        meta.put(META_CATALOG_TYPE, type.name());
        meta.put(META_ID, String.valueOf(id));
        if (cgi != null && !cgi.isBlank()) {
            meta.put(META_CGI, cgi.strip());
        }

        batchIds.add(deterministicPointId(type, id));
        batchSegments.add(TextSegment.from(normalized, meta));

        int currentTotal = processedSoFar + 1;
        if (batchSegments.size() >= batchSize) {
            flushBatchWithRetry(client, collectionName, batchIds, batchSegments);
            if (currentTotal % (batchSize * 20) == 0) {
                log.info("Qdrant sync progress: {}/{} items ({}%)",
                        currentTotal, totalItems, (currentTotal * 100) / Math.max(1, totalItems));
            }
        }
        return 1;
    }
    
    /**
     * Flushes a batch with exponential backoff, upper cap, and jitter.
     *
     * <p>Backoff is used because the Ollama runner process can crash due to
     * out-of-memory (OOM) pressure during embedding generation. The progressively
     * increasing delay gives Ollama time to restart its worker process and reload
     * the model into memory before the next retry attempt.
     */
    private void flushBatchWithRetry(
            QdrantClient client,
            String collectionName,
            List<String> ids,
            List<TextSegment> segments
    ) throws Exception {
        int maxAttempts = 5;
        long baseDelayMs = 2000L;
        long maxDelayMs = 15000L; // The upper limit of the base delay (15 seconds)
        long maxJitterMs = 500L;  // Random spread up to 500 ms

        try {
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                try {
                    flushBatchCore(client, collectionName, ids, segments);
                    return;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ie;
                } catch (Exception e) {
                    if (attempt == maxAttempts) {
                        throw e;
                    }
                    long exponentialDelay = baseDelayMs * (1L << (attempt - 1));
                    long cappedDelay = Math.min(exponentialDelay, maxDelayMs);
                    long jitter = ThreadLocalRandom.current().nextLong(maxJitterMs + 1);
                    long backoffMs = cappedDelay + jitter;

                    log.warn("Ollama/Qdrant batch failed (attempt {}/{}), retrying in {} ms. Cause: {}",
                            attempt, maxAttempts, backoffMs, e.getMessage());
                    try {
                        Thread.sleep(backoffMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw ie;
                    }
                }
            }
        } finally {
            ids.clear();
            segments.clear();
        }
    }

    /**
     * Filters out already indexed point IDs, embeds only missing segments via {@link EmbeddingModel},
     * and upserts valid vectors into the Qdrant collection.
     *
     * <p>Processing steps:
     * <pre>
     * 1. Existence check : queries Qdrant by point IDs (metadata-only) to skip already indexed items.
     * 2. Embedding       : calls Ollama ({@code bge-m3}) only for missing segments and discards malformed
     *                      vectors (e.g., empty arrays returned during runner restarts).
     * 3. Upsert          : stores valid embeddings into Qdrant without clearing {@code ids} or {@code segments},
     *                      allowing {@link #flushBatchWithRetry} to safely re-attempt on transient errors.
     * </pre>
     *
     * <pre>
     * Example batch contents (size = 2):
     *   ids:
     *     [0] -> "7f8b9a12-3c4d-5e6f-8a9b-0c1d2e3f4a5b"  // deterministic UUID from "GOODS:10425"
     *     [1] -> "2d4e6f80-1a3b-5c7d-9e1f-2a4b6c8d0e1f"  // deterministic UUID from "OIL:42"
     *
     *   segments:
     *     [0] -> TextSegment(
     *              text = "арахис жареный неочищенный тм царский 100 г",
     *              metadata = {catalog_type: "GOODS", id: "10425", cgi: "Орехи и сухофрукты"}
     *            )
     *     [1] -> TextSegment(
     *              text = "бензин автомобильный аи-92-к5",
     *              metadata = {catalog_type: "OIL", id: "42"}
     *            )
     * </pre>
     *
     * @param client         active gRPC client connected to Qdrant
     * @param collectionName target Qdrant collection name
     * @param ids            batch of deterministic UUID point identifiers (not cleared by this method)
     * @param segments       batch of normalized catalog text segments with source metadata (not cleared by this method)
     * @throws Exception if Qdrant retrieval/upsert or Ollama embedding generation fails
     */
    private void flushBatchCore(
            QdrantClient client,
            String collectionName,
            List<String> ids,
            List<TextSegment> segments
    ) throws Exception {

        if (ids.isEmpty()) {
            return;
        }

        // 1. Query Qdrant for existing point IDs without fetching vectors or payloads (fast metadata-only check)
        List<PointId> pointIds = ids.stream()
                .map(id -> PointIdFactory.id(UUID.fromString(id)))
                .toList();

        Set<String> existingIds = client.retrieveAsync(collectionName, pointIds, false, false, null)
                .get()
                .stream()
                .map(point -> point.getId().getUuid())
                .collect(Collectors.toSet());

        // 2. Keep only items not yet present in Qdrant
        List<String> missingIds = new ArrayList<>(ids.size());
        List<TextSegment> missingSegments = new ArrayList<>(segments.size());
        for (int i = 0; i < ids.size(); i++) {
            if (!existingIds.contains(ids.get(i))) {
                missingIds.add(ids.get(i));
                missingSegments.add(segments.get(i));
            }
        }

        if (missingIds.isEmpty()) {
            return; // Entire batch is already indexed; skip Ollama completely
        }

        // 3. Embed only missing segments
        List<Embedding> embeddings = embeddingModel.embedAll(missingSegments).content();
        int expectedDim = appConfig.getNomenclature().getQdrant().getVectorDimension();

        List<String> validIds = new ArrayList<>(missingIds.size());
        List<Embedding> validEmbeddings = new ArrayList<>(missingIds.size());
        List<TextSegment> validSegments = new ArrayList<>(missingIds.size());

        int count = Math.min(missingIds.size(), embeddings.size());
        for (int i = 0; i < count; i++) {
            Embedding emb = embeddings.get(i);
            float[] vec = (emb != null) ? emb.vector() : null;

            if (vec != null && vec.length == expectedDim) {
                validIds.add(missingIds.get(i));
                validEmbeddings.add(emb);
                validSegments.add(missingSegments.get(i));
            } else {
                log.warn("Skipping segment '{}' due to invalid embedding length={} (expected={})",
                        missingSegments.get(i).text(), vec != null ? vec.length : 0, expectedDim);
            }
        }

        if (!validIds.isEmpty()) {
            embeddingStore.addAll(validIds, validEmbeddings, validSegments);
        }
    }

    private static String deterministicPointId(CatalogType type, long id) {
        String key = type.name() + ":" + id;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }
}
