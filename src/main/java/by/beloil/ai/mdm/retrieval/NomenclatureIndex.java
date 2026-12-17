package by.beloil.ai.mdm.retrieval;

import by.beloil.ai.mdm.model.CanonicalGoodsItem;
import by.beloil.ai.mdm.model.CanonicalOilItem;
import com.google.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.text.similarity.JaroWinklerSimilarity;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * High-performance in-memory inverted IDF index with hybrid lexical/numeric reranking
 * for fast candidate retrieval across ~650k canonical goods and fuel items.
 *
 * <pre>
 * Two-stage retrieval pipeline:
 *   - Stage 1 (Candidate Pool): Accumulates Inverse Document Frequency (IDF) weights across primitive
 *     {@code int[]} posting lists to select top-{@value #STAGE1_POOL_SIZE} candidates (skipping ultra-frequent tokens
 *     with {@code IDF < 0.5}).
 *   - Stage 2 (Hybrid Reranking): Scores Stage 1 candidates using weighted combination:
 *       45% IDF-weighted Dice token overlap + 30% Jaro-Winkler similarity + 25% numeric/grade Jaccard consistency
 *       (+0.08 soft additive boost on exact non-empty CGI match).
 * </pre>
 */
@Slf4j
@Singleton
public class NomenclatureIndex {

    /** Number of top IDF candidates passed from Stage 1 (inverted index) to Stage 2 (hybrid reranking). */
    private static final int STAGE1_POOL_SIZE = 60;

    /** Minimum IDF weight threshold to skip ultra-frequent stop-tokens during Stage 1 posting scan. */
    private static final double MIN_POSTING_IDF = 0.5;

    /** Soft additive boost applied when both raw item and candidate share the same non-empty CGI code. */
    private static final double CGI_MATCH_BOOST = 0.08;

    /** Weight assigned to IDF-weighted Dice token overlap in the hybrid similarity score (45%). */
    private static final double WEIGHT_TOKEN = 0.45;

    /** Weight assigned to character-level Jaro-Winkler similarity for typo/prefix tolerance (30%). */
    private static final double WEIGHT_JW = 0.30;

    /** Weight assigned to numeric and unit consistency (Jaccard index) to guard pack sizes/grades (25%). */
    private static final double WEIGHT_NUMERIC = 0.25;

    /** Number of highest-frequency catalog tokens logged during index build as stop-word candidates. */
    private static final int TOP_FREQUENT_TOKENS_TO_LOG = 30;

    private final JaroWinklerSimilarity jaroWinkler = new JaroWinklerSimilarity();

    private final TextNormalizer textNormalizer;

    /**
     * Guice constructor injecting the domain-aware {@link TextNormalizer}.
     *
     * @param textNormalizer normalizer and tokenizer component
     */
    @com.google.inject.Inject
    public NomenclatureIndex(TextNormalizer textNormalizer) {
        this.textNormalizer = textNormalizer;
    }

    /**
     * Convenience constructor for unit tests using default empty stop-words.
     */
    public NomenclatureIndex() {
        this(new TextNormalizer());
    }

    /**
     * Current searchable catalog image (entries, inverted index, and exact lookup),
     * bundled and swapped atomically to ensure lock-free thread safety during rebuilds.
     */
    private volatile IndexSnapshot snapshot = IndexSnapshot.empty();

    /**
     * Compact in-memory representation of a reference catalog entry within the search index.
     *
     * <pre>
     * Example:
     *   catalogType    : GOODS
     *   id             : 10425
     *   originalName   : "Арахис 100 г жареный неочищ.т/м Царский"
     *   cgi            : "Орехи и сухофрукты"
     *   normalizedName : "арахис 100 г жареный неочищ т м царский"
     *   tokens         : ["арахис", "100", "г", "жареный", "неочищ", "м", "царский"]
     *   numericTokens  : ["100"]
     *   totalIdf       : 19.7
     * </pre>
     *
     * @param catalogType    source catalog category (e.g., GOODS or OIL)
     * @param id             canonical reference identifier from the dictionary (Id from MDMNomenclature or NomenclatureOil)
     * @param originalName   raw, unmodified entry name for display and reporting
     * @param cgi            category / group name (CGI) associated with the entry
     * @param normalizedName cleaned and case-normalized name used for matching
     * @param tokens         unique normalized tokens used for lexical scoring
     * @param numericTokens  extracted numeric tokens and units for parameter guardrails
     * @param totalIdf       precomputed sum of IDF weights for all tokens in this entry
     */
    private record IndexedEntry(
            CatalogType catalogType,
            long id,
            String originalName,
            String cgi,
            String normalizedName,
            List<String> tokens,
            Set<String> numericTokens,
            double totalIdf
    ) {
        private IndexedEntry {
            // Ensure immutability and protect against duplicate tokens
            tokens = tokens == null ? List.of() : tokens.stream().distinct().toList();
            numericTokens = numericTokens == null ? Set.of() : Set.copyOf(numericTokens);
        }
    }


