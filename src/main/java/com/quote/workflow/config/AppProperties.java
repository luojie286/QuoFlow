package com.quote.workflow.config;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private String dataDir = "./data";
    private String sqlitePath = "./data/workflow.db";
    private long maxFileSizeBytes = 20L * 1024L * 1024L;
    private TemporalProperties temporal = new TemporalProperties();
    private WorkflowProperties workflow = new WorkflowProperties();
    private ExtractorProperties extractor = new ExtractorProperties();
    private LlmProperties llm = new LlmProperties();

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public Path resolveDataDir() {
        return Path.of(dataDir).toAbsolutePath().normalize();
    }

    public String getSqlitePath() {
        return sqlitePath;
    }

    public void setSqlitePath(String sqlitePath) {
        this.sqlitePath = sqlitePath;
    }

    public Path resolveSqlitePath() {
        return Path.of(sqlitePath).toAbsolutePath().normalize();
    }

    public long getMaxFileSizeBytes() {
        return maxFileSizeBytes;
    }

    public void setMaxFileSizeBytes(long maxFileSizeBytes) {
        this.maxFileSizeBytes = maxFileSizeBytes;
    }

    public TemporalProperties getTemporal() {
        return temporal;
    }

    public void setTemporal(TemporalProperties temporal) {
        this.temporal = temporal;
    }

    public WorkflowProperties getWorkflow() {
        return workflow;
    }

    public void setWorkflow(WorkflowProperties workflow) {
        this.workflow = workflow;
    }

    public ExtractorProperties getExtractor() {
        return extractor;
    }

    public void setExtractor(ExtractorProperties extractor) {
        this.extractor = extractor;
    }

    public LlmProperties getLlm() {
        return llm;
    }

    public void setLlm(LlmProperties llm) {
        this.llm = llm;
    }

    public static class TemporalProperties {
        private String mode = "remote";
        private String target = "127.0.0.1:7233";
        private String namespace = "default";
        private String taskQueue = "quote-ingestion-queue";
        private boolean autoStartWorker = false;

        public String getMode() {
            return mode;
        }

        public void setMode(String mode) {
            this.mode = mode;
        }

        public String getTarget() {
            return target;
        }

        public void setTarget(String target) {
            this.target = target;
        }

        public String getNamespace() {
            return namespace;
        }

        public void setNamespace(String namespace) {
            this.namespace = namespace;
        }

        public String getTaskQueue() {
            return taskQueue;
        }

        public void setTaskQueue(String taskQueue) {
            this.taskQueue = taskQueue;
        }

        public boolean isAutoStartWorker() {
            return autoStartWorker;
        }

        public void setAutoStartWorker(boolean autoStartWorker) {
            this.autoStartWorker = autoStartWorker;
        }
    }

    public static class WorkflowProperties {
        private long reviewTimeoutSeconds = 604800L;

        public long getReviewTimeoutSeconds() {
            return reviewTimeoutSeconds;
        }

        public void setReviewTimeoutSeconds(long reviewTimeoutSeconds) {
            this.reviewTimeoutSeconds = reviewTimeoutSeconds;
        }

        public Duration reviewTimeout() {
            return Duration.ofSeconds(reviewTimeoutSeconds);
        }
    }

    public static class ExtractorProperties {
        private String mode = "fake";

        public String getMode() {
            return mode;
        }

        public void setMode(String mode) {
            this.mode = mode;
        }
    }

    public static class LlmProperties {
        private String baseUrl = "https://api.openai.com/v1";
        private String apiKey = "";
        private String model = "gpt-4o-mini";
        private int timeoutSeconds = 45;
        private boolean useStrictJsonSchema = true;

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public int getTimeoutSeconds() {
            return timeoutSeconds;
        }

        public void setTimeoutSeconds(int timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
        }

        public boolean isUseStrictJsonSchema() {
            return useStrictJsonSchema;
        }

        public void setUseStrictJsonSchema(boolean useStrictJsonSchema) {
            this.useStrictJsonSchema = useStrictJsonSchema;
        }

        @Override
        public String toString() {
            return "LlmProperties{baseUrl='" + baseUrl + "', model='" + model + "', timeoutSeconds=" + timeoutSeconds + "}";
        }
    }
}
