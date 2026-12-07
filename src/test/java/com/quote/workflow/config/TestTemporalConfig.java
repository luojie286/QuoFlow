package com.quote.workflow.config;

import com.quote.workflow.temporal.QuoteActivities;
import com.quote.workflow.temporal.QuoteIngestionWorkflowImpl;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.common.converter.DataConverter;
import io.temporal.testing.TestEnvironmentOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty(name = "app.temporal.mode", havingValue = "test-in-memory")
public class TestTemporalConfig {

    @Bean(destroyMethod = "close")
    public TestWorkflowEnvironment testWorkflowEnvironment(
            AppProperties appProperties,
            DataConverter dataConverter,
            QuoteActivities quoteActivities) {
        TestEnvironmentOptions options = TestEnvironmentOptions.newBuilder()
                .setWorkflowClientOptions(WorkflowClientOptions.newBuilder()
                        .setNamespace(appProperties.getTemporal().getNamespace())
                        .setDataConverter(dataConverter)
                        .build())
                .build();
        TestWorkflowEnvironment env = TestWorkflowEnvironment.newInstance(options);
        Worker worker = env.newWorker(appProperties.getTemporal().getTaskQueue());
        worker.registerWorkflowImplementationTypes(QuoteIngestionWorkflowImpl.class);
        worker.registerActivitiesImplementations(quoteActivities);
        env.start();
        return env;
    }

    @Bean
    public WorkflowClient workflowClient(TestWorkflowEnvironment testWorkflowEnvironment) {
        return testWorkflowEnvironment.getWorkflowClient();
    }
}