    /**
     * Holds search data for a single unique word (token) in the catalog.
     *
     * <pre>
     * Example (if "болт" appears in catalog entries 14, 205, and 9812):
     *   "болт" -> PostingList(idf = 3.08, docIds = [14, 205, 9812])
     * </pre>
     *
     * @param idf    rarity weight of the word across the catalog (higher = rarer and more specific)
     * @param docIds sorted array of entry indices where this word occurs
     */
    private record PostingList(double idf, int[] docIds) {}

    /**
     * Builds (or rebuilds) the in-memory search index from canonical goods and fuel lists.
     * Thread-safe: synchronized to allow atomic hot-reloads while concurrent searches read volatile/immutable fields.
     *
     * <pre>
     * Build pipeline:
     *   1. Tokenization & Registration : normalizes each item, assigns a sequential docId, populates
     *                                  the exact-match lookup table, and accumulates temp posting lists.
     *   2. Index Compaction & IDF      : converts boxed List<Integer> postings into primitive int[] arrays
     *                                  and computes smoothed IDF weights: ln(1 + totalDocs / df).
     *   3. Entry Weight Finalization   : populates each entry's totalIdf sum for fast Dice scoring at query time.
     * </pre>
     *
     * @param goods canonical goods items from MDM (nullable, treated as empty)
     * @param oils  canonical fuel/oil items from MDM (nullable, treated as empty)
     */
    public synchronized void build(List<CanonicalGoodsItem> goods, List<CanonicalOilItem> oils) {
        long startMs = System.currentTimeMillis();
        int goodsCount = (goods != null) ? goods.size() : 0;
        int oilsCount = (oils != null) ? oils.size() : 0;
        int totalSize = goodsCount + oilsCount;

        // Pre-allocate structures with exact expected capacities to avoid costly HashMap resizes
        IndexedEntry[] newEntries = new IndexedEntry[totalSize];
        Map<String, List<Integer>> tempPostings = new HashMap<>(expectedCapacity(Math.max(16, totalSize / 2)));
        Map<String, Integer> newExactLookup = new HashMap<>(expectedCapacity(totalSize));

        int idx = 0;

        // Stage 1a: Normalize and index general goods
        if (goods != null) {
            for (CanonicalGoodsItem item : goods) {
                IndexedEntry entry = createEntry(CatalogType.GOODS, item.id(), item.name(), item.cgi());
                newEntries[idx] = entry;
                indexEntry(idx, entry, tempPostings, newExactLookup);
                idx++;
            }
        }

        // Stage 1b: Normalize and index fuel/oil items (no CGI category)
        if (oils != null) {
            for (CanonicalOilItem item : oils) {
                IndexedEntry entry = createEntry(CatalogType.OIL, item.id(), item.name(), null);
                newEntries[idx] = entry;
                indexEntry(idx, entry, tempPostings, newExactLookup);
                idx++;
            }
        }

        // Stage 2: Convert boxed posting lists into compact primitive int[] arrays and compute IDF weights
        Map<String, PostingList> compactIndex = new HashMap<>(expectedCapacity(tempPostings.size()));

        double totalDocs = Math.max(1, totalSize);

        for (Map.Entry<String, List<Integer>> e : tempPostings.entrySet()) {
            List<Integer> docIds = e.getValue();
            int df = docIds.size();
            // Smoothed IDF prevents division by zero and keeps weights strictly positive
            double idf = Math.log(1.0 + (totalDocs / df));

            int[] primitiveIds = new int[df];
            for (int i = 0; i < df; i++) {
                primitiveIds[i] = docIds.get(i);
            }
            compactIndex.put(e.getKey(), new PostingList(idf, primitiveIds));
        }

        // Stage 3: Backfill precomputed totalIdf on every entry so query-time Dice scoring stays O(queryTokens)
        for (int i = 0; i < totalSize; i++) {
            IndexedEntry raw = newEntries[i];
            double entryTotalIdf = 0.0;
            for (String token : raw.tokens()) {
                PostingList p = compactIndex.get(token);
                entryTotalIdf += (p != null) ? p.idf() : 1.0;
            }
            newEntries[i] = new IndexedEntry(
                    raw.catalogType(),
                    raw.id(),
                    raw.originalName(),
                    raw.cgi(),
                    raw.normalizedName(),
                    raw.tokens(),
                    raw.numericTokens(),
                    entryTotalIdf
            );
        }

        // Atomically publish the newly built index structures
        this.snapshot = new IndexSnapshot(
                newEntries,
                Map.copyOf(compactIndex),
                Map.copyOf(newExactLookup)
        );

        long elapsedMs = System.currentTimeMillis() - startMs;
        log.info("Built NomenclatureIndex: {} entries ({} goods, {} oil), {} unique tokens in {} ms",
                totalSize, goodsCount, oilsCount, compactIndex.size(), elapsedMs);

        logTopFrequentTokens(compactIndex, totalSize, TOP_FREQUENT_TOKENS_TO_LOG);
    }

