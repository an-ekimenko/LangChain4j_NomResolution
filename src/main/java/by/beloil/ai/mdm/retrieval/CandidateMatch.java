package by.beloil.ai.mdm.retrieval;

/**
 * Represents a candidate canonical nomenclature record retrieved during lexical/hybrid search.
 *
 * <pre>
 * Example (for dirty query "Арахис 100 г жареный неочищ.т/м Царский"):
 *   - catalogType:   CatalogType.GOODS
 *   - id:            10425
 *   - canonicalName: "Арахис жареный неочищенный ТМ Царский 100 г"
 *   - cgi:           "Орехи и сухофрукты"
 *   - score:         0.92
 * </pre>
 *
 * @param catalogType   source catalog ({@link CatalogType#GOODS} or {@link CatalogType#OIL})
 * @param id            canonical identifier ({@code IdMDM} for goods, {@code IdMDMNomenclatureOil} for oil)
 * @param canonicalName clean canonical name from the reference MDM dictionary
 * @param cgi           optional KTVD/CGI classification group or code (applicable to goods)
 * @param score         hybrid similarity score in range {@code [0.0, 1.0]}
 */
public record CandidateMatch(
        CatalogType catalogType,
        long id,
        String canonicalName,
        String cgi,
        double score
) {}

