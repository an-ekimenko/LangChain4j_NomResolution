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
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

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
     * Ensures the Qdrant collection exists and synchronizes missing catalog items in batches.
     *
     * @param goods canonical goods items from MDM
     * @param oils  canonical fuel/oil items from MDM
     */
    public void syncCatalogIfNeeded(List<CanonicalGoodsItem> goods, List<CanonicalOilItem> oils) {
        var qdrantCfg = appConfig.getNomenclature().getQdrant();
        if (!qdrantCfg.isEnabled()) {
            log.info("Qdrant dense retrieval is disabled in configuration.");
            return;
        }

        try (QdrantClient client = new QdrantClient(
                QdrantGrpcClient.newBuilder(qdrantCfg.getHost(), qdrantCfg.getPort(), false).build())) {

            String collectionName = qdrantCfg.getCollectionName();
            boolean exists = client.collectionExistsAsync(collectionName).get();
            long expectedTotal = (goods != null ? goods.size() : 0L) + (oils != null ? oils.size() : 0L);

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
                if (currentPoints >= expectedTotal && expectedTotal > 0) {
                    log.info("Qdrant collection '{}' already indexed ({} points). Skipping bulk upsert.",
                            collectionName, currentPoints);
                    return;
                }
                log.info("Qdrant collection '{}' has {}/{} points. Running incremental upsert...",
                        collectionName, currentPoints, expectedTotal);
            }

            upsertAll(goods, oils, Math.max(1, qdrantCfg.getUpsertBatchSize()));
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


    private void upsertAll(List<CanonicalGoodsItem> goods, List<CanonicalOilItem> oils, int batchSize) {
        List<String> batchIds = new ArrayList<>(batchSize);
        List<TextSegment> batchSegments = new ArrayList<>(batchSize);

        if (goods != null) {
            for (CanonicalGoodsItem item : goods) {
                Metadata meta = new Metadata();
                meta.put(META_CATALOG_TYPE, CatalogType.GOODS.name());
                meta.put(META_ID, String.valueOf(item.id()));
                if (item.cgi() != null && !item.cgi().isBlank()) {
                    meta.put(META_CGI, item.cgi());
                }
                batchIds.add(deterministicPointId(CatalogType.GOODS, item.id()));
                batchSegments.add(TextSegment.from(item.name(), meta));

                if (batchSegments.size() >= batchSize) {
                    flushBatch(batchIds, batchSegments);
                }
            }
        }

        if (oils != null) {
            for (CanonicalOilItem item : oils) {
                Metadata meta = new Metadata();
                meta.put(META_CATALOG_TYPE, CatalogType.OIL.name());
                meta.put(META_ID, String.valueOf(item.id()));

                batchIds.add(deterministicPointId(CatalogType.OIL, item.id()));
                batchSegments.add(TextSegment.from(item.name(), meta));

                if (batchSegments.size() >= batchSize) {
                    flushBatch(batchIds, batchSegments);
                }
            }
        }

        if (!batchSegments.isEmpty()) {
            flushBatch(batchIds, batchSegments);
        }
    }

    /**
     * Generates dense vector embeddings for the accumulated batch of catalog segments
     * via {@link EmbeddingModel} ({@code bge-m3}), upserts them into Qdrant with deterministic UUIDs,
     * and clears both staging buffers.
     *
     * <pre>
     * Example batch contents (size = 2):
     *   ids:
     *     [0] -> "7f8b9a12-3c4d-5e6f-8a9b-0c1d2e3f4a5b"  // UUID v3 from "GOODS:10425"
     *     [1] -> "2d4e6f80-1a3b-5c7d-9e1f-2a4b6c8d0e1f"  // UUID v3 from "OIL:42"
     *
     *   segments:
     *     [0] -> TextSegment(
     *              text = "Арахис жареный неочищенный ТМ Царский 100 г",
     *              metadata = {catalog_type: "GOODS", id: "10425", cgi: "Орехи и сухофрукты"}
     *            )
     *     [1] -> TextSegment(
     *              text = "Бензин автомобильный АИ-92-К5",
     *              metadata = {catalog_type: "OIL", id: "42"}
     *            )
     * </pre>
     *
     * @param ids      mutable buffer of deterministic UUID point identifiers
     * @param segments mutable buffer of catalog text segments with source metadata
     */
    private void flushBatch(List<String> ids, List<TextSegment> segments) {
        List<Embedding> embeddings = embeddingModel.embedAll(segments).content();
        embeddingStore.addAll(ids, embeddings, segments);
        ids.clear();
        segments.clear();
    }


    private static String deterministicPointId(CatalogType type, long id) {
        String key = type.name() + ":" + id;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }
}