    private static int expectedCapacity(int expectedSize) {
        return (int) Math.ceil(expectedSize / 0.75);
    }
    
    /**
     * Retrieves top-K canonical matches for a raw nomenclature item using a two-stage
     * inverted-IDF retrieval followed by hybrid token, Jaro-Winkler, and numeric reranking.
     *
     * <pre>
     * Query execution flow:
     *   0. Fast-path O(1): exact normalized string lookup returns immediately with score = 1.0
     *   1. Stage 1 Pool:   accumulates IDF weights over posting lists (with 1.15x CGI boost) into a top-60 min-heap
     *   2. Stage 2 Rerank: computes hybrid score (45% IDF Dice + 30% Jaro-Winkler + 25% numeric Jaccard + CGI boost)
     * </pre>
     *
     * @param rawName raw unnormalized nomenclature name
     * @param rawCgi  optional KTVD/CGI code from the source view (may be {@code null})
     * @param topK    maximum number of candidates to return
     * @return candidates ordered by descending hybrid similarity score
     */
    public List<CandidateMatch> findTopCandidates(String rawName, String rawCgi, int topK) {
        IndexSnapshot current = this.snapshot;
        if (current.entries().length == 0 || rawName == null || rawName.isBlank() || topK <= 0) {
            return List.of();
        }

        String normQuery = textNormalizer.normalizeString(rawName);
        if (normQuery.isEmpty()) {
            return List.of();
        }

        /*
         * Fast-path: O(1) lookup for exact normalized string matches (bypasses token & Jaro-Winkler scoring).
         * Example:
         *   rawName        = "АРАХИС 100г жареный, неочищ." -> normQuery = "арахис 100г жареный неочищ"
         *   exactIdx       = 42 (internal array slot in entries[], NOT the database IdMDM)
         *   entries[42]    = IndexedEntry(catalogType = GOODS, id = 10425, originalName = "Арахис 100г жареный неочищ", ...)
         *   result         = [CandidateMatch(GOODS, 10425, "Арахис 100г жареный неочищ", ..., score = 1.0)]
         */
        Integer exactIdx = current.exactNormalizedLookup().get(normQuery);
        if (exactIdx != null) {
            IndexedEntry exact = current.entries()[exactIdx];
            return List.of(new CandidateMatch(
                    exact.catalogType(),
                    exact.id(),
                    exact.originalName(),
                    exact.cgi(),
                    1.0
            ));
        }

        List<String> queryTokens = textNormalizer.tokenize(rawName);
        if (queryTokens.isEmpty()) {
            return List.of();
        }
        Set<String> queryNumbers = textNormalizer.extractNumericTokens(queryTokens);
        String cleanQueryCgi = normalizeCgi(rawCgi);

        /*
         * Stage 1: Accumulate IDF weights across inverted index postings for each matching internal array slot (docId).
         * Example:
         *   queryTokens = ["арахис", "царск", "100", "г", "неочищ", "жареный"]
         *   Suppose entries[42] ("Арахис жареный неочищенный ТМ Царский 100 г", IdMDM = 10425) contains:
         *     - "арахис"  (idf = 5.0) -> candidateScores[42] += 5.0
         *     - "жареный" (idf = 3.1) -> candidateScores[42] += 3.1
         *     - "100"     (idf = 1.2) -> candidateScores[42] += 1.2
         *     - "г"       (idf = 0.8) -> candidateScores[42] += 0.8
         *   Result for slot 42: candidateScores.get(42) = 10.1 (while "царск" and "неочищ" are absent in index).
         */
        Map<Integer, Double> candidateScores = new HashMap<>(256);
        double maxPossibleIdf = 0.0;

        for (String token : queryTokens) {
            PostingList posting = current.invertedIndex().get(token);
            if (posting == null) {
                continue;
            }
            maxPossibleIdf += posting.idf();

            // Skip posting list scan for ultra-common words unless it's the only token in the query
            if (posting.idf() < MIN_POSTING_IDF && queryTokens.size() > 1) {
                continue;
            }

            for (int docId : posting.docIds()) {
                candidateScores.merge(docId, posting.idf(), Double::sum);
            }
        }

        if (candidateScores.isEmpty()) {
            return List.of();
        }

        // Keep top STAGE1_POOL_SIZE documents using a min-heap
        PriorityQueue<ScoredDoc> stage1Heap = new PriorityQueue<>(
                STAGE1_POOL_SIZE + 1,
                Comparator.comparingDouble(d -> d.score)
        );

        for (Map.Entry<Integer, Double> entry : candidateScores.entrySet()) {
            int docId = entry.getKey();
            double score = entry.getValue();
            if (cleanQueryCgi != null && cleanQueryCgi.equals(current.entries()[docId].cgi)) {
                score *= 1.15; // Soft CGI boost during stage 1 filtering
            }

            if (stage1Heap.size() < STAGE1_POOL_SIZE) {
                stage1Heap.offer(new ScoredDoc(docId, score));
            } else if (score > stage1Heap.peek().score) {
                stage1Heap.poll();
                stage1Heap.offer(new ScoredDoc(docId, score));
            }
        }

        // Stage 2: Hybrid reranking on the shortlist
        List<CandidateMatch> reranked = new ArrayList<>(stage1Heap.size());
        Set<String> queryTokenSet = new HashSet<>(queryTokens);

        while (!stage1Heap.isEmpty()) {
            ScoredDoc doc = stage1Heap.poll();
            IndexedEntry candidate = current.entries()[doc.docId];

            double hybridScore = computeHybridScore(
                    normQuery,
                    queryTokenSet,
                    queryNumbers,
                    cleanQueryCgi,
                    maxPossibleIdf,
                    candidate
            );

            reranked.add(new CandidateMatch(
                    candidate.catalogType,
                    candidate.id,
                    candidate.originalName,
                    candidate.cgi,
                    hybridScore
            ));
        }

        reranked.sort(Comparator.comparingDouble(CandidateMatch::score).reversed());
        return reranked.size() > topK ? reranked.subList(0, topK) : reranked;
    }

