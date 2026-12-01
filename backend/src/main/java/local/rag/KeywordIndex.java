package local.rag;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.cn.smart.SmartChineseAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.similarities.BM25Similarity;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.springframework.stereotype.Component;

/** Rebuildable, process-local index. The caller supplies only retrievable sources. */
@Component
public class KeywordIndex implements AutoCloseable {
    private static final String ID = "id";
    private static final String TEXT = "text";
    private static final String EXACT = "exact";
    private static final int MAX_QUERY_CHARS = 8192;
    private static final int MAX_QUERY_TERMS = 128;
    private static final int MAX_EXACT_TOKEN_CHARS = 256;
    private static final Pattern ASCII_TOKEN =
            Pattern.compile("[A-Za-z0-9]+(?:[-_./,:][A-Za-z0-9]+)*(?:%)?");

    private final Analyzer analyzer = new SmartChineseAnalyzer();
    // All lifecycle and query operations share this monitor, including the loader.
    private Snapshot snapshot;
    private boolean closed;

    public synchronized List<String> search(String query, int limit,
                                             Supplier<List<ApiTypes.Source>> loader) {
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("Keyword candidate limit must be between 1 and 100");
        }
        if (closed) throw new IllegalStateException("Keyword index is closed");
        if (query == null || query.isBlank()) return List.of();

        try {
            Query terms = query(query.substring(0, Math.min(query.length(), MAX_QUERY_CHARS)));
            if (terms == null) return List.of();
            if (snapshot == null) {
                // Publish only a completely built reader. Failures leave the cache absent.
                snapshot = build(Objects.requireNonNull(
                        Objects.requireNonNull(loader, "loader").get(), "sources"));
            }
            var hits = snapshot.searcher.search(terms, limit).scoreDocs;
            var stored = snapshot.reader.storedFields();
            var ids = new ArrayList<String>(hits.length);
            for (var hit : hits) ids.add(stored.document(hit.doc).get(ID));
            return List.copyOf(ids);
        } catch (IOException exception) {
            throw new UncheckedIOException("Keyword index operation failed", exception);
        }
    }

    public synchronized void invalidate() {
        discardSnapshot();
    }

    @Override
    @PreDestroy
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            discardSnapshot();
        } finally {
            analyzer.close();
        }
    }

    private void discardSnapshot() {
        Snapshot previous = snapshot;
        // Clear first so a failed close can never make an invalid snapshot searchable.
        snapshot = null;
        if (previous != null) {
            try {
                previous.close();
            } catch (IOException exception) {
                throw new UncheckedIOException("Keyword index close failed", exception);
            }
        }
    }

    private Snapshot build(List<ApiTypes.Source> sources) throws IOException {
        var directory = new ByteBuffersDirectory();
        boolean built = false;
        try {
            var config = new IndexWriterConfig(analyzer).setSimilarity(new BM25Similarity());
            try (var writer = new IndexWriter(directory, config)) {
                Set<String> seenIds = new LinkedHashSet<>();
                for (var source : sources) {
                    Objects.requireNonNull(source, "source");
                    String id = Objects.requireNonNull(source.chunkId(), "chunkId");
                    if (id.isBlank()) throw new IllegalArgumentException("Source chunk ID is empty");
                    // Keep separate chunks of the same document, first occurrence of each ID.
                    if (!seenIds.add(id)) continue;
                    String text = Objects.requireNonNull(source.text(), "source text");
                    String fileName = source.fileName() == null ? "" : source.fileName();
                    var document = new Document();
                    document.add(new StringField(ID, id, Field.Store.YES));
                    document.add(new TextField(TEXT, text, Field.Store.NO));
                    document.add(new TextField(TEXT, fileName, Field.Store.NO));
                    addExactTokens(document, text);
                    addExactTokens(document, fileName);
                    writer.addDocument(document);
                }
            }
            var reader = DirectoryReader.open(directory);
            var searcher = new IndexSearcher(reader);
            searcher.setSimilarity(new BM25Similarity());
            var result = new Snapshot(directory, reader, searcher);
            built = true;
            return result;
        } finally {
            if (!built) directory.close();
        }
    }

    private void addExactTokens(Document document, String text) {
        var matcher = ASCII_TOKEN.matcher(text);
        Set<String> seen = new LinkedHashSet<>();
        while (matcher.find()) {
            if (matcher.end() - matcher.start() > MAX_EXACT_TOKEN_CHARS) continue;
            String token = matcher.group().toLowerCase(Locale.ROOT);
            if (seen.add(token)) document.add(new StringField(EXACT, token, Field.Store.NO));
        }
    }

    private Query query(String text) throws IOException {
        var query = new BooleanQuery.Builder();
        Set<String> terms = new LinkedHashSet<>();
        try (var stream = analyzer.tokenStream(TEXT, text)) {
            var term = stream.addAttribute(CharTermAttribute.class);
            stream.reset();
            while (terms.size() < MAX_QUERY_TERMS && stream.incrementToken()) {
                terms.add(term.toString());
            }
            stream.end();
        }
        for (String term : terms) {
            query.add(new TermQuery(new Term(TEXT, term)), BooleanClause.Occur.SHOULD);
        }
        Set<String> exact = new LinkedHashSet<>();
        var matcher = ASCII_TOKEN.matcher(text);
        while (exact.size() < MAX_QUERY_TERMS && matcher.find()) {
            if (matcher.end() - matcher.start() <= MAX_EXACT_TOKEN_CHARS) {
                exact.add(matcher.group().toLowerCase(Locale.ROOT));
            }
        }
        for (String term : exact) {
            query.add(new BoostQuery(new TermQuery(new Term(EXACT, term)), 4f),
                    BooleanClause.Occur.SHOULD);
        }
        return terms.isEmpty() && exact.isEmpty() ? null : query.build();
    }

    private record Snapshot(ByteBuffersDirectory directory, DirectoryReader reader,
                            IndexSearcher searcher) implements AutoCloseable {
        @Override public void close() throws IOException {
            try {
                reader.close();
            } finally {
                directory.close();
            }
        }
    }
}
