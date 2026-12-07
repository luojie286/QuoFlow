package com.quote.workflow;

import com.quote.workflow.config.AppProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(AppProperties.class)
public class QuoteWorkflowApplication {

    public static void main(String[] args) {
        SpringApplication.run(QuoteWorkflowApplication.class, args);
    }
}
