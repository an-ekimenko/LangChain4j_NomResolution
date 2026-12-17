package by.beloil.ai.mdm.retrieval;

/**
 * Identifies the canonical MDM reference catalog from which a candidate was retrieved.
 *
 * <pre>
 * Supported catalogs:
 *   - GOODS: {@code dbo.MDMNomenclature} (mapped to {@code IdMDM})
 *   - OIL:   {@code MDM.NomenclatureOil} (mapped to {@code IdMDMNomenclatureOil})
 * </pre>
 */
public enum CatalogType {
    /** General goods reference ({@code dbo.MDMNomenclature}). */
    GOODS,
    /** Fuel and petroleum product reference ({@code MDM.NomenclatureOil}). */
    OIL
}
