package local.rag;

import static local.rag.ApiTypes.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.embedding.Embedding;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

/** Spring constructor selection + H2/Flyway + real Lucene; no application.yml or vendor connections. */
class HybridRetrievalIntegrationTest {
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    AnnotationConfigApplicationContext spring;
    JdbcTemplate db;
    TransactionTemplate tx;
    RagRepository repo;
    RagService rag;
    RetrievalService retrieval;
    KeywordIndex keyword;
    FakeGateway gateway;
    FakeReranker reranker;
    RagProperties properties;
    DocumentParser parser;
    ChunkingService chunking;

    @BeforeEach void start() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:hybrid_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        db = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        repo = new RagRepository(db, tx);
        gateway = new FakeGateway();
        reranker = new FakeReranker();
        keyword = new KeywordIndex();
        properties = new RagProperties("http://127.0.0.1:1", "isolated-hybrid", "http://127.0.0.1:1", "fake", "fake",
            "http://127.0.0.1:1", "fake", "fake", 2, 3, 3, 700, 4000, 800, 100, .6);
        parser = new DocumentParser();
        chunking = new ChunkingService(parser, gateway, new ChunkingProperties(), json);
        spring = new AnnotationConfigApplicationContext();
        spring.registerBean(RagRepository.class, () -> repo);
        spring.registerBean(RagProperties.class, () -> properties);
        spring.registerBean(ModelGateway.class, () -> gateway);
        spring.registerBean(ObjectMapper.class, () -> json);
        spring.registerBean(DocumentParser.class, () -> parser);
        spring.registerBean(ChunkingService.class, () -> chunking);
        spring.registerBean(KeywordIndex.class, () -> keyword);
        spring.registerBean(Reranker.class, () -> reranker);
        spring.register(RetrievalProperties.class, RetrievalService.class, RagService.class);
        spring.refresh();
        rag = spring.getBean(RagService.class);
        retrieval = spring.getBean(RetrievalService.class);
    }

    @AfterEach void stop() {
        if (spring != null) spring.close();
        if (db != null) db.execute("SHUTDOWN");
    }

    void ready(String doc, List<String> texts) {
        repo.insertDocument(doc, doc + ".txt", "txt", 100);
        repo.insertChunks(IntStream.range(0, texts.size())
            .mapToObj(i -> new Chunk(doc + "-" + i, doc, i + 1, texts.get(i), null, null)).toList());
        repo.markReady(doc, texts.size());
    }

    List<String> keywordIds(String query) { return keyword.search(query, 20, repo::readySources); }

    @Test void springSelectsSevenArgumentProductionConstructorAndBothLegacyConstructorsStayVector() throws Exception {
        ready("chinese", List.of("青禾项目编号 ZX-2048，收益率 0.35%。"));
        gateway.vectorIds = List.of();
        var observed = new AtomicReference<RagService.RetrievalTrace>();
        Answer answer = rag.chat("ZX-2048", List.of(), observed::set);
        assertThat(answer.grounded()).isTrue();
        assertThat(answer.sources()).extracting(Source::chunkId).containsExactly("chinese-0");
        assertThat(gateway.lastLimit).isEqualTo(20);
        assertThat(gateway.legacyCalls.get()).isZero();
        assertThat(reranker.calls.get()).isEqualTo(1);
        assertThat(observed.get().diagnostics().keywordIds()).containsExactly("chinese-0");
        assertThat(observed.get().diagnostics().rerankStatus()).isEqualTo(RetrievalService.RerankStatus.APPLIED);
        assertThat(json.readTree(json.writeValueAsString(answer)).size()).isEqualTo(3);
        assertThat(json.writeValueAsString(answer)).doesNotContain("diagnostics", "rrf", "rerankStatus");

        int rankingCalls = reranker.calls.get();
        var five = new RagService(repo, properties, parser, gateway, json);
        var six = new RagService(repo, properties, parser, gateway, json, chunking);
        try {
            assertThat(five.chat("ZX-2048").grounded()).isFalse();
            assertThat(six.chat("ZX-2048").grounded()).isFalse();
            assertThat(gateway.legacyCalls.get()).isEqualTo(2);
            assertThat(reranker.calls.get()).isEqualTo(rankingCalls);
        } finally { five.shutdown(); six.shutdown(); }
    }

    @Test void historyRewriteFeedsBothRoutesAndRerankerBeforeGeneration() {
        ready("finance", List.of("青禾项目 ZX-2048 的收益率为 0.35%。"));
        gateway.rewrite = "ZX-2048 0.35%";
        var trace = new AtomicReference<RagService.RetrievalTrace>();
        var answer = rag.chat("它的收益率呢？", List.of(new HistoryTurn("青禾项目编号？", "ZX-2048")), trace::set);
        assertThat(gateway.embedded).containsExactly("ZX-2048 0.35%");
        assertThat(trace.get().diagnostics().keywordIds()).contains("finance-0");
        assertThat(reranker.query).isEqualTo("ZX-2048 0.35%");
        assertThat(answer.sources()).hasSize(1);
        assertThat(gateway.systems).containsExactly(RagService.REWRITE_SYSTEM, RagService.SYSTEM);
        assertThat(gateway.lastPrompt.path("question").asText()).isEqualTo("它的收益率呢？");
    }

    @Test void repositorySnapshotIsReadyOnlyDeletionAwareStableAndReadOnly() {
        ready("z", List.of("相同原文", "相同原文"));
        ready("a", List.of("第一段", "第二段"));
        ready("deleted", List.of("不能检索"));
        db.update("UPDATE rag_documents SET deletion_requested=TRUE WHERE id='deleted'");
        ready("failed", List.of("失败正文")); repo.markFailed("failed", "safe");
        repo.insertDocument("processing", "p.txt", "txt", 20);
        repo.insertChunks(List.of(new Chunk("processing-0", "processing", 1, "处理中", null, null)));
        var before = db.queryForList("SELECT * FROM rag_documents ORDER BY id");
        assertThat(repo.readySources()).extracting(Source::chunkId).containsExactly("a-0", "a-1", "z-0", "z-1");
        assertThat(repo.readySources()).extracting(Source::chunkId).containsExactly("a-0", "a-1", "z-0", "z-1");
        assertThat(db.queryForList("SELECT * FROM rag_documents ORDER BY id")).isEqualTo(before);
        assertThat(keywordIds("相同原文")).containsExactlyInAnyOrder("z-0", "z-1");
    }

    @Test void successfulImportInvalidatesPreviouslyEmptyKeywordSnapshot() {
        assertThat(keywordIds("ZX-2048")).isEmpty();
        Document uploaded = rag.upload(new MockMultipartFile("file", "new.txt", "text/plain",
            "青禾项目 ZX-2048 的收益率是 0.35%。".getBytes(StandardCharsets.UTF_8)));
        await().atMost(Duration.ofSeconds(5)).until(() -> "READY".equals(repo.getDocument(uploaded.id()).status()));
        assertThat(rag.chat("ZX-2048").sources()).extracting(Source::documentId).containsExactly(uploaded.id());
    }

    @Test void deletionInvalidatesImmediatelyEvenIfVectorCleanupFails() {
        ready("old", List.of("ZX-2048 旧资料"));
        assertThat(keywordIds("ZX-2048")).containsExactly("old-0");
        ready("new", List.of("ZX-2048 新资料"));
        gateway.failRemove = true;
        assertThatThrownBy(() -> rag.delete("old")).isInstanceOf(ApiException.class);
        assertThat(repo.deletionRequested("old")).isTrue();
        assertThat(repo.chunkCount("old")).isEqualTo(1);
        assertThat(keywordIds("ZX-2048")).containsExactly("new-0");
        gateway.vectorIds = List.of("old-0", "new-0");
        assertThat(rag.chat("ZX-2048").sources()).extracting(Source::chunkId).containsExactly("new-0");
        gateway.failRemove = false;
        rag.retryCleanup();
        assertThat(repo.chunkCount("old")).isZero();
        assertThat(keywordIds("ZX-2048")).containsExactly("new-0");
    }

    @Test void recoveryInvalidatesCacheAndDoesNotReturnInterruptedOrDeletionRequestedDocuments() {
        ready("interrupted", List.of("ZX-2048 中断资料"));
        assertThat(keywordIds("ZX-2048")).containsExactly("interrupted-0");
        db.update("UPDATE rag_documents SET status='PROCESSING' WHERE id='interrupted'");
        ready("survivor", List.of("ZX-2048 有效资料"));
        ready("deleting", List.of("ZX-2048 删除资料"));
        repo.requestDeletion("deleting");
        rag.recover();
        assertThat(repo.getDocument("interrupted").status()).isEqualTo("FAILED");
        assertThat(keywordIds("ZX-2048")).containsExactly("survivor-0");
        gateway.vectorIds = List.of("interrupted-0", "deleting-0", "survivor-0");
        assertThat(rag.chat("ZX-2048").sources()).extracting(Source::chunkId).containsExactly("survivor-0");
    }

    @Test void failedRecoveryStillInvalidatesDerivedSnapshot() {
        var failingRepo = mock(RagRepository.class);
        var index = mock(KeywordIndex.class);
        var retriever = new RetrievalService(failingRepo, gateway, index, reranker, new RetrievalProperties());
        var service = new RagService(failingRepo, properties, parser, gateway, json, chunking, retriever);
        doThrow(new IllegalStateException("synthetic failure")).when(failingRepo).recoverInterrupted();
        try {
            assertThatThrownBy(service::recover).isInstanceOf(IllegalStateException.class);
            verify(index).invalidate();
        } finally { service.shutdown(); }
    }

    @Test void contextBudgetKeepsWholeEvidenceAndTraceSeparatesStagesFromActualContext() {
        ready("budget", java.util.Collections.nCopies(5, "ZX-2048 完整原文。".repeat(50)));
        gateway.vectorIds = IntStream.range(0, 5).mapToObj(i -> "budget-" + i).toList();
        var observed = new AtomicReference<RagService.RetrievalTrace>();
        var answer = rag.chat("ZX-2048", List.of(), observed::set);
        var trace = observed.get();
        assertThat(trace.retrieved()).hasSize(5);
        assertThat(trace.context()).isNotEmpty().hasSizeLessThan(5);
        assertThat(trace.context()).containsAll(answer.sources());
        assertThat(trace.context()).allSatisfy(s -> assertThat(s.text()).isEqualTo("ZX-2048 完整原文。".repeat(50)));
        assertThat(trace.diagnostics().fused()).hasSize(5);
        assertThat(new RagService.RetrievalTrace(trace.retrieved(), trace.context()).diagnostics()).isNull();
        assertThatThrownBy(() -> trace.context().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void sourceSnapshotIsStillRecheckedAfterGeneration() {
        ready("authority", List.of("ZX-2048 原文"));
        gateway.onGenerate = () -> db.update("UPDATE rag_chunks SET text='changed' WHERE id='authority-0'");
        assertThatThrownBy(() -> rag.chat("ZX-2048")).isInstanceOfSatisfying(ApiException.class,
            e -> assertThat(e.code).isEqualTo("INVALID_MODEL_RESPONSE"));
    }

    @Test void chatReadLockIsHeldThroughGenerationAndFinalValidation() throws Exception {
        ready("lock", List.of("ZX-2048 有效依据"));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        gateway.onGenerate = () -> {
            entered.countDown();
            try { if (!release.await(3, TimeUnit.SECONDS)) throw new AssertionError("test timeout"); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
        };
        var answer = CompletableFuture.supplyAsync(() -> rag.chat("ZX-2048"));
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        var deleting = new CountDownLatch(1);
        var deleted = CompletableFuture.runAsync(() -> { deleting.countDown(); rag.delete("lock"); });
        try {
            assertThat(deleting.await(1, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> deleted.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            assertThat(repo.getDocument("lock").status()).isEqualTo("READY");
        } finally { release.countDown(); }
        assertThat(answer.get(3, TimeUnit.SECONDS).grounded()).isTrue();
        deleted.get(3, TimeUnit.SECONDS);
        assertThat(repo.readySource("lock-0")).isNull();
    }

    @Test void conversationReplayDoesNotRunHybridRetrievalOrRankingAgain() {
        ready("replay", List.of("ZX-2048 的收益率为 0.35%。"));
        var conversationRepo = new ConversationRepository(db, tx, json);
        var conversations = new ConversationService(conversationRepo, rag);
        String id = conversations.create().id();
        var message = new Message("ZX-2048", UUID.randomUUID().toString());
        Answer answer = conversations.send(id, message);
        int embeddings = gateway.embedded.size(), rankings = reranker.calls.get(), generations = gateway.systems.size();
        assertThat(conversations.send(id, message)).isEqualTo(answer);
        assertThat(gateway.embedded).hasSize(embeddings);
        assertThat(reranker.calls.get()).isEqualTo(rankings);
        assertThat(gateway.systems).hasSize(generations);
    }

    @Test void realLangChainChromaProtocolRequestsTwentyOrLegacyFiveAndPreservesThreshold() throws Exception {
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        List<String> paths = new CopyOnWriteArrayList<>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                paths.add(path);
                Object response;
                if (path.endsWith("/query")) {
                    requests.add(json.readTree(exchange.getRequestBody()));
                    response = Map.of("ids", List.of(List.of("strong", "weak")),
                        "embeddings", List.of(List.of(List.of(1.0, 0.0), List.of(0.0, 1.0))),
                        "documents", List.of(List.of("strong body", "weak body")),
                        "metadatas", List.of(List.of(Map.of(), Map.of())),
                        "distances", List.of(List.of(.1, 1.5)));
                } else if (path.endsWith("/collections/isolated-hybrid")) {
                    response = Map.of("id", "loopback-collection", "name", "isolated-hybrid", "metadata", Map.of("hnsw:space", "cosine"));
                } else if (path.endsWith("/databases/default_database")) {
                    response = Map.of("id", "loopback-db", "name", "default_database");
                } else response = Map.of("name", "default_tenant");
                byte[] body = json.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var p = new RagProperties(base, "isolated-hybrid", "", "", "", "", "", "", 0, 3, 3, 700, 4000, 800, 100, .6);
            var realGateway = new LangChainGateway(p);
            var embedding = Embedding.from(new float[]{1, 0});
            assertThat(realGateway.retrieve(embedding, 20)).containsExactly("strong");
            assertThat(realGateway.retrieve(embedding)).containsExactly("strong");
            assertThat(requests).hasSize(2);
            // Chroma calls the SDK maxResults field n_results on the wire.
            assertThat(requests.get(0).path("n_results").asInt()).isEqualTo(20);
            assertThat(requests.get(1).path("n_results").asInt()).isEqualTo(5);
            assertThat(requests.get(0).path("query_embeddings").get(0).get(0).asDouble()).isEqualTo(1);
            assertThat(paths).allMatch(path -> path.startsWith("/api/v2/tenants/default_tenant"));
            assertThat(paths).contains("/api/v2/tenants/default_tenant/databases/default_database/collections/loopback-collection/query");
        } finally { server.stop(0); }
    }

    class FakeGateway implements ModelGateway {
        volatile List<String> vectorIds = List.of();
        final List<String> embedded = new CopyOnWriteArrayList<>();
        final List<String> systems = new CopyOnWriteArrayList<>();
        final AtomicInteger legacyCalls = new AtomicInteger();
        volatile int lastLimit;
        volatile boolean failRemove;
        volatile String rewrite;
        volatile JsonNode lastPrompt;
        volatile Runnable onGenerate;
        public List<Embedding> embed(List<String> texts) {
            embedded.addAll(texts);
            return texts.stream().map(t -> Embedding.from(new float[]{1, 0})).toList();
        }
        public void index(List<Chunk> chunks, List<Embedding> embeddings) {}
        public List<String> retrieve(Embedding embedding) { legacyCalls.incrementAndGet(); return vectorIds; }
        public List<String> retrieve(Embedding embedding, int maxResults) { lastLimit = maxResults; return vectorIds; }
        public void remove(List<String> ids) {
            if (failRemove) throw new ApiException(502, "UPSTREAM_FAILURE", "safe failure");
        }
        public String generate(String system, String user) {
            systems.add(system);
            try {
                if (system.equals(RagService.REWRITE_SYSTEM)) return json.writeValueAsString(Map.of("question", rewrite));
                lastPrompt = json.readTree(user);
                if (onGenerate != null) onGenerate.run();
                return json.writeValueAsString(Map.of("answer", "依据当前原文回答", "grounded", true,
                    "citationIds", List.of(lastPrompt.path("context").get(0).path("id").asText())));
            } catch (Exception e) { throw new AssertionError(e); }
        }
    }

    static class FakeReranker implements Reranker {
        final AtomicInteger calls = new AtomicInteger();
        volatile String query;
        public boolean configured() { return true; }
        public List<Ranked> rank(String query, List<String> documents) {
            this.query = query; calls.incrementAndGet();
            return IntStream.range(0, documents.size()).mapToObj(i -> new Ranked(i, 1.0 / (i + 1))).toList();
        }
    }
}
