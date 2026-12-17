package by.beloil.ai.mdm.service;

import by.beloil.ai.mdm.config.AppConfig;
import by.beloil.ai.mdm.llm.NomenclatureVerifierAgent;
import by.beloil.ai.mdm.llm.VerificationBatchResponse;
import by.beloil.ai.mdm.model.CanonicalGoodsItem;
import by.beloil.ai.mdm.model.DictionaryStatus;
import by.beloil.ai.mdm.model.NomenclatureDictEntity;
import by.beloil.ai.mdm.model.RawNomenclatureItem;
import by.beloil.ai.mdm.repository.NomenclatureRepository;
import by.beloil.ai.mdm.retrieval.CandidateMatch;
import by.beloil.ai.mdm.retrieval.CatalogType;
import by.beloil.ai.mdm.retrieval.NomenclatureIndex;
import by.beloil.ai.mdm.retrieval.QdrantSemanticRetriever;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NomenclatureResolutionServiceTest {

    @Mock
    private NomenclatureRepository repository;

    @Mock
    private QdrantSemanticRetriever qdrantRetriever;

    @Mock
    private NomenclatureVerifierAgent verifierAgent;

    private AppConfig appConfig;
    private NomenclatureIndex nomenclatureIndex;
    private NomenclatureResolutionService service;

    @BeforeEach
    void setUp() {
        appConfig = new AppConfig();
        // Lower auto_verify_min_score slightly so lexical matches around ~0.75-0.85 confirmed by LLM get AUTO_VERIFIED
        appConfig.getNomenclature().getMatching().setAutoVerifyMinScore(0.70);
        nomenclatureIndex = new NomenclatureIndex();
        lenient().when(qdrantRetriever.search(anyString(), anyInt())).thenReturn(List.of());

        service = new NomenclatureResolutionService(
                appConfig,
                repository,
                nomenclatureIndex,
                qdrantRetriever,
                verifierAgent
        );
    }

    @Test
    @DisplayName("Should reject label 'Контрэтикетка Керосин 200 л' even if LLM erroneously returns MATCH for 'Керосин КО-200л.'")
    void shouldRejectCounterLabelForKerosene() {
        String rawName = "Контрэтикетка Керосин 200 л";
        CanonicalGoodsItem keroseneCandidate = new CanonicalGoodsItem(388069L, "Керосин КО-200л.", null);

        when(repository.loadAllCanonicalGoods()).thenReturn(List.of(keroseneCandidate));
        when(repository.loadAllCanonicalOil()).thenReturn(List.of());
        when(repository.loadUnprocessedNomenclature(true))
                .thenReturn(List.of(new RawNomenclatureItem(rawName, null)));

        // Simulate an LLM hallucination returning MATCH for the label against actual kerosene
        VerificationBatchResponse.DecisionItem falseMatchDecision = new VerificationBatchResponse.DecisionItem();
        falseMatchDecision.setItemIndex(1);
        falseMatchDecision.setSelectedCandidate(1);
        falseMatchDecision.setVerdict("MATCH");

        lenient().when(verifierAgent.verifyBatch(anyList())).thenReturn(Map.of(1, falseMatchDecision));

        // Capture a snapshot copy inside the mock answer so subsequent list.clear() cannot affect assertions
        List<NomenclatureDictEntity> capturedEntities = new ArrayList<>();
        when(repository.saveResolvedBatch(anyList())).thenAnswer(inv -> {
            List<NomenclatureDictEntity> batch = inv.getArgument(0);
            capturedEntities.addAll(batch);
            return batch.size();
        });

        int savedCount = service.execute(true);

        assertEquals(1, savedCount);
        assertEquals(1, capturedEntities.size());

        NomenclatureDictEntity saved = capturedEntities.get(0);
        assertEquals(rawName, saved.getRawName());
        assertEquals(DictionaryStatus.REJECTED, saved.getStatus());
        assertEquals(0L, saved.getIdMDM());
        assertEquals(BigDecimal.ZERO, saved.getIdMDMNomenclatureOil());
        assertNull(saved.getCandidateName());
    }

    @Test
    @DisplayName("Should map 'ТО-28А.02.00.940 Диск Д-260...' to canonical 'Диск ТО-28А.02.00.940 Д-260 резинка+ступица' (IdMDM=631679)")
    void shouldResolveTo28aDiskWhenLlmConfirmsMatch() {
        String rawName = "ТО-28А.02.00.940 Диск Д-260 (резинка+цельная ступица) (МЭР-24.02.65.030)";
        String canonicalName = "Диск ТО-28А.02.00.940 Д-260 резинка+ступица";
        long expectedIdMdm = 631679L;

        when(repository.loadAllCanonicalGoods()).thenReturn(List.of(
                new CanonicalGoodsItem(expectedIdMdm, canonicalName, null)
        ));
        when(repository.loadAllCanonicalOil()).thenReturn(List.of());
        when(repository.loadUnprocessedNomenclature(true))
                .thenReturn(List.of(new RawNomenclatureItem(rawName, null)));

        VerificationBatchResponse.DecisionItem matchDecision = new VerificationBatchResponse.DecisionItem();
        matchDecision.setItemIndex(1);
        matchDecision.setSelectedCandidate(1);
        matchDecision.setVerdict("MATCH");

        when(verifierAgent.verifyBatch(anyList())).thenReturn(Map.of(1, matchDecision));

        List<NomenclatureDictEntity> capturedEntities = new ArrayList<>();
        when(repository.saveResolvedBatch(anyList())).thenAnswer(inv -> {
            List<NomenclatureDictEntity> batch = inv.getArgument(0);
            capturedEntities.addAll(batch);
            return batch.size();
        });

        int savedCount = service.execute(true);

        assertEquals(1, savedCount);
        assertEquals(1, capturedEntities.size());

        NomenclatureDictEntity saved = capturedEntities.get(0);
        assertEquals(rawName, saved.getRawName());
        assertEquals(DictionaryStatus.AUTO_VERIFIED, saved.getStatus());
        assertEquals(expectedIdMdm, saved.getIdMDM());
        assertEquals(BigDecimal.ZERO, saved.getIdMDMNomenclatureOil());
        assertEquals(canonicalName, saved.getCandidateName());
    }

    @Test
    @DisplayName("Should resolve 'Заплатка резиновая... арт. № DC108-72' to canonical 'art. № DC108-35' (IdMDM=292274) with AUTO_VERIFIED status")
    void shouldAutoVerifyRubberPatchWithArticleVariant() {
        String rawName = "Заплатка резиновая для ремонта колес ТС овальная, арт. № DC108-72";
        String canonicalName = "Заплатка резиновая для ремонта колес ТС овальная, арт. № DC108-35";
        long expectedIdMdm = 292274L;

        when(repository.loadAllCanonicalGoods()).thenReturn(List.of(
                new CanonicalGoodsItem(expectedIdMdm, canonicalName, null)
        ));
        when(repository.loadAllCanonicalOil()).thenReturn(List.of());
        when(repository.loadUnprocessedNomenclature(true))
                .thenReturn(List.of(new RawNomenclatureItem(rawName, null)));

        VerificationBatchResponse.DecisionItem matchDecision = new VerificationBatchResponse.DecisionItem();
        matchDecision.setItemIndex(1);
        matchDecision.setSelectedCandidate(1);
        matchDecision.setVerdict("MATCH");

        when(verifierAgent.verifyBatch(anyList())).thenReturn(Map.of(1, matchDecision));

        List<NomenclatureDictEntity> capturedEntities = new ArrayList<>();
        when(repository.saveResolvedBatch(anyList())).thenAnswer(inv -> {
            List<NomenclatureDictEntity> batch = inv.getArgument(0);
            capturedEntities.addAll(batch);
            return batch.size();
        });

        int savedCount = service.execute(true);

        assertEquals(1, savedCount);
        assertEquals(1, capturedEntities.size());

        NomenclatureDictEntity saved = capturedEntities.get(0);
        assertEquals(rawName, saved.getRawName());
        assertEquals(DictionaryStatus.AUTO_VERIFIED, saved.getStatus());
        assertEquals(expectedIdMdm, saved.getIdMDM());
        assertEquals(BigDecimal.ZERO, saved.getIdMDMNomenclatureOil());
        assertEquals(canonicalName, saved.getCandidateName());
    }

    @Test
    @DisplayName("Should retrieve semantic candidate via Qdrant when sparse lexical overlap is zero and quarantine as NEEDS_REVIEW")
    void shouldRetrieveAndResolveCandidateViaQdrantSemanticSearch() {
        String rawName = "Омывайка зимняя -20C 4л";
        String canonicalName = "Жидкость стеклоомывающая низкозамерзающая -20 4 л";
        long expectedIdMdm = 550123L;
        appConfig.getNomenclature().getMatching().setAutoVerifyMinScore(0.92);

        // Sparse index contains an unrelated item so sparse search returns nothing for rawName
        when(repository.loadAllCanonicalGoods()).thenReturn(List.of(
                new CanonicalGoodsItem(1L, "Болт М12х50 оцинкованный", null)
        ));
        when(repository.loadAllCanonicalOil()).thenReturn(List.of());
        when(repository.loadUnprocessedNomenclature(true))
                .thenReturn(List.of(new RawNomenclatureItem(rawName, null)));

        // Qdrant dense search surfaces the synonymous canonical item with cosine score 0.88
        when(qdrantRetriever.search(eq(rawName), anyInt())).thenReturn(List.of(
                new CandidateMatch(CatalogType.GOODS, expectedIdMdm, canonicalName, null, 0.88)
        ));

        VerificationBatchResponse.DecisionItem matchDecision = new VerificationBatchResponse.DecisionItem();
        matchDecision.setItemIndex(1);
        matchDecision.setSelectedCandidate(1);
        matchDecision.setVerdict("MATCH");

        when(verifierAgent.verifyBatch(anyList())).thenReturn(Map.of(1, matchDecision));

        List<NomenclatureDictEntity> capturedEntities = new ArrayList<>();
        when(repository.saveResolvedBatch(anyList())).thenAnswer(inv -> {
            List<NomenclatureDictEntity> batch = inv.getArgument(0);
            capturedEntities.addAll(batch);
            return batch.size();
        });

        int savedCount = service.execute(true);

        assertEquals(1, savedCount);
        verify(qdrantRetriever).syncCatalogIfNeeded(anyList(), anyList());

        NomenclatureDictEntity saved = capturedEntities.get(0);
        assertEquals(rawName, saved.getRawName());
        assertEquals(expectedIdMdm, saved.getIdMDM());
        assertEquals(canonicalName, saved.getCandidateName());
        // Hybrid score = 0.88 * 0.35 (denseWeight) = 0.308 < 0.70 (autoVerifyMinScore) -> NEEDS_REVIEW
        assertEquals(DictionaryStatus.NEEDS_REVIEW, saved.getStatus());
    }
}

