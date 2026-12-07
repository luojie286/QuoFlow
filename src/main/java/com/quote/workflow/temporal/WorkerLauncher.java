package com.quote.workflow.temporal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.config.AppProperties;
import com.quote.workflow.config.JacksonConfig;
import com.quote.workflow.config.SqliteConfig;
import com.quote.workflow.config.TemporalConfig;
import com.quote.workflow.domain.QuoteValidator;
import com.quote.workflow.extraction.FakeQuoteExtractor;
import com.quote.workflow.extraction.OpenAiCompatibleQuoteExtractor;
import com.quote.workflow.extraction.QuoteExtractor;
import com.quote.workflow.extraction.RuleBasedQuoteExtractor;
import com.quote.workflow.parsing.PdfQuoteParser;
import com.quote.workflow.storage.LocalBlobStore;
import com.quote.workflow.storage.SqliteQuoteRepository;
import com.quote.workflow.storage.SqliteTransactionRunner;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone Temporal Worker launcher for connecting to a live Temporal server (e.g. `temporal server start-dev`).
 */
public final class WorkerLauncher {

    private static final Logger log = LoggerFactory.getLogger(WorkerLauncher.class);

    private WorkerLauncher() {}

    public static void main(String[] args) throws InterruptedException {
        String target = envOrDefault("TEMPORAL_ADDRESS", "127.0.0.1:7233");
        String namespace = envOrDefault("TEMPORAL_NAMESPACE", "default");
        String taskQueue = envOrDefault("TEMPORAL_TASK_QUEUE", "quote-ingestion-queue");
        Path dataDir = Path.of(envOrDefault("APP_DATA_DIR", "./data"));
        Path sqlitePath = Path.of(envOrDefault("APP_SQLITE_PATH", "./data/workflow.db"));
        String extractorMode = envOrDefault("APP_EXTRACTOR_MODE", "rule");

        ObjectMapper objectMapper = JacksonConfig.createObjectMapper();
        DataSource dataSource = SqliteConfig.createSqliteDataSource(sqlitePath);
        SqliteTransactionRunner txRunner = new SqliteTransactionRunner(dataSource);
        txRunner.initializeSchema();
        SqliteQuoteRepository repository = new SqliteQuoteRepository(txRunner, objectMapper);
        LocalBlobStore blobStore = new LocalBlobStore(dataDir, objectMapper);
        PdfQuoteParser pdfQuoteParser = new PdfQuoteParser();
        QuoteValidator quoteValidator = new QuoteValidator();
        QuoteExtractor extractor = createExtractor(extractorMode, objectMapper);

        QuoteActivitiesImpl activities = new QuoteActivitiesImpl(
                blobStore, pdfQuoteParser, extractor, quoteValidator, repository);

        WorkflowServiceStubs serviceStubs = WorkflowServiceStubs.newServiceStubs(
                WorkflowServiceStubsOptions.newBuilder().setTarget(target).build());
        WorkflowClient client = WorkflowClient.newInstance(
                serviceStubs,
                WorkflowClientOptions.newBuilder()
                        .setNamespace(namespace)
                        .setDataConverter(TemporalConfig.createDataConverter())
                        .build());

        WorkerFactory factory = WorkerFactory.newInstance(client);
        Worker worker = factory.newWorker(taskQueue);
        worker.registerWorkflowImplementationTypes(QuoteIngestionWorkflowImpl.class);
        worker.registerActivitiesImplementations(activities);
        factory.start();

        log.info("Standalone Temporal Worker started target={} namespace={} taskQueue={} extractorMode={}",
                target, namespace, taskQueue, extractorMode);

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutting down Temporal Worker...");
            factory.shutdown();
            serviceStubs.shutdown();
            shutdownLatch.countDown();
        }));
        shutdownLatch.await();
    }

    private static QuoteExtractor createExtractor(String mode, ObjectMapper objectMapper) {
        return switch (mode.toLowerCase()) {
            case "llm" -> {
                AppProperties.LlmProperties llm = new AppProperties.LlmProperties();
                llm.setBaseUrl(envOrDefault("LLM_BASE_URL", "https://api.openai.com/v1"));
                llm.setApiKey(envOrDefault("LLM_API_KEY", ""));
                llm.setModel(envOrDefault("LLM_MODEL", "gpt-4o-mini"));
                yield new OpenAiCompatibleQuoteExtractor(llm, objectMapper);
            }
            case "fake" -> new FakeQuoteExtractor();
            default -> new RuleBasedQuoteExtractor();
        };
    }

    private static String envOrDefault(String key, String defaultValue) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? defaultValue : value;
    }
}