    private static final double PARTIAL_NUMERIC_MATCH_PENALTY = 0.4;

    /**
     * Computes a hybrid similarity score in {@code [0.0, 1.0]} combining weighted IDF Dice token overlap (45%),
     * character-level Jaro-Winkler similarity (30%), numeric consistency (25%), and an optional CGI match boost.
     *
     * @param normQuery     cleaned and case-normalized query string
     * @param queryTokens   unique normalized tokens extracted from the query
     * @param queryNumbers  numeric tokens extracted from the query
     * @param cleanQueryCgi normalized CGI code of the query (nullable)
     * @param queryTotalIdf sum of IDF weights for all tokens in the query
     * @param candidate     indexed reference catalog entry being evaluated
     * @return composite similarity score in {@code [0.0, 1.0]}
     */
    private double computeHybridScore(
            String normQuery,
            Set<String> queryTokens,
            Set<String> queryNumbers,
            String cleanQueryCgi,
            double queryTotalIdf,
            IndexedEntry candidate
    ) {
        IndexSnapshot current = this.snapshot;

        // 1. Weighted IDF Dice coefficient
        double sharedIdf = 0.0;
        for (String candToken : candidate.tokens()) {
            if (queryTokens.contains(candToken)) {
                PostingList p = current.invertedIndex().get(candToken);
                sharedIdf += (p != null) ? p.idf() : 1.0;
            }
        }

        double denomIdf = queryTotalIdf + candidate.totalIdf();
        double tokenScore = (denomIdf > 0.0) ? (2.0 * sharedIdf) / denomIdf : 0.0;

        // 2. Numeric / grade token consistency
        double numericScore = computeNumericConsistency(queryNumbers, candidate.numericTokens());
        double baseScore = (WEIGHT_TOKEN * tokenScore) + (WEIGHT_NUMERIC * numericScore);
        double cgiBoost = (cleanQueryCgi != null && cleanQueryCgi.equals(candidate.cgi())) ? CGI_MATCH_BOOST : 0.0;

        // 3. Character-level Jaro-Winkler similarity
        Double jwRaw = jaroWinkler.apply(normQuery, candidate.normalizedName());
        double jwScore = (jwRaw != null) ? jwRaw : 0.0;

        return Math.min(1.0, baseScore + (WEIGHT_JW * jwScore) + cgiBoost);
    }

