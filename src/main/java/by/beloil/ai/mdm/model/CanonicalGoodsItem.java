package by.beloil.ai.mdm.model;

/**
 * Canonical goods reference entry loaded from {@code dbo.MDMNomenclature}.
 */
public record CanonicalGoodsItem(
        long id,
        String name,
        String cgi
) {}
