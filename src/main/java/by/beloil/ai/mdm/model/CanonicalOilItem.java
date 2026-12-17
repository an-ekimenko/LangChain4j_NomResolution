package by.beloil.ai.mdm.model;

/**
 * Canonical fuel and petroleum product reference entry loaded from {@code MDM.NomenclatureOil}
 * ({@code Actual = 1} and {@code Deleted = 0}).
 *
 * @param id   unique petroleum MDM identifier ({@code IdMDMNomenclatureOil})
 * @param name canonical fuel or petroleum product name
 */
public record CanonicalOilItem(
        int id,
        String name
) {}
