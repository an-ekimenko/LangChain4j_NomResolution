package by.beloil.ai.mdm;

import by.beloil.ai.mdm.config.AIProxyModule;
import by.beloil.ai.mdm.config.AppPathResolver;
import by.beloil.ai.mdm.service.NomenclatureResolutionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.google.inject.Guice;
import com.google.inject.Injector;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.SessionFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Application entry point for the Nomenclature Entity Resolution pipeline.
 *
 * <pre>
 * Usage:
 *   - Default (no args) : runs incremental resolution against the 32-hour rolling delta view.
 *   - fsv               : runs full historical resolution against the complete staging view since 2024.
 * </pre>
 */
@Slf4j
public class MainLauncher_Nom {

    private static final String FULL_SOURCE_VIEW_FLAG = "fsv";

    public static void main(String[] args) {
        long startMs = System.currentTimeMillis();
        boolean fullSourceView = hasFullSourceViewFlag(args);
        boolean incrementalOnly = !fullSourceView;

        log.info("Starting LangChain4j_NomResolution (mode={})",
                incrementalOnly ? "INCREMENTAL (32h delta)" : "FULL_SOURCE_VIEW (since 2024)");

        Injector injector = null;
        int exitCode = 0;

        try {
            injector = Guice.createInjector(new AIProxyModule());
            NomenclatureResolutionService resolutionService =
                    injector.getInstance(NomenclatureResolutionService.class);

            int savedCount = resolutionService.execute(incrementalOnly);
            long durationMs = System.currentTimeMillis() - startMs;

            log.info("Pipeline finished successfully in {}s. Total dictionary records persisted: {}",
                    durationMs / 1000, savedCount);

            writeExecutionReceipt("SUCCESS", savedCount, durationMs, null);
        } catch (Exception e) {
            long durationMs = System.currentTimeMillis() - startMs;
            log.error("Fatal error during nomenclature resolution pipeline execution", e);

            String errorMessage = (e.getMessage() != null && !e.getMessage().isBlank())
                    ? e.getClass().getSimpleName() + ": " + e.getMessage()
                    : e.getClass().getName();
            writeExecutionReceipt("ERROR", 0, durationMs, errorMessage);
            exitCode = 1;
        } finally {
            closeSessionFactory(injector);
        }

        System.exit(exitCode);
    }

    private static boolean hasFullSourceViewFlag(String[] args) {
        if (args == null || args.length == 0) {
            return false;
        }
        return Arrays.stream(args)
                .filter(arg -> arg != null && !arg.isBlank())
                .map(arg -> arg.replaceFirst("^-+", "").trim().toLowerCase(Locale.ROOT))
                .anyMatch(FULL_SOURCE_VIEW_FLAG::equals);
    }

    private static void closeSessionFactory(Injector injector) {
        if (injector == null) {
            return;
        }
        try {
            SessionFactory sessionFactory = injector.getInstance(SessionFactory.class);
            if (sessionFactory != null && !sessionFactory.isClosed()) {
                sessionFactory.close();
                log.info("Hibernate SessionFactory closed.");
            }
        } catch (Exception e) {
            log.warn("Failed to cleanly close Hibernate SessionFactory", e);
        }
    }

    /**
     * Writes a YAML execution receipt ({@code exchange/result.yaml}) summarizing the pipeline run.
     *
     * <p>Creates the {@code exchange} directory relative to the application root if it does not exist,
     * and records the status, timestamp, affected record count, execution duration, and an optional error message.
     *
     * @param status         the final execution status (e.g., {@code "SUCCESS"} or {@code "ERROR"})
     * @param recordsUpdated the number of records upserted during execution
     * @param durationMs     total execution duration in milliseconds
     * @param error          error details if the run failed, or {@code null} when successful
     */
    private static void writeExecutionReceipt(String status, int recordsUpdated, long durationMs, String error) {
        try {
            Path exchangeDirPath = AppPathResolver.resolve("exchange");
            Files.createDirectories(exchangeDirPath);

            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("status", status);
            receipt.put("timestamp", LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
            receipt.put("records_upserted", recordsUpdated);
            receipt.put("duration_ms", durationMs);
            if (error != null) {
                receipt.put("error", error);
            }

            ObjectMapper yamlMapper = new ObjectMapper(new YAMLFactory());
            yamlMapper.writeValue(exchangeDirPath.resolve("result.yaml").toFile(), receipt);
        } catch (Exception e) {
            log.error("Failed to write execution receipt file exchange/result.yaml", e);
        }
    }
}
