package local.rag;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "rag.rerank")
public class RerankProperties {
    private boolean enabled = true;
    private String endpoint = "";
    private String apiKey = "";
    private String model = "qwen3-rerank";
    private int timeoutSeconds = 10;
    private int maxInputBytes = 120000;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getEndpoint() { return endpoint; }
    public void setEndpoint(String endpoint) { this.endpoint = endpoint; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public int getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(int timeoutSeconds) {
        if (timeoutSeconds < 1 || timeoutSeconds > 60) {
            throw new IllegalArgumentException("Rerank timeout must be between 1 and 60 seconds");
        }
        this.timeoutSeconds = timeoutSeconds;
    }
    public int getMaxInputBytes() { return maxInputBytes; }
    public void setMaxInputBytes(int maxInputBytes) {
        if (maxInputBytes < 1 || maxInputBytes > 120000) {
            throw new IllegalArgumentException("Rerank input budget must be between 1 and 120000 bytes");
        }
        this.maxInputBytes = maxInputBytes;
    }

    @Override public String toString() {
        return "RerankProperties[enabled=" + enabled + ", endpoint=<redacted>, apiKey=<redacted>,"
            + " model=<redacted>, timeoutSeconds=" + timeoutSeconds + ", maxInputBytes=" + maxInputBytes + "]";
    }
}
