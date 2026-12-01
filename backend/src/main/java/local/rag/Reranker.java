package local.rag;

import java.util.List;

/** A separate ranking model; scores are only comparable within one request. */
public interface Reranker {
    record Ranked(int index, double score) {}
    boolean configured();
    /** Return every input index exactly once in descending score order. */
    List<Ranked> rank(String query, List<String> documents);

    final class Failure extends RuntimeException {
        private final String code;
        public Failure(String code) {
            super("Reranking unavailable");
            this.code = code != null && code.matches("[A-Z][A-Z0-9_]{0,63}") ? code : "RERANK_ERROR";
        }
        public String code() { return code; }
    }
}
