package local.rag;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;

/** Native DashScope protocol, with an independent key, endpoint and request budget. */
@Component
public class DashScopeReranker implements Reranker {
    private static final int MAX_PAIR_BYTES = 4000;
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final int MAX_CANDIDATES = 100;
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private final RerankProperties properties;
    private final HttpClient http;

    public DashScopeReranker(RerankProperties properties) {
        this.properties = properties;
        http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(properties.getTimeoutSeconds())).build();
    }

    @Override public boolean configured() {
        return properties.isEnabled() && present(properties.getApiKey()) && present(properties.getModel())
            && properties.getApiKey().strip().chars().allMatch(c -> c >= 33 && c <= 126)
            && endpoint() != null;
    }

    @Override public List<Ranked> rank(String query, List<String> documents) {
        if (!configured()) throw new Failure("RERANK_NOT_CONFIGURED");
        // Snapshot caller-owned input before validating or starting a paid request.
        if (documents == null || documents.isEmpty() || documents.size() > MAX_CANDIDATES) {
            throw new Failure("RERANK_INVALID_INPUT");
        }
        List<String> input = new ArrayList<>(documents);
        int queryBytes = utf8Bytes(query);
        long total = 0;
        for (String document : input) {
            int pairBytes = queryBytes + utf8Bytes(document);
            total += pairBytes;
            // UTF-8 bytes conservatively bound token input; query is charged for every pair.
            if (pairBytes > MAX_PAIR_BYTES || total > properties.getMaxInputBytes()) {
                throw new Failure("RERANK_INVALID_INPUT");
            }
        }

        CompletableFuture<HttpResponse<byte[]>> pending = null;
        try {
            byte[] body = JSON.writeValueAsBytes(Map.of("model", properties.getModel().strip(),
                "input", Map.of("query", query, "documents", input),
                "parameters", Map.of("top_n", input.size(), "return_documents", false)));
            Duration timeout = Duration.ofSeconds(properties.getTimeoutSeconds());
            HttpRequest request = HttpRequest.newBuilder(endpoint()).timeout(timeout)
                .header("Authorization", "Bearer " + properties.getApiKey().strip())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            long deadline = System.nanoTime() + timeout.toNanos();
            // Exactly one application attempt. POST is not retried; redirects never forward the key.
            pending = http.sendAsync(request, info -> {
                if (info.statusCode() != 200) return rejectedBody("RERANK_UPSTREAM_ERROR");
                if (info.headers().firstValueAsLong("Content-Length").orElse(0) > MAX_RESPONSE_BYTES) {
                    return rejectedBody("RERANK_RESPONSE_TOO_LARGE");
                }
                return new BoundedBody();
            });
            // Unlike ofInputStream(), this future only completes after the entire bounded body arrives.
            HttpResponse<byte[]> response = pending.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            return parse(response.body(), input.size());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Failure("RERANK_INTERRUPTED");
        } catch (TimeoutException timeout) {
            throw new Failure("RERANK_TIMEOUT");
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            while (cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null) {
                cause = cause.getCause();
            }
            if (cause instanceof Failure safe) throw safe;
            if (cause instanceof java.net.http.HttpTimeoutException) throw new Failure("RERANK_TIMEOUT");
            throw new Failure("RERANK_UPSTREAM_ERROR");
        } catch (Failure safe) {
            throw safe;
        } catch (Exception failure) {
            // Never attach the HTTP/JSON exception: it can contain a URL, key or upstream body.
            throw new Failure("RERANK_UPSTREAM_ERROR");
        } finally {
            if (pending != null && !pending.isDone()) pending.cancel(true);
        }
    }

    private static List<Ranked> parse(byte[] body, int count) {
        try {
            JsonNode root = JSON.readTree(body);
            if (root == null || !root.isObject() || root.has("code")) throw new Failure("RERANK_INVALID_RESPONSE");
            JsonNode results = root.path("output").path("results");
            if (!results.isArray() || results.size() != count) throw new Failure("RERANK_INVALID_RESPONSE");
            boolean[] seen = new boolean[count];
            List<Ranked> ranked = new ArrayList<>(count);
            for (JsonNode result : results) {
                JsonNode index = result.path("index"), score = result.path("relevance_score");
                if (!index.isIntegralNumber() || !index.canConvertToInt() || !score.isNumber()) {
                    throw new Failure("RERANK_INVALID_RESPONSE");
                }
                int i = index.intValue();
                BigDecimal value = score.decimalValue();
                double numeric = value.doubleValue();
                if (i < 0 || i >= count || seen[i] || !Double.isFinite(numeric)
                        || value.compareTo(BigDecimal.ZERO) < 0 || value.compareTo(BigDecimal.ONE) > 0) {
                    throw new Failure("RERANK_INVALID_RESPONSE");
                }
                seen[i] = true;
                ranked.add(new Ranked(i, numeric == 0 ? 0 : numeric));
            }
            ranked.sort(Comparator.comparingDouble(Ranked::score).reversed().thenComparingInt(Ranked::index));
            return List.copyOf(ranked);
        } catch (Exception malformed) {
            throw new Failure("RERANK_INVALID_RESPONSE");
        }
    }

    private static int utf8Bytes(String value) {
        if (value == null || value.length() > MAX_PAIR_BYTES || value.isBlank()) {
            throw new Failure("RERANK_INVALID_INPUT");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) {
                    throw new Failure("RERANK_INVALID_INPUT");
                }
            } else if (Character.isLowSurrogate(c)) throw new Failure("RERANK_INVALID_INPUT");
        }
        int bytes = value.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_PAIR_BYTES) throw new Failure("RERANK_INVALID_INPUT");
        return bytes;
    }

    private URI endpoint() {
        if (!present(properties.getEndpoint())) return null;
        try {
            URI uri = URI.create(properties.getEndpoint().strip());
            String host = uri.getHost();
            if (host == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || uri.getPort() == 0 || uri.getPort() > 65535) return null;
            if ("https".equalsIgnoreCase(uri.getScheme())) return uri;
            if ("http".equalsIgnoreCase(uri.getScheme()) && loopback(host)) return uri;
        } catch (Exception invalid) {
            // Invalid configuration remains unavailable; it must not prevent application startup.
        }
        return null;
    }

    private static boolean loopback(String host) throws Exception {
        if ("localhost".equalsIgnoreCase(host)) return true;
        if (host.matches("127(?:\\.(?:0|[1-9][0-9]{0,2})){3}")) {
            for (String part : host.split("\\.")) if (Integer.parseInt(part) > 255) return false;
            return true;
        }
        // Only parse IPv6 literals, never DNS names (which could resolve outside loopback).
        return host.contains(":") && !host.contains("%") && InetAddress.getByName(host).isLoopbackAddress();
    }

    private static boolean present(String value) { return value != null && !value.isBlank(); }

    private static HttpResponse.BodySubscriber<byte[]> rejectedBody(String code) {
        return new BoundedBody(new Failure(code));
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        BoundedBody() {}
        BoundedBody(Failure failure) { result.completeExceptionally(failure); }
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (result.isDone()) subscription.cancel();
            else subscription.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - bytes.size()) {
                    result.completeExceptionally(new Failure("RERANK_RESPONSE_TOO_LARGE"));
                    subscription.cancel();
                    return;
                }
                byte[] part = new byte[buffer.remaining()];
                buffer.get(part);
                bytes.writeBytes(part);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable failure) { result.completeExceptionally(failure); }
        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
