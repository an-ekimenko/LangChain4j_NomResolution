package by.beloil.ai.mdm.repository;

import by.beloil.ai.mdm.config.AppConfig;
import by.beloil.ai.mdm.hibernate.HibernateBatchExecutor;
import by.beloil.ai.mdm.model.CanonicalGoodsItem;
import by.beloil.ai.mdm.model.CanonicalOilItem;
import by.beloil.ai.mdm.model.NomenclatureDictEntity;
import by.beloil.ai.mdm.model.RawNomenclatureItem;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * Data access repository for reading canonical reference catalogs, querying unnormalized
 * nomenclature views, and batch-persisting resolved dictionary mappings.
 *
 * <pre>
 * Supported data flows:
 *   - Reference loading:   {@code MDMNomenclature} (goods) and {@code NomenclatureOil} (active fuels)
 *   - Delta ingestion:     32-hour incremental view + automated {@code REJECTED} re-evaluation union
 *   - Historical backfill: full staging view ({@code fsv} mode) excluding resolved/locked statuses
 *   - Batch persistence:   transactional upsert via {@link HibernateBatchExecutor}
 * </pre>
 */
@Slf4j
@Singleton
@RequiredArgsConstructor(onConstructor_ = @Inject)
public class NomenclatureRepository {

    private static final int STREAM_FETCH_SIZE = 5_000;

    private final HibernateBatchExecutor batchExecutor;
    private final AppConfig appConfig;

    /**
     * Loads all canonical goods from the configured goods dictionary table.
     *
     * @return list of {@link CanonicalGoodsItem} entries with trimmed names and optional CGI codes
     */
    public List<CanonicalGoodsItem> loadAllCanonicalGoods() {
        String goodsTable = appConfig.getNomenclature().getTables().getGoodsDictionary();
        String sql = """
                SELECT Id, Name, cgi
                FROM %s
                WHERE Id IS NOT NULL AND Name IS NOT NULL
                """.formatted(goodsTable);

        return batchExecutor.executeRead("loadAllCanonicalGoods", session ->
                session.createNativeQuery(sql, Object[].class)
                        .setFetchSize(STREAM_FETCH_SIZE)
                        .getResultList()
                        .stream()
                        .map(row -> new CanonicalGoodsItem(
                                ((Number) row[0]).longValue(),
                                ((String) row[1]).trim(),
                                row[2] != null ? ((String) row[2]).trim() : null
                        ))
                        .toList()
        );
    }

    /**
     * Loads active, non-deleted canonical fuel items from the configured oil dictionary table.
     *
     * @return list of active {@link CanonicalOilItem} entries ({@code Actual = 1} and {@code Deleted = 0})
     */
    public List<CanonicalOilItem> loadAllCanonicalOil() {
        String oilTable = appConfig.getNomenclature().getTables().getOilDictionary();
        String sql = """
                SELECT Id, Name
                FROM %s
                WHERE Id IS NOT NULL
                  AND Name IS NOT NULL
                  AND Actual = 1
                  AND Deleted = 0
                """.formatted(oilTable);

        return batchExecutor.executeRead("loadAllCanonicalOil", session ->
                session.createNativeQuery(sql, Object[].class)
                        .setFetchSize(STREAM_FETCH_SIZE)
                        .getResultList()
                        .stream()
                        .map(row -> new CanonicalOilItem(
                                ((Number) row[0]).intValue(),
                                ((String) row[1]).trim()
                        ))
                        .toList()
        );
    }

    /**
     * Loads distinct unnormalized nomenclature items queued for entity resolution.
     *
     * <pre>
     * Inclusion & exclusion rules:
     *   - Included: unseen raw names or entries with automated {@code REJECTED} status (deferred retry)
     *   - Excluded: {@code AUTO_VERIFIED}, {@code APPROVED}, {@code NEEDS_REVIEW}, {@code MANUALLY_REJECTED}, or {@code NULL} status
     * </pre>
     *
     * @param incrementalOnly if {@code true}, reads new records from {@code source_view} (32-hour delta)
     *                        combined with existing automated {@code REJECTED} records from the target dictionary;
     *                        otherwise reads the full backlog from {@code full_source_view}
     * @return deduplicated list of {@link RawNomenclatureItem} candidates to resolve
     */
    public List<RawNomenclatureItem> loadUnprocessedNomenclature(boolean incrementalOnly) {
        var cfg = appConfig.getNomenclature();
        String sourceView = incrementalOnly ? cfg.getSourceView() : cfg.getFullSourceView();
        String fullSourceView = cfg.getFullSourceView();
        String targetTable = cfg.getTables().getTargetDictionary();

        String sql;
        if (incrementalOnly) {
            sql = """
                    SELECT combined.Name, MAX(combined.CGI) AS CGI
                    FROM (
                        SELECT src.Name AS Name, MAX(src.CGI) AS CGI
                        FROM %s src
                        WHERE src.Name IS NOT NULL
                          AND LTRIM(RTRIM(src.Name)) <> ''
                          AND NOT EXISTS (
                              SELECT 1
                              FROM %s dict
                              WHERE dict.RawName = src.Name
                                AND (dict.Status IS NULL OR dict.Status <> 'REJECTED')
                          )
                        GROUP BY src.Name

                        UNION ALL

                        SELECT dict.RawName AS Name, MAX(hist.CGI) AS CGI
                        FROM %s dict
                        LEFT JOIN %s hist ON hist.Name = dict.RawName
                        WHERE dict.Status = 'REJECTED'
                        GROUP BY dict.RawName
                    ) combined
                    GROUP BY combined.Name
                    """.formatted(sourceView, targetTable, targetTable, fullSourceView);
        } else {
            sql = """
                    SELECT src.Name, MAX(src.CGI) AS CGI
                    FROM %s src
                    WHERE src.Name IS NOT NULL
                      AND LTRIM(RTRIM(src.Name)) <> ''
                      AND NOT EXISTS (
                          SELECT 1
                          FROM %s dict
                          WHERE dict.RawName = src.Name
                            AND (dict.Status IS NULL OR dict.Status <> 'REJECTED')
                      )
                    GROUP BY src.Name
                    """.formatted(sourceView, targetTable);
        }

        return batchExecutor.executeRead("loadUnprocessedNomenclature:" + sourceView, session ->
                session.createNativeQuery(sql, Object[].class)
                        .setFetchSize(STREAM_FETCH_SIZE)
                        .getResultList()
                        .stream()
                        .map(row -> new RawNomenclatureItem(
                                ((String) row[0]).trim(),
                                row[1] != null ? ((String) row[1]).trim() : null
                        ))
                        .toList()
        );
    }

    /**
     * Batch-persists resolved nomenclature mappings into the target dictionary table.
     *
     * @param entities list of resolved {@link NomenclatureDictEntity} records to merge
     * @return total number of persisted records
     */
    public int saveResolvedBatch(List<NomenclatureDictEntity> entities) {
        return batchExecutor.saveBatch("saveNomenclatureDictBatch", entities);
    }
}

