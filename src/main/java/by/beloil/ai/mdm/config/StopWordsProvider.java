package by.beloil.ai.mdm.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.google.inject.Singleton;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Loads normalized low-information stop words from {@code config/stop-words.yml}.
 */
@Slf4j
@Singleton
public class StopWordsProvider {

    private static final String STOP_WORDS_YAML_PATH = "config/stop-words.yml";

    private final Set<String> stopWords;

    public StopWordsProvider() {
        this.stopWords = loadFromYaml();
    }

    /**
     * Constructor allowing explicit stop-word injection (e.g., for unit tests).
     */
    public StopWordsProvider(Set<String> customStopWords) {
        this.stopWords = (customStopWords == null) ? Set.of() : normalizeSet(customStopWords);
    }

    public Set<String> getStopWords() {
        return stopWords;
    }

    private Set<String> loadFromYaml() {
        Path path = AppPathResolver.resolve(STOP_WORDS_YAML_PATH);
        if (!Files.exists(path)) {
            log.warn("Stop-words file not found at {}. Continuing without stop-word filtering.",
                    path.toAbsolutePath());
            return Set.of();
        }

        ObjectMapper yamlMapper = new ObjectMapper(new YAMLFactory());
        try (InputStream is = Files.newInputStream(path)) {
            StopWordsFile parsed = yamlMapper.readValue(is, StopWordsFile.class);
            if (parsed == null || parsed.getStopWords() == null || parsed.getStopWords().isEmpty()) {
                log.warn("Stop-words file {} is empty. Continuing without stop-word filtering.",
                        path.toAbsolutePath());
                return Set.of();
            }

            Set<String> loaded = normalizeSet(parsed.getStopWords());
            log.info("Loaded {} stop words from {}", loaded.size(), path.toAbsolutePath());
            return loaded;
        } catch (IOException e) {
            log.error("Failed to parse {}. Continuing without stop-word filtering.", path.toAbsolutePath(), e);
            return Set.of();
        }
    }

    private static Set<String> normalizeSet(Iterable<String> words) {
        Set<String> result = new HashSet<>();
        for (String w : words) {
            if (w != null) {
                String clean = w.toLowerCase(Locale.ROOT).replace('ё', 'е').trim();
                if (!clean.isEmpty()) {
                    result.add(clean);
                }
            }
        }
        return Set.copyOf(result);
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class StopWordsFile {
        @JsonProperty("stop_words")
        private List<String> stopWords;
    }
}
