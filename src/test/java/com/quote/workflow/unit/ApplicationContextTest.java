package com.quote.workflow.unit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.config.AppProperties;
import java.math.BigDecimal;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
class ApplicationContextTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("app.data-dir", () -> tempDir.resolve("data").toString());
        registry.add("app.sqlite-path", () -> tempDir.resolve("data/workflow.db").toString());
    }

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AppProperties appProperties;

    record SamplePrice(
            String itemName,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal unitPrice) {}

    @Test
    void contextLoadsWithConfiguredObjectMapperAndProperties() throws Exception {
        assertThat(appProperties.getMaxFileSizeBytes()).isEqualTo(20L * 1024L * 1024L);
        assertThat(appProperties.getWorkflow().getReviewTimeoutSeconds()).isEqualTo(604800L);

        SamplePrice sample = new SamplePrice("阀门", new BigDecimal("80.00"));
        String json = objectMapper.writeValueAsString(sample);
        assertThat(json).contains("\"item_name\":\"阀门\"");
        assertThat(json).contains("\"unit_price\":\"80.00\"");

        SamplePrice fromString =
                objectMapper.readValue("{\"item_name\":\"阀门\",\"unit_price\":\"1250.50\"}", SamplePrice.class);
        SamplePrice fromNumber =
                objectMapper.readValue("{\"item_name\":\"阀门\",\"unit_price\":1250.50}", SamplePrice.class);
        assertThat(fromString.unitPrice()).isEqualByComparingTo("1250.50");
        assertThat(fromNumber.unitPrice()).isEqualByComparingTo("1250.50");
    }
}