    /**
     * Computes a numeric consistency score in {@code [0.0, 1.0]} between query and candidate numeric tokens.
     *
     * <pre>
     * Scoring rules:
     *   - Both sets empty     -> 1.0 (neither specifies numbers/dimensions)
     *   - Only one set empty  -> 0.4 (penalizes missing weight, volume, or count on one side)
     *   - Both sets non-empty -> Jaccard index: |A ∩ B| / |A ∪ B|
     * </pre>
     *
     * @param queryNumbers     numeric tokens from the search query (e.g., ["100", "100 г"])
     * @param candidateNumbers numeric tokens from the catalog candidate
     * @return score from 0.0 (complete conflict) to 1.0 (exact match)
     */
    private double computeNumericConsistency(Set<String> queryNumbers, Set<String> candidateNumbers) {
        boolean queryEmpty = queryNumbers.isEmpty();
        boolean candidateEmpty = candidateNumbers.isEmpty();

        if (queryEmpty && candidateEmpty) {
            return 1.0;
        }
        if (queryEmpty || candidateEmpty) {
            return PARTIAL_NUMERIC_MATCH_PENALTY;
        }

        // Iterate over the smaller set to minimize hash lookups
        Set<String> smaller = queryNumbers.size() <= candidateNumbers.size() ? queryNumbers : candidateNumbers;
        Set<String> larger = smaller == queryNumbers ? candidateNumbers : queryNumbers;

        int matches = 0;
        for (String token : smaller) {
            if (larger.contains(token)) {
                matches++;
            }
        }

        int union = queryNumbers.size() + candidateNumbers.size() - matches;
        return (double) matches / union;
    }

    /**
     * Constructs an {@link IndexedEntry} from raw catalog fields by normalizing the name,
     * extracting lexical and numeric tokens, and setting {@code totalIdf} to {@code 0.0}
     * (populated later once global corpus IDF weights are computed).
     *
     * <pre>
     * Example:
     *   Input  : type = GOODS, id = 10425, name = "Арахис жареный неочищенный ТМ Царский 100 г", cgi = " Орехи и сухофрукты "
     *   Output : normalizedName = "арахис жареный неочищенный тм царский 100 г"
     *            tokens         = ["арахис", "жареный", "неочищенный", "тм", "царский", "100", "г"]
     *            numericTokens  = ["100"]
     *            totalIdf       = 0.0
     * </pre>
     *
     * @param type source catalog category ({@link CatalogType#GOODS} or {@link CatalogType#OIL})
     * @param id   unique database identifier of the reference record
     * @param name raw canonical name from the reference dictionary
     * @param cgi  raw classifier code or group name (nullable)
     * @return pre-tokenized {@link IndexedEntry} ready for inverted index registration
     */
    private IndexedEntry createEntry(CatalogType type, long id, String name, String cgi) {
        String safeName = (name != null) ? name : "";
        String normalizedName = textNormalizer.normalizeString(safeName);

        // Tokenize the already normalized string to avoid running regex cleanup twice
        List<String> tokens = textNormalizer.tokenizeNormalized(normalizedName);
        Set<String> numericTokens = textNormalizer.extractNumericTokens(tokens);

        return new IndexedEntry(
                type,
                id,
                safeName,
                normalizeCgi(cgi),
                normalizedName,
                tokens,
                numericTokens,
                0.0
        );
    }

