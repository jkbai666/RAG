package local.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class KeywordIndexTest {
    @Test void chineseSegmentationFindsTheRelevantChunkWithoutRequiringWholeQuerySubstring() {
        try (var index = new KeywordIndex()) {
            var sources = List.of(source("policy", "供应链融资的担保方式包括应收账款质押。"),
                    source("travel", "员工出差交通费用按月报销。"));
            assertThat(index.search("融资担保", 10, () -> sources)).containsExactly("policy");
            assertThat(index.search("天文学火星轨道", 10, () -> sources)).isEmpty();
        }
    }

    @Test void exactIdentifierBoostDistinguishesPunctuationAndIsCaseInsensitive() {
        try (var index = new KeywordIndex()) {
            var sources = List.of(source("other", "LQ-30 产品介绍。"),
                    source("split", "LQ 3 产品介绍。"), source("exact", "LQ-3 产品介绍。"));
            assertThat(index.search("lq-3", 3, () -> sources)).startsWith("exact");
        }
    }

    @Test void exactFeesDatesAndAsciiWordsOutrankSimilarAnalyzedTerms() {
        try (var index = new KeywordIndex()) {
            var sources = List.of(source("other", "费用 0.50%，金额 1,200.00，日期 2026-12-02，fees。"),
                    source("exact", "费用 0.35%，金额 1,200.50，日期 2026-12-01，FEES。"));
            for (String query : List.of("0.35%", "1,200.50", "2026-12-01")) {
                assertThat(index.search(query, 2, () -> sources)).startsWith("exact");
            }
            assertThat(index.search("fees", 2, () -> sources)).containsExactlyInAnyOrder("other", "exact");
            assertThat(index.search("987654321", 2, () -> sources)).isEmpty();
        }
    }

    @Test void bm25RanksTermFrequencyAgainstAnOtherwiseEqualDocument() {
        try (var index = new KeywordIndex()) {
            var sources = List.of(source("less", "融资 担保 担保 担保"),
                    source("more", "融资 融资 融资 担保"));
            assertThat(index.search("融资", 2, () -> sources)).containsExactly("more", "less");
        }
    }

    @Test void loadsOncePerGenerationAndIndexesOnlyTheSuppliedSources() {
        try (var index = new KeywordIndex()) {
            var calls = new AtomicInteger();
            Supplier<List<ApiTypes.Source>> loader = () -> {
                calls.incrementAndGet();
                return List.of(source("old", "融资 oldonly"));
            };
            assertThat(calls).hasValue(0);
            assertThat(index.search("融资", 10, loader)).containsExactly("old");
            assertThat(index.search("融资", 10, () -> { throw new AssertionError("cached"); }))
                    .containsExactly("old");
            assertThat(index.search("融资", 10, loader)).containsExactly("old");
            assertThat(calls).hasValue(1);
            index.invalidate();
            assertThat(index.search("融资", 10, () -> List.of(source("new", "融资"))))
                    .containsExactly("new");
            assertThat(index.search("oldonly", 10, loader)).isEmpty();
            assertThat(calls).hasValue(1);
        }
    }

    @Test void emptySnapshotsAreFreshUntilInvalidated() {
        try (var index = new KeywordIndex()) {
            var calls = new AtomicInteger();
            Supplier<List<ApiTypes.Source>> loader = () -> { calls.incrementAndGet(); return List.of(); };
            assertThat(index.search("融资", 100, loader)).isEmpty();
            assertThat(index.search("融资", 100, loader)).isEmpty();
            assertThat(calls).hasValue(1);
            index.invalidate();
            assertThat(index.search("融资", 100, () -> List.of(source("new", "融资"))))
                    .containsExactly("new");
        }
    }

    @Test void blankQueriesDoNotLoadAndLimitsAreStrictlyBounded() {
        try (var index = new KeywordIndex()) {
            Supplier<List<ApiTypes.Source>> loader = () -> { throw new AssertionError("should not load"); };
            assertThat(index.search(null, 1, loader)).isEmpty();
            assertThat(index.search("", 100, loader)).isEmpty();
            assertThat(index.search(" \n\t", 10, loader)).isEmpty();
            for (int limit : new int[] {Integer.MIN_VALUE, -1, 0, 101, Integer.MAX_VALUE}) {
                assertThatIllegalArgumentException().isThrownBy(() -> index.search("融资", limit, loader));
            }
        }
    }

    @Test void noParserOperatorsWildcardsOrMatchAllAreInterpreted() {
        try (var index = new KeywordIndex()) {
            var sources = List.of(source("available", "供应链融资政策"));
            for (String query : List.of("*:*", "id:*", "unrelated*", "NOT unrelated", "\"[{}]~^")) {
                assertThat(index.search(query, 10, () -> sources)).isEmpty();
            }
            assertThat(index.search("+融资 -unrelated", 10, () -> sources)).containsExactly("available");
        }
    }

    @Test void filenamesAreSearchableAndChunkIdsAreDeduplicatedWithoutCollapsingDocuments() {
        try (var index = new KeywordIndex()) {
            var first = new ApiTypes.Source("a", "same-document", "LQ-3融资指南.md", 0, "担保", null, null);
            var second = new ApiTypes.Source("b", "same-document", "LQ-3融资指南.md", 1, "担保", null, null);
            var duplicate = new ApiTypes.Source("a", "same-document", "LQ-3融资指南.md", 2, "污染", null, null);
            var sources = List.of(first, duplicate, second);
            assertThat(index.search("lq-3", 10, () -> sources)).containsExactly("a", "b");
            assertThat(index.search("污染", 10, () -> sources)).isEmpty();
            index.invalidate();
            assertThat(index.search("lq-3", 10, () -> sources)).containsExactly("a", "b");
        }
    }

    @Test void honorsCandidateLimitsAndHandlesManyQueryTerms() {
        try (var index = new KeywordIndex()) {
            var sources = IntStream.range(0, 120).mapToObj(i -> source("c" + i, "融资 term0")).toList();
            assertThat(index.search("融资", 1, () -> sources)).containsExactly("c0");
            assertThat(index.search("融资", 100, () -> sources)).hasSize(100).doesNotHaveDuplicates();
            String query = IntStream.range(0, 2000).mapToObj(i -> "term" + i).reduce("", (a, b) -> a + " " + b);
            assertThat(index.search(query, 10, () -> sources)).hasSize(10);
        }
    }

    @Test void failedLoaderRetriesAndNeverFallsBackToInvalidatedSources() {
        try (var index = new KeywordIndex()) {
            assertThat(index.search("融资", 10, () -> List.of(source("old", "融资"))))
                    .containsExactly("old");
            index.invalidate();
            var calls = new AtomicInteger();
            Supplier<List<ApiTypes.Source>> loader = () -> {
                if (calls.incrementAndGet() == 1) throw new IllegalStateException("load failed");
                return List.of(source("new", "融资"));
            };
            assertThatIllegalStateException().isThrownBy(() -> index.search("融资", 10, loader));
            assertThat(index.search("融资", 10, loader)).containsExactly("new");
            assertThat(calls).hasValue(2);
        }
    }

    @Test void failedPartialBuildAndNullLoadRemainRetryable() {
        try (var index = new KeywordIndex()) {
            assertThatNullPointerException().isThrownBy(() -> index.search("融资", 10, () -> null));
            var invalid = new ApiTypes.Source("invalid", "doc", null, 0, null, null, null);
            assertThatNullPointerException().isThrownBy(() -> index.search("融资", 10,
                    () -> List.of(source("partial", "融资"), invalid)));
            assertThat(index.search("融资", 10, () -> List.of(source("complete", "融资"))))
                    .containsExactly("complete");
        }
    }

    @Test void concurrentSearchesShareExactlyOneRefreshForEachGeneration() throws Exception {
        try (var index = new KeywordIndex()) {
            var pool = Executors.newFixedThreadPool(8);
            try {
                var calls = new AtomicInteger();
                for (int generation = 0; generation < 2; generation++) {
                    index.invalidate();
                    var entered = new CountDownLatch(1);
                    var release = new CountDownLatch(1);
                    Supplier<List<ApiTypes.Source>> loader = () -> {
                        calls.incrementAndGet();
                        entered.countDown();
                        await(release);
                        return List.of(source("one", "融资"));
                    };
                    var futures = new ArrayList<Future<List<String>>>();
                    try {
                        for (int i = 0; i < 8; i++) futures.add(pool.submit(() -> index.search("融资", 10, loader)));
                        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    } finally {
                        release.countDown();
                    }
                    for (var future : futures) assertThat(future.get(10, TimeUnit.SECONDS)).containsExactly("one");
                    assertThat(calls).hasValue(generation + 1);
                }
            } finally {
                pool.shutdownNow();
                assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test void invalidationDuringRefreshCannotExposeThePreviousGenerationAfterReturning() throws Exception {
        try (var index = new KeywordIndex()) {
            var pool = Executors.newFixedThreadPool(2);
            var release = new CountDownLatch(1);
            try {
                var entered = new CountDownLatch(1);
                var loading = pool.submit(() -> index.search("融资", 10, () -> {
                    entered.countDown();
                    await(release);
                    return List.of(source("old", "融资"));
                }));
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var invalidating = pool.submit(index::invalidate);
                release.countDown();
                assertThat(loading.get(10, TimeUnit.SECONDS)).containsExactly("old");
                invalidating.get(10, TimeUnit.SECONDS);
                assertThat(index.search("融资", 10, () -> List.of(source("new", "融资"))))
                        .containsExactly("new");
            } finally {
                release.countDown();
                pool.shutdownNow();
                assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test void closeIsIdempotentBeforeLoadAfterLoadAndAfterFailure() {
        for (int state = 0; state < 3; state++) {
            var index = new KeywordIndex();
            if (state == 1) index.search("融资", 10, () -> List.of(source("one", "融资")));
            if (state == 2) assertThatIllegalStateException().isThrownBy(() -> index.search("融资", 10,
                    () -> { throw new IllegalStateException("unavailable"); }));
            index.close();
            index.close();
            index.invalidate();
            assertThatIllegalStateException().isThrownBy(() -> index.search("融资", 10, List::of));
        }
    }

    @Test void closingDuringRefreshWaitsForTheSearchAndPreventsReuse() throws Exception {
        var index = new KeywordIndex();
        var pool = Executors.newFixedThreadPool(2);
        var release = new CountDownLatch(1);
        try {
            var entered = new CountDownLatch(1);
            var loading = pool.submit(() -> index.search("融资", 10, () -> {
                entered.countDown();
                await(release);
                return List.of(source("one", "融资"));
            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var closing = pool.submit(index::close);
            release.countDown();
            assertThat(loading.get(10, TimeUnit.SECONDS)).containsExactly("one");
            closing.get(10, TimeUnit.SECONDS);
            assertThatIllegalStateException().isThrownBy(() -> index.search("融资", 10, List::of));
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            index.close();
        }
    }

    private static ApiTypes.Source source(String id, String text) {
        return new ApiTypes.Source(id, "doc", "资料.txt", 0, text, null, null);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Timed out waiting for test worker");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }
}
