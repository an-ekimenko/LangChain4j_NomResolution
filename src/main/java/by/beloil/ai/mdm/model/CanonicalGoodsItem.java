package by.beloil.ai.mdm.model;

/**
 * Canonical goods reference entry loaded from {@code dbo.MDMNomenclature}.
 *
 * @param id   unique MDM identifier ({@code IdMDM})
 * @param name canonical nomenclature name
 * @param cgi  classifier group index code (may be {@code null} in source records)
 */
public record CanonicalGoodsItem(
        long id,
        String name,
        String cgi
) {}

