package by.beloil.ai.mdm.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * JPA entity representing a nomenclature dictionary entry in the
 * {@code [dwbeloil].[dbo].[MDM_Nomenclature_Dictionary]} table.
 *
 * <pre>
 * Reference ID invariants (mutually exclusive):
 *   - Goods match: {@code idMDM > 0}, {@code idMDMNomenclatureOil = 0}
 *   - Fuel match:  {@code idMDM = 0}, {@code idMDMNomenclatureOil > 0}
 *   - Rejected:    {@code idMDM = 0}, {@code idMDMNomenclatureOil = 0}, {@code candidateName = null}
 * </pre>
 */
@Entity
@Table(name = "MDM_Nomenclature_Dictionary", schema = "dbo", catalog = "dwbeloil")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class NomenclatureDictEntity {

    /**
     * Natural primary key representing the raw unnormalized nomenclature name.
     */
    @Id
    @Column(name = "RawName", nullable = false, length = 100)
    private String rawName;

    /**
     * Moderation or validation status of the dictionary record (nullable).
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "Status", length = 20)
    private DictionaryStatus status;

    /**
     * Master Data Management (MDM) identifier for goods ({@code 0} if matched against fuel or rejected).
     */
    @Column(name = "IdMDM", nullable = false)
    private Long idMDM;

    /**
     * Oil nomenclature MDM identifier mapped from {@code numeric(9,0)} ({@code 0} if matched against goods or rejected).
     */
    @Column(name = "IdMDMNomenclatureOil", nullable = false, precision = 9, scale = 0)
    private BigDecimal idMDMNomenclatureOil;

    /**
     * Canonical name of the matched or proposed candidate (nullable, e.g., {@code null} when {@code REJECTED}).
     */
    @Column(name = "CandidateName", length = 100)
    private String candidateName;

    /**
     * Creates a dictionary entry matched against the general goods reference ({@code dbo.MDMNomenclature}).
     *
     * @param rawName       unnormalized source nomenclature name
     * @param idMDM         matched canonical goods identifier ({@code IdMDM})
     * @param candidateName canonical name of the matched goods item
     * @param status        moderation lifecycle status
     * @return populated {@link NomenclatureDictEntity} instance for goods
     */
    public static NomenclatureDictEntity forGoods(
            String rawName,
            Long idMDM,
            String candidateName,
            DictionaryStatus status
    ) {
        return NomenclatureDictEntity.builder()
                .rawName(rawName)
                .idMDM(idMDM)
                .idMDMNomenclatureOil(BigDecimal.ZERO)
                .candidateName(candidateName)
                .status(status)
                .build();
    }

    /**
     * Creates a dictionary entry matched against the fuel reference ({@code MDM.NomenclatureOil}).
     *
     * @param rawName              unnormalized source nomenclature name
     * @param idMDMNomenclatureOil matched canonical petroleum identifier ({@code IdMDMNomenclatureOil})
     * @param candidateName        canonical name of the matched fuel item
     * @param status               moderation lifecycle status
     * @return populated {@link NomenclatureDictEntity} instance for petroleum products
     */
    public static NomenclatureDictEntity forOil(
            String rawName,
            Integer idMDMNomenclatureOil,
            String candidateName,
            DictionaryStatus status
    ) {
        return NomenclatureDictEntity.builder()
                .rawName(rawName)
                .idMDM(0L)
                .idMDMNomenclatureOil(BigDecimal.valueOf(idMDMNomenclatureOil))
                .candidateName(candidateName)
                .status(status)
                .build();
    }

    /**
     * Creates a rejected dictionary entry with zeroed reference IDs and {@code null} candidate name.
     *
     * @param rawName unnormalized source nomenclature name
     * @return rejected {@link NomenclatureDictEntity} instance queued for deferred re-evaluation
     */
    public static NomenclatureDictEntity rejected(String rawName) {
        return NomenclatureDictEntity.builder()
                .rawName(rawName)
                .idMDM(0L)
                .idMDMNomenclatureOil(BigDecimal.ZERO)
                .candidateName(null)
                .status(DictionaryStatus.REJECTED)
                .build();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof NomenclatureDictEntity that)) return false;
        return rawName != null && Objects.equals(rawName, that.rawName);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(rawName);
    }
}

