package by.beloil.ai.mdm.retrieval;

/**
 * Identifies the canonical reference catalog from which a candidate was retrieved.
 */
public enum CatalogType {
    /** General goods reference ({@code dbo.MDMNomenclature}). */
    GOODS,
    /** Fuel and oil reference ({@code MDM.NomenclatureOil}). */
    OIL
}
