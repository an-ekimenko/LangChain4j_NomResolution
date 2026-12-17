package by.beloil.ai.mdm.retrieval;

/**
 * Represents a candidate canonical nomenclature record retrieved during lexical/hybrid search.
 *
 * <p>Example (for a dirty query {@code "Арахис 100 г жареный неочищ.т/м Царский"}):
 * <ul>
 *   <li>{@code catalogType}: {@link CatalogType#GOODS}</li>
 *   <li>{@code id}: {@code 10425}</li>
 *   <li>{@code canonicalName}: {@code "Арахис жареный неочищенный ТМ Царский 100 г"}</li>
 *   <li>{@code cgi}: {@code "Орехи и сухофрукты"}</li>
 *   <li>{@code score}: {@code 0.92}</li>
 * </ul>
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

