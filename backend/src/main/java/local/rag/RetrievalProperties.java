package local.rag;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "rag.retrieval")
public class RetrievalProperties {
    public enum Mode { VECTOR, HYBRID }

    private Mode mode = Mode.HYBRID;
    private int vectorCandidates = 20;
    private int keywordCandidates = 20;
    private int fusedCandidates = 30;
    private int rrfK = 60;
    private int topK = 5;

    public Mode getMode() { return mode; }
    public void setMode(Mode mode) { this.mode = mode; }
    public int getVectorCandidates() { return vectorCandidates; }
    public void setVectorCandidates(int value) { vectorCandidates = value; }
    public int getKeywordCandidates() { return keywordCandidates; }
    public void setKeywordCandidates(int value) { keywordCandidates = value; }
    public int getFusedCandidates() { return fusedCandidates; }
    public void setFusedCandidates(int value) { fusedCandidates = value; }
    public int getRrfK() { return rrfK; }
    public void setRrfK(int value) { rrfK = value; }
    public int getTopK() { return topK; }
    public void setTopK(int value) { topK = value; }

    @PostConstruct public void validate() {
        if (mode == null) throw new IllegalArgumentException("Retrieval mode is required");
        bounded(vectorCandidates, 100, "vectorCandidates");
        bounded(keywordCandidates, 100, "keywordCandidates");
        bounded(fusedCandidates, 30, "fusedCandidates");
        bounded(rrfK, 100, "rrfK");
        bounded(topK, 5, "topK");
    }

    private static void bounded(int value, int max, String name) {
        if (value < 1 || value > max) throw new IllegalArgumentException("Invalid retrieval " + name);
    }
}
