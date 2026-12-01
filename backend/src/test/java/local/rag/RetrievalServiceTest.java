package local.rag;

import static local.rag.ApiTypes.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.langchain4j.data.embedding.Embedding;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class RetrievalServiceTest {
    final RagRepository repo = mock(RagRepository.class);
    final KeywordIndex keyword = mock(KeywordIndex.class);
    final Reranker reranker = mock(Reranker.class);
    final RetrievalProperties properties = new RetrievalProperties();
    final FakeGateway gateway = new FakeGateway();

    RetrievalService service(List<String> vectors, List<String> keywords) {
        gateway.ids = vectors;
        Stream.concat(vectors.stream(), keywords.stream()).distinct().forEach(id ->
            when(repo.readySource(id)).thenReturn(source(id)));
        when(keyword.search(anyString(), anyInt(), any())).thenReturn(keywords);
        return new RetrievalService(repo, gateway, keyword, reranker, properties);
    }

    static Source source(String id) { return new Source(id, "doc", "evidence.txt", 1, "text " + id, null, null); }
    static List<String> ids(List<Source> sources) { return sources.stream().map(Source::chunkId).toList(); }

    @Test void defaultLimitsEqualRrfDeduplicationAndImmutableStages() {
        var retrieval = service(List.of("a", "a", "b"), List.of("b", "c", "b"));
        var result = retrieval.retrieve("question");
        assertThat(gateway.limit).isEqualTo(20);
        verify(keyword).search(eq("question"), eq(20), any());
        assertThat(ids(result.finalSources())).containsExactly("b", "a", "c");
        var trace = result.diagnostics();
        assertThat(trace.vectorIds()).containsExactly("a", "a", "b");
        assertThat(trace.fused().get(0).score()).isCloseTo(1.0 / 61 + 1.0 / 62, within(1e-12));
        assertThat(trace.fused().get(1).score()).isCloseTo(1.0 / 61, within(1e-12));
        assertThat(trace.fused().get(2).score()).isCloseTo(1.0 / 62, within(1e-12));
        assertThat(trace.rerankStatus()).isEqualTo(RetrievalService.RerankStatus.NOT_CONFIGURED);
        assertThat(trace.rerankedIds()).containsExactly("b", "a", "c");
        assertThat(trace.warnings()).containsExactly("RERANK_NOT_CONFIGURED");
        assertThatThrownBy(() -> result.finalSources().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> trace.vectorIds().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> trace.keywordIds().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> trace.fused().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> trace.rerankedIds().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> trace.warnings().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void equalScoresKeepStableFirstOccurrenceAcrossRoutes() {
        var retrieval = service(List.of("a", "b"), List.of("c", "d"));
        for (int i = 0; i < 3; i++)
            assertThat(ids(retrieval.retrieve("q").finalSources())).containsExactly("a", "c", "b", "d");
    }

    @Test void readyFilteringPrecedesFusionCapAndAllThirtyAreRankedBeforeTopFive() {
        properties.setVectorCandidates(100);
        properties.setKeywordCandidates(100);
        var vectorIds = IntStream.range(0, 40).mapToObj(i -> "v" + i).toList();
        var keywordIds = IntStream.range(0, 40).mapToObj(i -> "k" + i).toList();
        var retrieval = service(vectorIds, keywordIds);
        for (int i = 0; i < 35; i++) when(repo.readySource("v" + i)).thenReturn(null);
        when(reranker.configured()).thenReturn(true);
        when(reranker.rank(eq("q"), anyList())).thenAnswer(call -> {
            List<String> texts = call.getArgument(1);
            assertThat(texts).hasSize(30).contains("text k24");
            assertThat(texts).noneMatch(t -> t.matches("text v([0-9]|[12][0-9]|3[0-4])"));
            return IntStream.range(0, texts.size()).mapToObj(i -> new Reranker.Ranked(i, i / 30.0)).toList();
        });
        var result = retrieval.retrieve("q");
        assertThat(result.diagnostics().fused()).hasSize(30);
        assertThat(result.diagnostics().rerankedIds()).hasSize(30);
        assertThat(result.diagnostics().rerankStatus()).isEqualTo(RetrievalService.RerankStatus.APPLIED);
        var reverse = new ArrayList<>(result.diagnostics().fused().stream().map(RetrievalService.Fused::chunkId).toList());
        java.util.Collections.reverse(reverse);
        assertThat(result.diagnostics().rerankedIds()).containsExactlyElementsOf(reverse);
        assertThat(ids(result.finalSources())).containsExactlyElementsOf(reverse.subList(0, 5));
    }

    @Test void routeResultsAreBoundedEvenWhenAdapterIgnoresLimit() {
        properties.setVectorCandidates(2); properties.setKeywordCandidates(1);
        var result = service(List.of("a", "b", "ignored"), List.of("c", "ignored2")).retrieve("q");
        assertThat(result.diagnostics().vectorIds()).containsExactly("a", "b");
        assertThat(result.diagnostics().keywordIds()).containsExactly("c");
        assertThat(ids(result.finalSources())).containsExactly("a", "c", "b");
    }

    @Test void absentUnreadyAndDeletedCandidatesNeverReachRanker() {
        var retrieval = service(List.of("gone", "ready"), List.of("failed"));
        when(repo.readySource("gone")).thenReturn(null);
        when(repo.readySource("failed")).thenReturn(null);
        when(reranker.configured()).thenReturn(true);
        when(reranker.rank("q", List.of("text ready"))).thenReturn(List.of(new Reranker.Ranked(0, .9)));
        var result = retrieval.retrieve("q");
        verify(reranker).rank("q", List.of("text ready"));
        assertThat(ids(result.finalSources())).containsExactly("ready");
    }

    static Stream<List<Reranker.Ranked>> badRankings() {
        return Stream.of(null, List.of(), List.of(new Reranker.Ranked(0, .5)),
            List.of(new Reranker.Ranked(0, .9), new Reranker.Ranked(0, .5)),
            List.of(new Reranker.Ranked(-1, .9), new Reranker.Ranked(1, .5)),
            List.of(new Reranker.Ranked(2, .9), new Reranker.Ranked(1, .5)),
            List.of(new Reranker.Ranked(0, Double.NaN), new Reranker.Ranked(1, .5)),
            List.of(new Reranker.Ranked(0, Double.POSITIVE_INFINITY), new Reranker.Ranked(1, .5)),
            List.of(new Reranker.Ranked(0, -.1), new Reranker.Ranked(1, .5)),
            List.of(new Reranker.Ranked(0, 1.01), new Reranker.Ranked(1, .5)),
            java.util.Arrays.asList(null, new Reranker.Ranked(1, .5)));
    }

    @ParameterizedTest @MethodSource("badRankings")
    void rejectsEntireBadRankingWithoutPartialSelection(List<Reranker.Ranked> bad) {
        var retrieval = service(List.of("a", "b"), List.of());
        when(reranker.configured()).thenReturn(true);
        when(reranker.rank(anyString(), anyList())).thenReturn(bad);
        var result = retrieval.retrieve("q");
        assertThat(ids(result.finalSources())).containsExactly("a", "b");
        assertThat(result.diagnostics().rerankedIds()).containsExactly("a", "b");
        assertThat(result.diagnostics().rerankStatus()).isEqualTo(RetrievalService.RerankStatus.INVALID_RESPONSE);
    }

    @Test void failedRerankerKeepsCompleteFusedOrderAndLogsOnlySafeCode(CapturedOutput output) {
        var retrieval = service(List.of("a", "b"), List.of("c"));
        when(reranker.configured()).thenReturn(true);
        when(reranker.rank(anyString(), anyList())).thenThrow(new IllegalStateException("SECRET https://private.invalid raw body"));
        var result = retrieval.retrieve("q");
        assertThat(ids(result.finalSources())).containsExactly("a", "c", "b");
        assertThat(result.diagnostics().rerankedIds()).containsExactly("a", "c", "b");
        assertThat(result.diagnostics().warnings()).containsExactly("RERANK_FAILED");
        assertThat(result.diagnostics().rerankStatus()).isEqualTo(RetrievalService.RerankStatus.FAILED);
        assertThat(output.getAll()).contains("RERANK_FAILED").doesNotContain("SECRET", "private.invalid", "raw body");
    }

    @Test void equalRerankerScoresKeepFusedOrder() {
        var retrieval = service(List.of("a", "b"), List.of("c"));
        when(reranker.configured()).thenReturn(true);
        when(reranker.rank(anyString(), anyList())).thenReturn(List.of(
            new Reranker.Ranked(2, .5), new Reranker.Ranked(1, .5), new Reranker.Ranked(0, .5)));
        assertThat(ids(retrieval.retrieve("q").finalSources())).containsExactly("a", "c", "b");
    }

    @Test void typedRerankerFailurePreservesSafeReasonWithoutExceptionMessages(CapturedOutput output) {
        var retrieval = service(List.of("a"), List.of());
        when(reranker.configured()).thenReturn(true);
        var failure = new Reranker.Failure("RERANK_TIMEOUT");
        failure.initCause(new RuntimeException("SECRET https://private.invalid raw body"));
        when(reranker.rank(anyString(), anyList())).thenThrow(failure);
        assertThat(retrieval.retrieve("q").diagnostics().warnings()).containsExactly("RERANK_TIMEOUT");
        doThrow(new Reranker.Failure("INVALID_INPUT")).when(reranker).rank(anyString(), anyList());
        assertThat(retrieval.retrieve("q").diagnostics().warnings()).containsExactly("INVALID_INPUT");
        doThrow(new Reranker.Failure("SECRET raw body")).when(reranker).rank(anyString(), anyList());
        assertThat(retrieval.retrieve("q").diagnostics().warnings()).containsExactly("RERANK_ERROR");
        assertThat(output.getAll()).doesNotContain("SECRET", "private.invalid", "raw body");
    }

    @Test void failedVectorDegradesToValidKeywordRoute() {
        var retrieval = service(List.of(), List.of("keyword"));
        gateway.failure = new IllegalStateException("SECRET");
        var result = retrieval.retrieve("q");
        assertThat(ids(result.finalSources())).containsExactly("keyword");
        assertThat(result.diagnostics().warnings()).contains("VECTOR_RETRIEVAL_FAILED");
    }

    @Test void failedEmbeddingAlsoDegradesToValidKeywordRoute() {
        var retrieval = service(List.of(), List.of("keyword"));
        gateway.embeddingFailure = true;
        assertThat(ids(retrieval.retrieve("q").finalSources())).containsExactly("keyword");
    }

    @Test void failedKeywordDegradesToValidVectorRoute() {
        var retrieval = service(List.of("vector"), List.of());
        when(keyword.search(anyString(), anyInt(), any())).thenThrow(new IllegalStateException("SECRET"));
        var result = retrieval.retrieve("q");
        assertThat(ids(result.finalSources())).containsExactly("vector");
        assertThat(result.diagnostics().warnings()).contains("KEYWORD_RETRIEVAL_FAILED");
    }

    @Test void failureWithEmptyOrOnlyInvalidSurvivorsIsServiceError(CapturedOutput output) {
        var retrieval = service(List.of(), List.of("deleted"));
        when(repo.readySource("deleted")).thenReturn(null);
        gateway.failure = new IllegalStateException("SECRET raw body");
        assertThatThrownBy(() -> retrieval.retrieve("q")).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status).isEqualTo(502); assertThat(e.code).isEqualTo("RETRIEVAL_FAILED");
            assertThat(e.getMessage()).doesNotContain("SECRET", "raw body");
        });
        when(keyword.search(anyString(), anyInt(), any())).thenReturn(List.of());
        assertThatThrownBy(() -> retrieval.retrieve("q")).isInstanceOf(ApiException.class);
        when(keyword.search(anyString(), anyInt(), any())).thenThrow(new IllegalStateException("SECRET"));
        assertThatThrownBy(() -> retrieval.retrieve("q")).isInstanceOf(ApiException.class);
        assertThat(output.getAll()).doesNotContain("SECRET", "raw body");
        verifyNoInteractions(reranker);
    }

    @Test void emptySuccessfulRoutesAreInsufficientWithoutRerankerCall() {
        var result = service(List.of(), List.of()).retrieve("q");
        assertThat(result.finalSources()).isEmpty();
        assertThat(result.diagnostics().rerankStatus()).isEqualTo(RetrievalService.RerankStatus.EMPTY);
        assertThat(result.diagnostics().warnings()).isEmpty();
        verifyNoInteractions(reranker);
    }

    @Test void vectorModeUsesOriginalFiveAndOriginalExceptionsWithoutOtherRoutes() {
        properties.setMode(RetrievalProperties.Mode.VECTOR);
        properties.setTopK(1);
        var retrieval = service(List.of("a", "b", "c", "d", "e", "f"), List.of());
        var result = retrieval.retrieve("q");
        assertThat(result.finalSources()).hasSize(5);
        assertThat(gateway.legacyCalls.get()).isEqualTo(1);
        assertThat(gateway.limit).isZero();
        assertThat(result.diagnostics().rerankStatus()).isEqualTo(RetrievalService.RerankStatus.VECTOR);
        verifyNoInteractions(reranker);
        verify(keyword, never()).search(anyString(), anyInt(), any());
        var failure = new ApiException(504, "UPSTREAM_TIMEOUT", "safe timeout");
        gateway.failure = failure;
        assertThatThrownBy(() -> retrieval.retrieve("q")).isSameAs(failure);
    }

    @Test void invalidateDelegatesAndLegacyInvalidationIsNoOp() {
        service(List.of(), List.of()).invalidate();
        verify(keyword).invalidate();
        clearInvocations(repo);
        RetrievalService.legacyVector(repo, gateway).invalidate();
        verifyNoInteractions(repo);
    }

    @Test void propertiesRejectUnboundedRequestsAndGatewayRejectsBeforeAnyHttp() {
        properties.validate();
        properties.setVectorCandidates(0); assertThatIllegalArgumentException().isThrownBy(properties::validate);
        properties.setVectorCandidates(101); assertThatIllegalArgumentException().isThrownBy(properties::validate);
        properties.setVectorCandidates(100); properties.setKeywordCandidates(101);
        assertThatIllegalArgumentException().isThrownBy(properties::validate);
        properties.setKeywordCandidates(100); properties.setFusedCandidates(31);
        assertThatIllegalArgumentException().isThrownBy(properties::validate);
        properties.setFusedCandidates(30); properties.setRrfK(0);
        assertThatIllegalArgumentException().isThrownBy(properties::validate);
        properties.setRrfK(60); properties.setTopK(6);
        assertThatIllegalArgumentException().isThrownBy(properties::validate);
        properties.setTopK(5); properties.setMode(null);
        assertThatIllegalArgumentException().isThrownBy(properties::validate);
        var p = new RagProperties("http://127.0.0.1:1", "test", "", "", "", "", "", "", 0, 1, 1, 64, 4000, 800, 100, .6);
        var realGateway = new LangChainGateway(p);
        assertThatIllegalArgumentException().isThrownBy(() -> realGateway.retrieve(Embedding.from(new float[]{1}), 0));
        assertThatIllegalArgumentException().isThrownBy(() -> realGateway.retrieve(Embedding.from(new float[]{1}), 101));
    }

    static class FakeGateway implements ModelGateway {
        List<String> ids = List.of();
        int limit;
        final AtomicInteger legacyCalls = new AtomicInteger();
        RuntimeException failure;
        boolean embeddingFailure;
        public List<Embedding> embed(List<String> texts) {
            if (embeddingFailure) throw new IllegalStateException("SECRET");
            return List.of(Embedding.from(new float[]{1, 0}));
        }
        public void index(List<Chunk> chunks, List<Embedding> embeddings) { throw new AssertionError(); }
        public List<String> retrieve(Embedding embedding) {
            legacyCalls.incrementAndGet();
            if (failure != null) throw failure;
            return ids;
        }
        public List<String> retrieve(Embedding embedding, int maxResults) {
            limit = maxResults;
            if (failure != null) throw failure;
            return ids;
        }
        public void remove(List<String> ids) { throw new AssertionError(); }
        public String generate(String system, String user) { throw new AssertionError(); }
    }
}
