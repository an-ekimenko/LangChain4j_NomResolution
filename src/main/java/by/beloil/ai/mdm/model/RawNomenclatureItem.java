package by.beloil.ai.mdm.model;

/**
 * Unnormalized nomenclature item read from {@code dbo.NomenclatureWithoutMDMData} (full backfill)
 * or {@code dbo.NomenclatureWithoutMDMData_CHNG} (incremental delta).
 *
 * @param name raw unnormalized nomenclature name from 1C ERP staging
 * @param cgi  classifier group index code (may be {@code null} in source records)
 */
public record RawNomenclatureItem(
        String name,
        String cgi
) {}

