package by.beloil.ai.mdm.config;

import by.beloil.ai.mdm.model.NomenclatureDictEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.google.inject.AbstractModule;
import com.google.inject.Provides;
import com.google.inject.Singleton;

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.ollama.OllamaEmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Google Guice dependency injection module wiring application configuration,
 * Hibernate persistence, and LangChain4j inference components.
 *
 * <pre>
 * Singleton bindings provided:
 *   - {@link AppConfig}         - fail-fast YAML configuration loaded from {@code config/properties.yaml}
 *   - {@link SessionFactory}    - Hibernate ORM session factory backed by {@code config/Hibernate.cfg.xml}
 *   - {@link ChatLanguageModel} - local/remote Ollama chat model enforcing deterministic JSON output
 * </pre>
 */
@Slf4j
public class AIProxyModule extends AbstractModule {

    private static final String CONFIG_YAML_PATH = "config/properties.yaml";
    private static final String HIBERNATE_CFG_PATH = "config/Hibernate.cfg.xml";

    @Override
    protected void configure() {
        // Explicit interface-to-implementation bindings can be registered here if needed
    }

    /**
     * Loads and deserializes {@code config/properties.yaml} into {@link AppConfig}.
     *
     * @return parsed {@link AppConfig} singleton instance
     * @throws IllegalStateException if the configuration file is missing or cannot be parsed
     */
    @Provides
    @Singleton
    public AppConfig provideAppConfig() {
        Path configPath = AppPathResolver.resolve(CONFIG_YAML_PATH);
        if (!Files.exists(configPath)) {
            throw new IllegalStateException("Configuration file not found: " + configPath.toAbsolutePath());
        }

        ObjectMapper yamlMapper = new ObjectMapper(new YAMLFactory());
        try (InputStream is = Files.newInputStream(configPath)) {
            AppConfig config = yamlMapper.readValue(is, AppConfig.class);
            log.info("Loaded application configuration from {}", configPath.toAbsolutePath());
            return config;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to parse configuration file: " + configPath.toAbsolutePath(), e);
        }
    }

    /**
     * Builds the singleton Hibernate {@link SessionFactory} from {@code config/Hibernate.cfg.xml}
     * and registers {@link NomenclatureDictEntity}.
     *
     * @return configured Hibernate {@link SessionFactory} instance
     * @throws IllegalStateException if {@code config/Hibernate.cfg.xml} is missing
     */
    @Provides
    @Singleton
    public SessionFactory provideSessionFactory() {
        Path cfgPath = AppPathResolver.resolve(HIBERNATE_CFG_PATH);
        if (!Files.exists(cfgPath)) {
            throw new IllegalStateException("Hibernate configuration file not found: " + cfgPath.toAbsolutePath());
        }

        Configuration configuration = new Configuration();
        configuration.configure(cfgPath.toFile());
        configuration.addAnnotatedClass(NomenclatureDictEntity.class);

        log.info("Initializing Hibernate SessionFactory using {}", cfgPath.toAbsolutePath());
        return configuration.buildSessionFactory();
    }

    /**
     * Configures the LangChain4j {@link ChatLanguageModel} backed by a local or remote Ollama server,
     * enforcing deterministic JSON output.
     *
     * @param appConfig root application configuration containing LLM endpoint and inference parameters
     * @return configured {@link OllamaChatModel} instance
     */
    @Provides
    @Singleton
    public ChatLanguageModel provideChatLanguageModel(AppConfig appConfig) {
        AppConfig.LlmConfig llm = appConfig.getNomenclature().getLlm();
        log.info("Initializing OllamaChatModel (url={}, model={}, numCtx={}, timeout={}s)",
                llm.getBaseUrl(), llm.getModelName(), llm.getNumCtx(), llm.getTimeoutSeconds());

        return OllamaChatModel.builder()
                .baseUrl(llm.getBaseUrl())
                .modelName(llm.getModelName())
                .temperature(llm.getTemperature())
                .numCtx(llm.getNumCtx())
                .timeout(Duration.ofSeconds(llm.getTimeoutSeconds()))
                .maxRetries(llm.getMaxRetries())
                .format("json")
                .build();
    }
    
    /**
     * Configures the Ollama {@link EmbeddingModel} used to vectorize canonical and raw nomenclature strings.
     *
     * @param appConfig root application configuration
     * @return configured {@link OllamaEmbeddingModel} instance
     */
    @Provides
    @Singleton
    public EmbeddingModel provideEmbeddingModel(AppConfig appConfig) {
        var cfg = appConfig.getNomenclature();
        String baseUrl = cfg.getLlm().getBaseUrl();
        String modelName = cfg.getQdrant().getEmbeddingModel();

        log.info("Initializing OllamaEmbeddingModel (url={}, model={})", baseUrl, modelName);
        return OllamaEmbeddingModel.builder()
                .baseUrl(baseUrl)
                .modelName(modelName)
                .timeout(Duration.ofSeconds(cfg.getLlm().getTimeoutSeconds()))
                .build();
    }

    /**
     * Configures the LangChain4j {@link EmbeddingStore} backed by Docker Qdrant over gRPC.
     *
     * @param appConfig root application configuration containing Qdrant host, gRPC port, and collection name
     * @return configured {@link QdrantEmbeddingStore} instance
     */
    @Provides
    @Singleton
    public EmbeddingStore<TextSegment> provideEmbeddingStore(AppConfig appConfig) {
        var qdrant = appConfig.getNomenclature().getQdrant();
        log.info("Initializing QdrantEmbeddingStore (host={}, grpcPort={}, collection={})",
                qdrant.getHost(), qdrant.getPort(), qdrant.getCollectionName());

        return QdrantEmbeddingStore.builder()
                .host(qdrant.getHost())
                .port(qdrant.getPort())
                .collectionName(qdrant.getCollectionName())
                .build();
    }

}