    /**
     * Registers a catalog entry into the exact-match lookup table and inverted index.
     *
     * <pre>
     * Example for docId = 42, normalizedName = "арахис жареный 100 г", tokens = ["арахис", "жареный", "100", "г"]:
     *   exactLookup:  "арахис жареный 100 г" -> 42
     *   tempPostings: "арахис"  -> [..., 42]
     *                 "жареный" -> [..., 42]
     *                 "100"     -> [..., 42]
     *                 "г"       -> [..., 42]
     * </pre>
     *
     * @param docId        internal index of the entry (must be passed in strictly ascending order)
     * @param entry        tokenized and normalized catalog entry
     * @param tempPostings mutable inverted index mapping tokens to lists of matching docIds
     * @param exactLookup  lookup table mapping full normalized names to the first matching docId
     */
    private void indexEntry(
            int docId,
            IndexedEntry entry,
            Map<String, List<Integer>> tempPostings,
            Map<String, Integer> exactLookup
    ) {
        String normalizedName = entry.normalizedName();
        if (!normalizedName.isEmpty()) {
            exactLookup.putIfAbsent(normalizedName, docId);
        }

        for (String token : entry.tokens()) {
            List<Integer> postings = tempPostings.get(token);
            if (postings == null) {
                // Initial capacity 2 saves memory for rare tokens (brand names, SKUs)
                postings = new ArrayList<>(2);
                tempPostings.put(token, postings);
                postings.add(docId);
            } else if (postings.get(postings.size() - 1) != docId) {
                // Deduplicate identical tokens within the same entry in O(1)
                postings.add(docId);
            }
        }
    }


    /**
     * Normalizes a raw CGI classifier code by trimming whitespace
     * and converting blank or {@code null} inputs to {@code null}.
     *
     * <pre>
     * Examples:
     *   "  01.11.11  " -> "01.11.11"
     *   "   "          -> null
     *   null           -> null
     * </pre>
     *
     * @param cgi raw CGI classifier code (nullable)
     * @return trimmed non-empty CGI code, or {@code null} if absent or blank
     */
    private static String normalizeCgi(String cgi) {
        if (cgi == null) {
            return null;
        }
        String trimmed = cgi.strip(); // strip() handles all Unicode whitespace
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Returns the total number of indexed canonical records across all loaded catalogs
     * ({@link CatalogType#GOODS} and {@link CatalogType#OIL}).
     *
     * @return count of entries currently stored in the search index
     */
    public int size() {
        return snapshot.entries().length;
    }

    /**
     * Logs the top-N most frequent catalog tokens in ready-to-copy YAML list format
     * to help spot stop-word candidates.
     *
     * <pre>
     * Metrics logged:
     *   - df  : Document Frequency — number (and %) of catalog entries containing the token.
     *   - idf : Inverse Document Frequency — rarity weight (low for noisy words, high for rare SKUs/brands).
     * </pre>
     *
     * @param index     built inverted index mapping normalized tokens to posting lists
     * @param totalDocs total number of indexed documents across goods and oil catalogs
     * @param limit     maximum number of top-frequency tokens to output
     */
    private void logTopFrequentTokens(Map<String, PostingList> index, int totalDocs, int limit) {
        if (!log.isInfoEnabled() || index.isEmpty() || totalDocs < 100 || limit <= 0) {
            return;
        }

        List<Map.Entry<String, PostingList>> topTokens = index.entrySet().stream()
                .sorted(Comparator.comparingInt((Map.Entry<String, PostingList> e) -> e.getValue().docIds().length).reversed())
                .limit(limit)
                .toList();

        StringBuilder sb = new StringBuilder(64 + topTokens.size() * 64);
        sb.append("# Top-").append(topTokens.size())
          .append(" most frequent catalog tokens (copy-paste candidates to config/stop-words.yml):\n");
        for (Map.Entry<String, PostingList> entry : topTokens) {
            String token = entry.getKey();
            int df = entry.getValue().docIds().length;
            double pct = (df * 100.0) / totalDocs;
            double idf = entry.getValue().idf();

            sb.append(String.format("  - %-20s # df: %7d (%5.2f%%) | idf: %.4f%n",
                    "\"" + token + "\"", df, pct, idf));
        }
        org.slf4j.LoggerFactory.getLogger("STOP_WORDS_DISCOVERY").info(sb.toString().stripTrailing());
    }

    /**
     * Immutable point-in-time snapshot of all search index structures.
     * Bundling all three structures into a single record guarantees atomic, lock-free reads:
     * concurrent search threads never see a mismatch between {@code invertedIndex} and {@code entries}
     * during a hot index rebuild.
     *
     * @param entries               flat array of reference entries (GOODS and OIL) for O(1) lookup by internal docId
     * @param invertedIndex         mapping from normalized tokens to their IDF weights and sorted docId arrays
     * @param exactNormalizedLookup mapping from full normalized names to their first matching docId
     */
    private record IndexSnapshot(
            IndexedEntry[] entries,
            Map<String, PostingList> invertedIndex,
            Map<String, Integer> exactNormalizedLookup
    ) {
        static IndexSnapshot empty() {
            return new IndexSnapshot(new IndexedEntry[0], Map.of(), Map.of());
        }
    }

    private record ScoredDoc(int docId, double score) {}
}

	