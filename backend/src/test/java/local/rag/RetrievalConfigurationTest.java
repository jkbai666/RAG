package local.rag;

import static org.assertj.core.api.Assertions.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.io.ClassPathResource;

/** Verify production YAML binding without reading or displaying real model credentials. */
class RetrievalConfigurationTest {
    private Binder binder() throws Exception {
        var sources = new MutablePropertySources();
        sources.addFirst(new MapPropertySource("isolated-keys", Map.of(
            "rag.chat-api-key", "", "rag.embedding-api-key", "",
            "rag.rerank.api-key", "", "rag.rerank.endpoint", "")));
        for (var source : new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))) {
            Object key = source.getProperty("rag.rerank.api-key");
            assertThat(key instanceof String).as("Rerank key must be a literal YAML scalar").isTrue();
            assertThat(((String) key).contains("${")).as("Do not import legacy model keys").isFalse();
            sources.addLast(source);
        }
        return new Binder(ConfigurationPropertySources.from(sources), new PropertySourcesPlaceholdersResolver(sources));
    }

    @Test void productionYamlEnablesBoundedHybridRetrieval() throws Exception {
        var p = binder().bind("rag.retrieval", Bindable.of(RetrievalProperties.class)).orElseThrow(IllegalStateException::new);
        p.validate();
        assertThat(p.getMode()).isEqualTo(RetrievalProperties.Mode.HYBRID);
        assertThat(p.getVectorCandidates()).isEqualTo(20);
        assertThat(p.getKeywordCandidates()).isEqualTo(20);
        assertThat(p.getFusedCandidates()).isEqualTo(30);
        assertThat(p.getRrfK()).isEqualTo(60);
        assertThat(p.getTopK()).isEqualTo(5);
    }

    @Test void rerankConfigurationIsIndependentAndEmptyKeyNeverSendsHttp() throws Exception {
        var p = binder().bind("rag.rerank", Bindable.of(RerankProperties.class)).orElseThrow(IllegalStateException::new);
        assertThat(p.isEnabled()).isTrue();
        assertThat(p.getModel()).isEqualTo("qwen3-rerank");
        assertThat(p.getTimeoutSeconds()).isEqualTo(10);
        assertThat(p.getMaxInputBytes()).isEqualTo(120000);
        assertThat(new DashScopeReranker(p).configured()).isFalse();
        p.setApiKey("fixture-rerank-key");
        assertThat(p.toString()).doesNotContain("fixture-rerank-key");
        assertThat(new DashScopeReranker(p).configured()).isFalse();
    }
}
