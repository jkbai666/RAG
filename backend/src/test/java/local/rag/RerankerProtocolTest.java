package local.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.stereotype.Component;

/** Only loopback HTTP fixtures; no vendor calls or application YAML/keys are loaded. */
class RerankerProtocolTest {
    private static final String KEY = "loopback-rerank-private-key";
    private static final String PRIVATE = "PRIVATE_UPSTREAM_DETAIL";
    private static final String VALID = "{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.5}]}}";
    private final ObjectMapper json = new ObjectMapper();
    private final LinkedBlockingQueue<CapturedRequest> requests = new LinkedBlockingQueue<>();
    private final AtomicInteger hits = new AtomicInteger();
    private final CountDownLatch arrived = new CountDownLatch(1);
    private HttpServer server;
    private ExecutorService executor;
    private RerankProperties properties;
    private volatile String response = VALID;
    private volatile int status = 200;
    private volatile long headerDelayMillis;
    private volatile long bodyDelayMillis;
    private volatile boolean chunked;
    private volatile boolean disconnect;
    private volatile boolean trickle;

    record CapturedRequest(String method, String path, String authorization, String contentType,
                           byte[] bytes, JsonNode body) {}

    @BeforeEach void startLoopback() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "rerank-protocol-fixture");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(executor);
        server.createContext("/", this::respond);
        server.start();
        properties = new RerankProperties();
        properties.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort()
            + "/api/v1/services/rerank/text-rerank?workspace=test-only");
        properties.setApiKey(KEY);
    }

    @AfterEach void stopLoopback() throws InterruptedException {
        if (server != null) server.stop(0);
        if (executor != null) {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    private void respond(HttpExchange exchange) throws IOException {
        hits.incrementAndGet();
        try (exchange) {
            byte[] bytes = exchange.getRequestBody().readAllBytes();
            requests.add(new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst("Content-Type"), bytes, json.readTree(bytes)));
            arrived.countDown();
            if (disconnect) return;
            pause(headerDelayMillis);
            byte[] reply = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            if (status >= 300 && status < 400) {
                exchange.getResponseHeaders().set("Location", "/redirected-private-target");
            }
            exchange.sendResponseHeaders(status, chunked ? 0 : reply.length);
            exchange.getResponseBody().flush();
            if (bodyDelayMillis > 0) {
                exchange.getResponseBody().write(reply, 0, 1);
                exchange.getResponseBody().flush();
                pause(bodyDelayMillis);
                exchange.getResponseBody().write(reply, 1, reply.length - 1);
            } else if (trickle) {
                for (byte value : reply) {
                    exchange.getResponseBody().write(value);
                    exchange.getResponseBody().flush();
                    pause(100);
                }
            } else exchange.getResponseBody().write(reply);
        } catch (IOException ignored) {
            // Deadline and size-limit cancellation intentionally close the server's response stream.
        }
    }

    private static void pause(long millis) throws IOException {
        try { if (millis > 0) Thread.sleep(millis); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Fixture stopped");
        }
    }

    private DashScopeReranker reranker() { return new DashScopeReranker(properties); }
    private List<Reranker.Ranked> rankOne() { return reranker().rank("问题", List.of("候选正文")); }

    private Reranker.Failure failure(String code, org.assertj.core.api.ThrowableAssert.ThrowingCallable operation) {
        Reranker.Failure failure = catchThrowableOfType(Reranker.Failure.class, operation);
        assertThat(failure).isNotNull();
        assertThat(failure.code()).isEqualTo(code);
        assertThat(failure.getMessage()).isEqualTo("Reranking unavailable");
        assertThat(failure.getCause()).isNull();
        StringWriter trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        assertThat(trace.toString()).doesNotContain(KEY, PRIVATE, properties.getEndpoint());
        return failure;
    }

    @Test void defaultsBindingAndComponentsAreIndependentAndRedacted() {
        var defaults = new RerankProperties();
        assertThat(defaults.isEnabled()).isTrue();
        assertThat(defaults.getEndpoint()).isEmpty();
        assertThat(defaults.getApiKey()).isEmpty();
        assertThat(defaults.getModel()).isEqualTo("qwen3-rerank");
        assertThat(defaults.getTimeoutSeconds()).isEqualTo(10);
        assertThat(defaults.getMaxInputBytes()).isEqualTo(120000);
        assertThat(RerankProperties.class.isAnnotationPresent(Component.class)).isTrue();
        assertThat(DashScopeReranker.class.isAnnotationPresent(Component.class)).isTrue();
        assertThat(RerankProperties.class.getAnnotation(ConfigurationProperties.class).prefix()).isEqualTo("rag.rerank");
        var bound = new Binder(new MapConfigurationPropertySource(Map.of(
            "rag.rerank.enabled", "false", "rag.rerank.endpoint", properties.getEndpoint(),
            "rag.rerank.api-key", KEY, "rag.rerank.model", "explicit-model", "rag.rerank.timeout-seconds", "2",
            "rag.rerank.max-input-bytes", "8000"))).bind("rag.rerank", Bindable.of(RerankProperties.class)).get();
        assertThat(bound.isEnabled()).isFalse();
        assertThat(bound.getEndpoint()).isEqualTo(properties.getEndpoint());
        assertThat(bound.getApiKey()).isEqualTo(KEY);
        assertThat(bound.getModel()).isEqualTo("explicit-model");
        assertThat(bound.getTimeoutSeconds()).isEqualTo(2);
        assertThat(bound.getMaxInputBytes()).isEqualTo(8000);
        assertThat(bound.toString()).contains("<redacted>").doesNotContain(KEY, properties.getEndpoint(), "explicit-model");
    }

    @ParameterizedTest @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 120001, Integer.MAX_VALUE})
    void inputBudgetHasHardBounds(int budget) {
        assertThatExceptionOfType(IllegalArgumentException.class).isThrownBy(() -> properties.setMaxInputBytes(budget));
        assertThat(properties.getMaxInputBytes()).isEqualTo(120000);
    }

    @ParameterizedTest @ValueSource(ints = {-1, 0, 61, Integer.MAX_VALUE})
    void timeoutHasHardBounds(int timeout) {
        assertThatExceptionOfType(IllegalArgumentException.class).isThrownBy(() -> properties.setTimeoutSeconds(timeout));
        assertThat(properties.getTimeoutSeconds()).isEqualTo(10);
    }

    @Test void sendsExactNativeProtocolAndSortsScoresWithInputOrderTies() throws Exception {
        response = """
            {"request_id":"fixture","output":{"results":[
              {"index":3,"relevance_score":0.8},{"index":1,"relevance_score":0.8},
              {"index":0,"relevance_score":0},{"index":2,"relevance_score":1}]},"usage":{"total_tokens":12}}
            """;
        List<String> documents = List.of("第一段", "line\n\"quoted\"", "emoji😀", "last");
        assertThat(reranker().configured()).isTrue();
        assertThat(reranker().rank("检索问题😀", documents)).containsExactly(
            new Reranker.Ranked(2, 1), new Reranker.Ranked(1, .8), new Reranker.Ranked(3, .8), new Reranker.Ranked(0, 0));
        CapturedRequest request = requests.poll(1, TimeUnit.SECONDS);
        assertThat(request).isNotNull();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/api/v1/services/rerank/text-rerank?workspace=test-only");
        assertThat(request.authorization()).isEqualTo("Bearer " + KEY);
        assertThat(request.contentType()).isEqualTo("application/json");
        assertThat(request.body()).isEqualTo(json.readTree(json.writeValueAsBytes(Map.of(
            "model", "qwen3-rerank", "input", Map.of("query", "检索问题😀", "documents", documents),
            "parameters", Map.of("top_n", 4, "return_documents", false)))));
        assertThat(new String(request.bytes(), StandardCharsets.UTF_8)).doesNotContain(KEY);
        assertThat(hits).hasValue(1);
    }

    @Test void acceptsOptionalUsageAndPreservesExplicitModelAndEndpoint() throws Exception {
        properties.setModel("explicit-frozen-model");
        properties.setEndpoint("http://localhost:" + server.getAddress().getPort() + "/custom-complete-endpoint");
        assertThat(rankOne()).containsExactly(new Reranker.Ranked(0, .5));
        CapturedRequest request = requests.poll(1, TimeUnit.SECONDS);
        assertThat(request.path()).isEqualTo("/custom-complete-endpoint");
        assertThat(request.body().path("model").asText()).isEqualTo("explicit-frozen-model");
    }

    @ParameterizedTest @NullAndEmptySource @ValueSource(strings = {" ", "\t"})
    void missingEndpointKeyOrModelRejectsWithoutHttp(String missing) {
        String endpoint = properties.getEndpoint();
        properties.setEndpoint(missing);
        assertUnavailable();
        properties.setEndpoint(endpoint);
        properties.setApiKey(missing);
        assertUnavailable();
        properties.setApiKey(KEY);
        properties.setModel(missing);
        assertUnavailable();
        assertThat(hits).hasValue(0);
    }

    @Test void disabledWithCompleteConfigurationMakesNoHttpRequest() {
        properties.setEnabled(false);
        assertUnavailable();
        assertThat(hits).hasValue(0);
    }

    private void assertUnavailable() {
        DashScopeReranker client = reranker();
        assertThat(client.configured()).isFalse();
        // Missing configuration wins even if the input itself is invalid.
        Reranker.Failure failure = catchThrowableOfType(Reranker.Failure.class, () -> client.rank(null, null));
        assertThat(failure.code()).isEqualTo("RERANK_NOT_CONFIGURED");
        assertThat(failure.getCause()).isNull();
    }

    @ParameterizedTest @ValueSource(strings = {
        "not-a-url", "/api/rerank", "https:/missing-host", "ftp://127.0.0.1/rerank",
        "http://example.com/rerank", "http://192.168.1.1/rerank", "http://127.0.0.1.evil.invalid/rerank",
        "http://127.0.0.256/rerank", "http://127.1/rerank", "http://[::2]/rerank",
        "https://user:secret@example.com/rerank", "https://example.com/rerank#secret",
        "https://example.com:70000/rerank", "https://example.com:0/rerank"
    })
    void unsafeOrIncompleteEndpointsRemainUnavailable(String endpoint) {
        properties.setEndpoint(endpoint);
        assertUnavailable();
        assertThat(hits).hasValue(0);
    }

    @Test void httpsConfigurationIsRecognizedWithoutContactingIt() {
        properties.setEndpoint("https://example.invalid/full/explicit/rerank");
        assertThat(reranker().configured()).isTrue();
        assertThat(hits).hasValue(0);
    }

    @Test void headerInjectionIsUnavailableAndRedacted() {
        properties.setApiKey(KEY + "\r\nInjected: secret");
        assertUnavailable();
        assertThat(properties.toString()).doesNotContain(KEY, "Injected");
        assertThat(hits).hasValue(0);
    }

    @ParameterizedTest @ValueSource(strings = {
        "", "not-json PRIVATE_UPSTREAM_DETAIL", "[]", "null", "{}", "{\"results\":[]}",
        "{\"output\":null}", "{\"output\":{\"results\":{}}}", "{\"output\":{\"results\":[]}}",
        "{\"output\":{\"results\":[{\"index\":0}]}}",
        "{\"output\":{\"results\":[{\"relevance_score\":0.5}]}}",
        "{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.5}, {\"index\":1,\"relevance_score\":0.4}]}}",
        "{\"output\":{\"results\":[null]}}"
    })
    void malformedShapesAndCoverageAreRejected(String body) {
        response = body;
        failure("RERANK_INVALID_RESPONSE", this::rankOne);
        assertThat(hits).hasValue(1);
    }

    @ParameterizedTest @ValueSource(strings = {"-1", "1", "2147483648", "999999999999999999999999999", "0.0", "0e0", "\"0\"", "true", "null", "{}", "[]"})
    void indicesMustBeInRangeJsonIntegers(String index) {
        response = "{\"output\":{\"results\":[{\"index\":" + index + ",\"relevance_score\":0.5}]}}";
        failure("RERANK_INVALID_RESPONSE", this::rankOne);
        assertThat(hits).hasValue(1);
    }

    @ParameterizedTest @ValueSource(strings = {
        "-0.1", "1.1", "1.000000000000000000001", "-0.000000000000000000001", "1e999", "NaN", "Infinity", "-Infinity",
        "\"0.5\"", "\"NaN\"", "true", "null", "{}", "[]"
    })
    void scoresMustBeFiniteJsonNumbersInUnitInterval(String score) {
        response = "{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":" + score + "}]}}";
        failure("RERANK_INVALID_RESPONSE", this::rankOne);
        assertThat(hits).hasValue(1);
    }

    @Test void duplicateIndicesRejectEntireRanking() {
        response = "{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.9},{\"index\":0,\"relevance_score\":0.4}]}}";
        failure("RERANK_INVALID_RESPONSE", () -> reranker().rank("query", List.of("one", "two")));
        assertThat(hits).hasValue(1);
    }

    @Test void partialRankingRejectsEntireRanking() {
        failure("RERANK_INVALID_RESPONSE", () -> reranker().rank("query", List.of("one", "two")));
        assertThat(hits).hasValue(1);
    }

    @ParameterizedTest @ValueSource(strings = {
        "{\"output\":{},\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.5}]}}",
        "{\"output\":{\"results\":[],\"results\":[{\"index\":0,\"relevance_score\":0.5}]}}",
        "{\"output\":{\"results\":[{\"index\":9,\"index\":0,\"relevance_score\":0.5}]}}",
        "{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":2,\"relevance_score\":0.5}]}}",
        "{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.5}]},\"usage\":{\"x\":1,\"x\":2}}"
    })
    void duplicateJsonFieldsAreRejectedAtEveryLevel(String body) {
        response = body;
        failure("RERANK_INVALID_RESPONSE", this::rankOne);
    }

    @ParameterizedTest @ValueSource(strings = {"{}", "null", "[]", "PRIVATE_UPSTREAM_DETAIL"})
    void trailingJsonOrGarbageIsRejected(String suffix) {
        response = VALID + " " + suffix;
        failure("RERANK_INVALID_RESPONSE", this::rankOne);
    }

    @Test void status200ErrorEnvelopeDoesNotAcceptResultsOrExposeUpstreamCode() {
        response = "{\"code\":\"PRIVATE_UPSTREAM_DETAIL\",\"message\":\"" + KEY
            + "\",\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.5}]}}";
        failure("RERANK_INVALID_RESPONSE", this::rankOne);
        assertThat(hits).hasValue(1);
    }

    @ParameterizedTest @ValueSource(ints = {201, 204, 400, 401, 403, 404, 408, 429, 500, 502, 503})
    void upstreamFailuresHaveSafeCodesAndNoRetries(int httpStatus) {
        status = httpStatus;
        response = PRIVATE + " " + KEY + " " + properties.getEndpoint();
        failure("RERANK_UPSTREAM_ERROR", this::rankOne);
        assertThat(hits).hasValue(1);
    }

    @ParameterizedTest @ValueSource(ints = {301, 302, 303, 307, 308})
    void redirectsAreNeverFollowedAndNeverForwardCredentials(int redirectStatus) {
        status = redirectStatus;
        failure("RERANK_UPSTREAM_ERROR", this::rankOne);
        assertThat(hits).hasValue(1);
        assertThat(requests).allSatisfy(request -> assertThat(request.path()).doesNotContain("redirected-private-target"));
    }

    @Test void abruptConnectionClosureIsNotRetried() {
        disconnect = true;
        failure("RERANK_UPSTREAM_ERROR", this::rankOne);
        assertThat(hits).hasValue(1);
    }

    @Test void connectionRefusalIsSanitized() throws IOException {
        // Reuse the just-closed fixture's port, without touching any external service.
        server.stop(0);
        failure("RERANK_UPSTREAM_ERROR", this::rankOne);
        assertThat(hits).hasValue(0);
    }

    @Test void independentDeadlineIncludesWaitingForHeaders() {
        properties.setTimeoutSeconds(1);
        headerDelayMillis = 3000;
        assertDeadlineFailure();
    }

    @Test void independentDeadlineIncludesStalledBodyAfterHeaders() {
        properties.setTimeoutSeconds(1);
        bodyDelayMillis = 3000;
        assertDeadlineFailure();
    }

    @Test void slowTricklingBodyCannotExtendTotalDeadline() {
        properties.setTimeoutSeconds(1);
        chunked = true;
        trickle = true;
        assertDeadlineFailure();
    }

    private void assertDeadlineFailure() {
        long start = System.nanoTime();
        failure("RERANK_TIMEOUT", this::rankOne);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(700), Duration.ofMillis(2500));
        assertThat(hits).hasValue(1);
    }

    @Test void interruptionCancelsRequestAndPreservesInterruptWithoutLeaking() throws Exception {
        properties.setTimeoutSeconds(10);
        bodyDelayMillis = 5000;
        DashScopeReranker client = reranker();
        AtomicReference<Reranker.Failure> failed = new AtomicReference<>();
        AtomicReference<Boolean> interrupted = new AtomicReference<>(false);
        Thread caller = new Thread(() -> {
            failed.set(catchThrowableOfType(Reranker.Failure.class, () -> client.rank("query", List.of("document"))));
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        caller.start();
        try {
            assertThat(arrived.await(2, TimeUnit.SECONDS)).isTrue();
            caller.interrupt();
            caller.join(2000);
            assertThat(caller.isAlive()).isFalse();
            assertThat(failed.get().code()).isEqualTo("RERANK_INTERRUPTED");
            assertThat(failed.get().getCause()).isNull();
            assertThat(interrupted).hasValue(true);
            assertThat(hits).hasValue(1);
        } finally {
            caller.interrupt();
            caller.join(2000);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void responseOverOneMiBIsRejectedForDeclaredAndChunkedBodies(boolean useChunked) {
        chunked = useChunked;
        response = VALID + " ".repeat(1024 * 1024);
        failure("RERANK_RESPONSE_TOO_LARGE", this::rankOne);
        assertThat(hits).hasValue(1);
    }

    @Test void exactlyOneMiBResponseIsAccepted() {
        response = VALID + " ".repeat(1024 * 1024 - VALID.length());
        assertThat(rankOne()).containsExactly(new Reranker.Ranked(0, .5));
        assertThat(hits).hasValue(1);
    }

    @Test void rejectsBadInputsBeforeHttp() {
        DashScopeReranker client = reranker();
        for (String query : Arrays.asList(null, "", " ", "\ud800", "\udc00", "bad\ud800x", "a".repeat(4001))) {
            failure("RERANK_INVALID_INPUT", () -> client.rank(query, List.of("document")));
        }
        for (List<String> documents : Arrays.asList(null, List.<String>of(), Arrays.asList("valid", null),
                List.of(""), List.of("\t"), List.of("\ud800"), Collections.nCopies(101, "document"))) {
            failure("RERANK_INVALID_INPUT", () -> client.rank("query", documents));
        }
        assertThat(hits).hasValue(0);
    }

    @Test void utf8PairBudgetIncludesQueryAndNeverTruncates() {
        String document = "中".repeat(1331) + "😀"; // 3997 UTF-8 bytes.
        assertThat(reranker().rank("问", List.of(document))).containsExactly(new Reranker.Ranked(0, .5));
        failure("RERANK_INVALID_INPUT", () -> reranker().rank("问题", List.of(document)));
        failure("RERANK_INVALID_INPUT", () -> reranker().rank("q", List.of("中".repeat(1334))));
        assertThat(hits).hasValue(1);
        assertThat(requests.peek().body().path("input").path("documents").get(0).asText()).isEqualTo(document);
    }

    @Test void aggregateBudgetChargesRepeatedQueryForEachDocument() {
        properties.setMaxInputBytes(24);
        // Each pair uses (3 query + 3 document) bytes, for exactly 24 bytes in total.
        response = results(4);
        assertThat(reranker().rank("问", Collections.nCopies(4, "文"))).hasSize(4);
        properties.setMaxInputBytes(23);
        failure("RERANK_INVALID_INPUT", () -> reranker().rank("问", Collections.nCopies(4, "文")));
        assertThat(hits).hasValue(1);
    }

    @Test void defaultAggregateBudgetAccepts120000ButRejectsMore() {
        response = results(40);
        String query = "q".repeat(1000);
        List<String> documents = new ArrayList<>(Collections.nCopies(40, "d".repeat(2000)));
        assertThat(reranker().rank(query, documents)).hasSize(40);
        documents.set(39, documents.get(39) + "x");
        failure("RERANK_INVALID_INPUT", () -> reranker().rank(query, documents));
        assertThat(hits).hasValue(1);
    }

    @Test void candidateLimitAccepts100AndRejects101() {
        response = results(100);
        assertThat(reranker().rank("q", Collections.nCopies(100, "d"))).hasSize(100);
        failure("RERANK_INVALID_INPUT", () -> reranker().rank("q", Collections.nCopies(101, "d")));
        assertThat(hits).hasValue(1);
    }

    private static String results(int count) {
        return "{\"output\":{\"results\":[" + String.join(",", IntStream.range(0, count)
            .mapToObj(i -> "{\"index\":" + i + ",\"relevance_score\":0.5}").toList()) + "]}}";
    }

    @Test void ipv6LoopbackWorksWhenAvailable() throws Exception {
        HttpServer ipv6;
        try { ipv6 = HttpServer.create(new InetSocketAddress(InetAddress.getByName("::1"), 0), 0); }
        catch (IOException unavailable) {
            assumeTrue(false, "IPv6 loopback unavailable on this host");
            return;
        }
        ipv6.setExecutor(executor);
        ipv6.createContext("/", this::respond);
        ipv6.start();
        try {
            properties.setEndpoint("http://[::1]:" + ipv6.getAddress().getPort() + "/explicit-native-rerank");
            assertThat(reranker().configured()).isTrue();
            assertThat(rankOne()).containsExactly(new Reranker.Ranked(0, .5));
            assertThat(hits).hasValue(1);
        } finally { ipv6.stop(0); }
    }
}
