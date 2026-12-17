package by.beloil.ai.mdm.model;

/**
 * Unnormalized nomenclature item read from {@code dbo.NomenclatureWithoutMDMData} or 
 * {@code dbo.NomenclatureWithoutMDMData_CHNG}.
 */
public record RawNomenclatureItem(
        String name,
        String cgi
) {}
