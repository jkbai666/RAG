package local.rag;

import static local.rag.ApiTypes.Source;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Derived indexes provide IDs; the repository alone supplies evidence and READY authority. */
@Component
public class RetrievalService {
    private static final Logger LOG = LoggerFactory.getLogger(RetrievalService.class);
    public enum RerankStatus { VECTOR, EMPTY, NOT_CONFIGURED, APPLIED, FAILED, INVALID_RESPONSE }
    public record Fused(String chunkId, double score) {}
    public record Diagnostics(List<String> vectorIds, List<String> keywordIds, List<Fused> fused,
                              List<String> rerankedIds, RerankStatus rerankStatus, List<String> warnings) {
        public Diagnostics {
            vectorIds = List.copyOf(vectorIds);
            keywordIds = List.copyOf(keywordIds);
            fused = List.copyOf(fused);
            rerankedIds = List.copyOf(rerankedIds);
            Objects.requireNonNull(rerankStatus);
            warnings = List.copyOf(warnings);
        }
    }
    public record Result(List<Source> finalSources, Diagnostics diagnostics) {
        public Result {
            finalSources = List.copyOf(finalSources);
            Objects.requireNonNull(diagnostics);
        }
    }

    private final RagRepository repo;
    private final ModelGateway gateway;
    private final KeywordIndex keyword;
    private final Reranker reranker;
    private final RetrievalProperties properties;

    public RetrievalService(RagRepository repo, ModelGateway gateway, KeywordIndex keyword,
                            Reranker reranker, RetrievalProperties properties) {
        this.repo = Objects.requireNonNull(repo);
        this.gateway = Objects.requireNonNull(gateway);
        this.properties = Objects.requireNonNull(properties);
        properties.validate();
        this.keyword = keyword;
        this.reranker = reranker;
        if (properties.getMode() == RetrievalProperties.Mode.HYBRID) Objects.requireNonNull(keyword);
    }

    /** Frozen UC-004 callers must use the old gateway method and never create a keyword index. */
    static RetrievalService legacyVector(RagRepository repo, ModelGateway gateway) {
        var properties = new RetrievalProperties();
        properties.setMode(RetrievalProperties.Mode.VECTOR);
        return new RetrievalService(repo, gateway, null, null, properties);
    }

    public void invalidate() { if (keyword != null) keyword.invalidate(); }

    public Result retrieve(String query) {
        properties.validate();
        if (properties.getMode() == RetrievalProperties.Mode.VECTOR) return vector(query);

        List<String> warnings = new ArrayList<>();
        List<String> vectorIds = List.of(), keywordIds = List.of();
        List<Source> vectors = List.of(), keywords = List.of();
        boolean vectorFailed = false, keywordFailed = false;
        try {
            var embedding = gateway.embed(List.of(query)).get(0);
            vectorIds = boundedIds(gateway.retrieve(embedding, properties.getVectorCandidates()), properties.getVectorCandidates());
            vectors = ready(vectorIds);
        } catch (RuntimeException ignored) {
            vectorFailed = true;
            warn(warnings, "VECTOR_RETRIEVAL_FAILED");
        }
        try {
            keywordIds = boundedIds(keyword.search(query, properties.getKeywordCandidates(), repo::readySources), properties.getKeywordCandidates());
            keywords = ready(keywordIds);
        } catch (RuntimeException ignored) {
            keywordFailed = true;
            warn(warnings, "KEYWORD_RETRIEVAL_FAILED");
        }

        // Deduplicate within each valid route before assigning ranks. First occurrence breaks ties.
        Map<String, Source> sources = new LinkedHashMap<>();
        Map<String, Double> scores = new LinkedHashMap<>();
        contribute(vectors, sources, scores);
        contribute(keywords, sources, scores);
        if (sources.isEmpty() && (vectorFailed || keywordFailed))
            throw new ApiException(502, "RETRIEVAL_FAILED", "检索服务暂不可用，请稍后重试");

        List<Fused> fused = scores.entrySet().stream()
            .sorted(Map.Entry.<String, Double>comparingByValue().reversed()) // Stable for equal scores.
            .limit(properties.getFusedCandidates()).map(e -> new Fused(e.getKey(), e.getValue())).toList();
        List<String> ordered = fused.stream().map(Fused::chunkId).toList();
        RerankStatus status = RerankStatus.EMPTY;
        if (!fused.isEmpty()) {
            status = RerankStatus.NOT_CONFIGURED;
            try {
                if (reranker != null && reranker.configured()) {
                    List<Reranker.Ranked> ranking = reranker.rank(query, ordered.stream().map(id -> sources.get(id).text()).toList());
                    if (validRanking(ranking, fused.size())) {
                        ordered = ranking.stream().sorted(Comparator.comparingDouble(Reranker.Ranked::score).reversed()
                            .thenComparingInt(Reranker.Ranked::index)).map(r -> fused.get(r.index()).chunkId()).toList();
                        status = RerankStatus.APPLIED;
                    } else {
                        status = RerankStatus.INVALID_RESPONSE;
                        warn(warnings, "RERANK_INVALID_RESPONSE");
                    }
                } else warn(warnings, "RERANK_NOT_CONFIGURED");
            } catch (RuntimeException error) {
                status = RerankStatus.FAILED;
                warn(warnings, error instanceof Reranker.Failure failure ? failure.code() : "RERANK_FAILED");
            }
        }
        List<Source> selected = ordered.stream().limit(properties.getTopK()).map(sources::get).toList();
        return new Result(selected, new Diagnostics(vectorIds, keywordIds, fused, ordered, status, warnings));
    }

    private Result vector(String query) {
        var embedding = gateway.embed(List.of(query)).get(0);
        List<String> ids = gateway.retrieve(embedding);
        Map<String, Source> valid = new LinkedHashMap<>();
        for (String id : ids) {
            Source source = repo.readySource(id);
            if (source != null && valid.size() < 5) valid.putIfAbsent(id, source);
        }
        return new Result(new ArrayList<>(valid.values()), new Diagnostics(ids, List.of(), List.of(),
            new ArrayList<>(valid.keySet()), RerankStatus.VECTOR, List.of()));
    }

    private static List<String> boundedIds(List<String> ids, int limit) {
        Objects.requireNonNull(ids);
        return List.copyOf(ids.subList(0, Math.min(limit, ids.size())));
    }

    private List<Source> ready(List<String> ids) {
        List<Source> result = new ArrayList<>();
        for (String id : new LinkedHashSet<>(ids)) {
            Source source = repo.readySource(id);
            if (source != null) result.add(source);
        }
        return result;
    }

    private void contribute(List<Source> route, Map<String, Source> sources, Map<String, Double> scores) {
        int rank = 0;
        for (Source source : route) {
            sources.putIfAbsent(source.chunkId(), source);
            scores.merge(source.chunkId(), 1.0 / (properties.getRrfK() + ++rank), Double::sum);
        }
    }

    private static boolean validRanking(List<Reranker.Ranked> ranking, int size) {
        if (ranking == null || ranking.size() != size) return false;
        boolean[] seen = new boolean[size];
        for (Reranker.Ranked item : ranking) {
            if (item == null || item.index() < 0 || item.index() >= size || seen[item.index()]
                || !Double.isFinite(item.score()) || item.score() < 0 || item.score() > 1) return false;
            seen[item.index()] = true;
        }
        return true;
    }

    private static void warn(List<String> warnings, String code) {
        warnings.add(code);
        LOG.warn("Retrieval warning: {}", code);
    }
}
