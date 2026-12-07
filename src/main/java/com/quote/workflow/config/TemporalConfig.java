package com.quote.workflow.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.temporal.QuoteActivities;
import com.quote.workflow.temporal.QuoteIngestionWorkflowImpl;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.common.converter.JacksonJsonPayloadConverter;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration
public class TemporalConfig {

    public static DataConverter createDataConverter() {
        ObjectMapper temporalMapper = JacksonJsonPayloadConverter.newDefaultObjectMapper();
        JacksonConfig.configure(temporalMapper);
        return DefaultDataConverter.newDefaultInstance()
                .withPayloadConverterOverrides(new JacksonJsonPayloadConverter(temporalMapper));
    }

    @Bean
    public DataConverter temporalDataConverter() {
        return createDataConverter();
    }

    @Bean(destroyMethod = "shutdown")
    @Lazy
    @ConditionalOnProperty(name = "app.temporal.mode", havingValue = "remote", matchIfMissing = true)
    @ConditionalOnMissingBean
    public WorkflowServiceStubs workflowServiceStubs(AppProperties appProperties) {
        WorkflowServiceStubsOptions options = WorkflowServiceStubsOptions.newBuilder()
                .setTarget(appProperties.getTemporal().getTarget())
                .build();
        return WorkflowServiceStubs.newServiceStubs(options);
    }

    @Bean
    @Lazy
    @ConditionalOnProperty(name = "app.temporal.mode", havingValue = "remote", matchIfMissing = true)
    @ConditionalOnMissingBean
    public WorkflowClient workflowClient(
            WorkflowServiceStubs serviceStubs,
            AppProperties appProperties,
            DataConverter dataConverter) {
        WorkflowClientOptions options = WorkflowClientOptions.newBuilder()
                .setNamespace(appProperties.getTemporal().getNamespace())
                .setDataConverter(dataConverter)
                .build();
        return WorkflowClient.newInstance(serviceStubs, options);
    }

    @Bean(destroyMethod = "shutdown")
    @ConditionalOnProperty(name = "app.temporal.auto-start-worker", havingValue = "true")
    @ConditionalOnMissingBean
    public WorkerFactory workerFactory(
            WorkflowClient workflowClient,
            AppProperties appProperties,
            QuoteActivities quoteActivities) {
        WorkerFactory factory = WorkerFactory.newInstance(workflowClient);
        Worker worker = factory.newWorker(appProperties.getTemporal().getTaskQueue());
        worker.registerWorkflowImplementationTypes(QuoteIngestionWorkflowImpl.class);
        worker.registerActivitiesImplementations(quoteActivities);
        factory.start();
        return factory;
    }
}
