package by.beloil.ai.mdm.retrieval;

import by.beloil.ai.mdm.model.CanonicalGoodsItem;
import by.beloil.ai.mdm.model.DictionaryStatus;
import by.beloil.ai.mdm.model.NomenclatureDictEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NomenclatureIndexTest {

    private NomenclatureIndex nomenclatureIndex;

    @BeforeEach
    void setUp() {
        nomenclatureIndex = new NomenclatureIndex();
    }

    @Test
    @DisplayName("Should rank matching TO-28A disk assembly (IdMDM=631679) as top-1 candidate")
    void shouldRankExactTechnicalPartAtTop() {
        String rawName = "ТО-28А.02.00.940 Диск Д-260 (резинка+цельная ступица) (МЭР-24.02.65.030)";
        String expectedCanonicalName = "Диск ТО-28А.02.00.940 Д-260 резинка+ступица";
        long expectedIdMdm = 631679L;

        List<CanonicalGoodsItem> catalog = List.of(
                new CanonicalGoodsItem(expectedIdMdm, expectedCanonicalName, "Запчасти ТО-28"),
                new CanonicalGoodsItem(631680L, "Диск ТО-28А.02.00.950 Д-260 резинка+ступица", "Запчасти ТО-28"),
                new CanonicalGoodsItem(631681L, "Диск ТО-28А.02.00.940 Д-245 без ступицы", "Запчасти ТО-28"),
                new CanonicalGoodsItem(100500L, "Ступица колеса Д-260 в сборе", "Запчасти Д-260")
        );

        nomenclatureIndex.build(catalog, List.of());

        List<CandidateMatch> candidates = nomenclatureIndex.findTopCandidates(rawName, null, 5);

        assertFalse(candidates.isEmpty(), "Expected non-empty candidate list");

        CandidateMatch top = candidates.get(0);
        assertEquals(CatalogType.GOODS, top.catalogType());
        assertEquals(expectedIdMdm, top.id(), "Expected IdMDM=631679 to be ranked #1");
        assertEquals(expectedCanonicalName, top.canonicalName());
        assertTrue(top.score() >= 0.70,
                () -> "Expected top candidate score >= 0.70 to pass needs_review threshold, but was: " + top.score());

        // Verify entity mapping for persistence
        NomenclatureDictEntity entity = NomenclatureDictEntity.forGoods(
                rawName,
                top.id(),
                top.canonicalName(),
                DictionaryStatus.AUTO_VERIFIED
        );
        assertEquals(rawName, entity.getRawName());
        assertEquals(expectedIdMdm, entity.getIdMDM());
        assertEquals(BigDecimal.ZERO, entity.getIdMDMNomenclatureOil());
        assertEquals(expectedCanonicalName, entity.getCandidateName());
        assertEquals(DictionaryStatus.AUTO_VERIFIED, entity.getStatus());
    }

    @Test
    @DisplayName("Should rank correct part number higher than distractors with different drawing or engine codes")
    void shouldPenalizeWrongNodeOrEngineNumber() {
        String rawName = "ТО-28А.02.00.940 Диск Д-260 (резинка+цельная ступица) (МЭР-24.02.65.030)";

        List<CanonicalGoodsItem> catalog = List.of(
                new CanonicalGoodsItem(631679L, "Диск ТО-28А.02.00.940 Д-260 резинка+ступица", null),
                new CanonicalGoodsItem(631680L, "Диск ТО-28А.02.00.950 Д-260 резинка+ступица", null),
                new CanonicalGoodsItem(631681L, "Диск ТО-28А.02.00.940 Д-245 резинка+ступица", null)
        );

        nomenclatureIndex.build(catalog, List.of());
        List<CandidateMatch> candidates = nomenclatureIndex.findTopCandidates(rawName, null, 3);

        assertEquals(3, candidates.size());
        assertEquals(631679L, candidates.get(0).id());
        assertTrue(candidates.get(0).score() > candidates.get(1).score(),
                "Exact drawing & engine match must score strictly higher than wrong drawing/engine code");
    }
}

