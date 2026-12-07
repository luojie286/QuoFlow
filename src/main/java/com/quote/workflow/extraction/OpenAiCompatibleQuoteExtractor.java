package com.quote.workflow.extraction;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.config.AppProperties;
import com.quote.workflow.domain.CurrencyCode;
import com.quote.workflow.domain.EvidenceSpan;
import com.quote.workflow.domain.ParsedPage;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.QuoteHeader;
import com.quote.workflow.domain.QuoteLineItem;
import com.quote.workflow.domain.UnitNormalizer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * OpenAI-compatible Chat Completions extractor using JDK 21 HttpClient and Structured Outputs (json_schema).
 */
@Component
@ConditionalOnProperty(name = "app.extractor.mode", havingValue = "llm")
public class OpenAiCompatibleQuoteExtractor implements QuoteExtractor {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleQuoteExtractor.class);
    private static final int MAX_PROMPT_CHARS = 32_000;

    private static final String SYSTEM_PROMPT = """
            你是一个高精度供应商报价单结构化抽取助手。请严格遵循以下规则，仅输出符合 JSON Schema 的 JSON：
            1. 所有金额（unit_price、line_subtotal）和数量（quantity）必须严格按原文数字输出为十进制字符串，禁止自行四舍五入、禁止换算单位、禁止自行重算覆盖原单小计。
            2. 每条明细的 evidence.quote 必须逐字抄录对应页文本中的原文行（完整覆盖数量、单位、单价与小计等关键信息），严禁改写、省略数字或翻译。
            3. 遇到跨页表格（后续页无表头）时，沿用第 1 页表头语义，但 evidence.page_no 必须填写该明细真实所在的 1-based 页码。
            4. 计价单位（unit）必须按原文单位如实返回（例如“箱”、“盒”、“件”、“台”、“套”、“PCS”、“BOX”等）；遇到缺失或模糊单位时不要猜测，请返回空字符串以便确定性校验拦截转人工复核。遇到缺失或“待定”的单价/数量时请返回 null，严禁跳过该行。
            5. currency 归一化为标准 ISO 代码：CNY / USD / EUR / HKD / JPY。若原文无小计列则 line_subtotal 返回 null。
            6. override_subtotal_mismatch 固定为 false，override_reason 固定为 null。
            7. 输出 JSON 对象结构必须严格为：
               {"header":{"quote_number":string|null,"quote_date":string|null,"default_currency":string|null},"items":[{"line_no":int,"sku":string,"item_name":string,"quantity":string|null,"unit":string,"unit_price":string|null,"currency":string,"line_subtotal":string|null,"evidence":{"page_no":int,"quote":string},"override_subtotal_mismatch":false,"override_reason":null}]}
            """;

    private final AppProperties.LlmProperties llmProperties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Autowired
    public OpenAiCompatibleQuoteExtractor(AppProperties appProperties, ObjectMapper objectMapper) {
        this(appProperties.getLlm(), objectMapper);
    }

    public OpenAiCompatibleQuoteExtractor(AppProperties.LlmProperties llmProperties, ObjectMapper objectMapper) {
        this(llmProperties, objectMapper, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(15, Math.max(5, llmProperties.getTimeoutSeconds()))))
                .build());
    }

    public OpenAiCompatibleQuoteExtractor(
            AppProperties.LlmProperties llmProperties, ObjectMapper objectMapper, HttpClient httpClient) {
        this.llmProperties = llmProperties;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
    }

    @Override
    public QuoteCandidate extract(String documentId, String supplierId, List<ParsedPage> pages) {
        if (llmProperties.getApiKey() == null || llmProperties.getApiKey().isBlank()) {
            throw new PermanentExtractionException("LLM_API_KEY is not configured");
        }
        if (pages == null || pages.isEmpty()) {
            return new QuoteCandidate(new QuoteHeader(null, null, null), List.of());
        }

        List<String> pageChunks = buildPageChunks(pages);
        if (pageChunks.size() == 1) {
            return callLlmForChunk(documentId, supplierId, pageChunks.getFirst());
        }

        QuoteHeader mergedHeader = null;
        List<QuoteLineItem> mergedItems = new ArrayList<>();
        int nextLineNo = 1;
        for (String chunk : pageChunks) {
            QuoteCandidate part = callLlmForChunk(documentId, supplierId, chunk);
            if (mergedHeader == null && part.header() != null) {
                mergedHeader = part.header();
            }
            if (part.items() != null) {
                for (QuoteLineItem item : part.items()) {
                    mergedItems.add(new QuoteLineItem(
                            nextLineNo++,
                            item.sku(),
                            item.itemName(),
                            item.quantity(),
                            item.unit(),
                            item.unitPrice(),
                            item.currency(),
                            item.lineSubtotal(),
                            item.evidence(),
                            false,
                            null));
                }
            }
        }
        return new QuoteCandidate(
                mergedHeader != null ? mergedHeader : new QuoteHeader(null, null, null),
                List.copyOf(mergedItems));
    }

    private QuoteCandidate callLlmForChunk(String documentId, String supplierId, String documentText) {
        return callLlmForChunk(documentId, supplierId, documentText, llmProperties.isUseStrictJsonSchema());
    }

    private QuoteCandidate callLlmForChunk(
            String documentId, String supplierId, String documentText, boolean useStrictSchema) {
        String endpoint = normalizeBaseUrl(llmProperties.getBaseUrl()) + "/chat/completions";
        String requestBody = buildRequestBody(supplierId, documentText, useStrictSchema);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(Math.max(5, llmProperties.getTimeoutSeconds())))
                .header("Authorization", "Bearer " + llmProperties.getApiKey())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            throw new TransientExtractionException("LLM request timed out for document " + documentId, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransientExtractionException("LLM request interrupted for document " + documentId, e);
        } catch (IOException e) {
            throw new TransientExtractionException("LLM network I/O failure for document " + documentId, e);
        }

        int statusCode = response.statusCode();
        if (statusCode == 400 && useStrictSchema && isResponseFormatRejection(response.body())) {
            log.warn("LLM provider rejected strict json_schema (HTTP 400), falling back to json_object documentId={}",
                    documentId);
            return callLlmForChunk(documentId, supplierId, documentText, false);
        }
        if (statusCode == 429 || statusCode >= 500) {
            log.warn("Transient LLM HTTP failure status={} documentId={}", statusCode, documentId);
            throw new TransientExtractionException("LLM returned transient HTTP status " + statusCode);
        }
        if (statusCode == 400 || statusCode == 401 || statusCode == 403 || statusCode == 404) {
            log.error("Permanent LLM HTTP failure status={} documentId={}", statusCode, documentId);
            throw new PermanentExtractionException("LLM returned non-retryable HTTP status " + statusCode);
        }
        if (statusCode < 200 || statusCode >= 300) {
            throw new TransientExtractionException("Unexpected LLM HTTP status " + statusCode);
        }

        return parseCompletionResponse(response.body(), documentId);
    }

    private static boolean isResponseFormatRejection(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        String lower = body.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("response_format") || lower.contains("json_schema");
    }

    private QuoteCandidate parseCompletionResponse(String responseBody, String documentId) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new PermanentExtractionException("LLM response missing choices array for document " + documentId);
            }
            String content = choices.get(0).path("message").path("content").asText(null);
            if (content == null || content.isBlank()) {
                throw new PermanentExtractionException("LLM response message.content is empty for document " + documentId);
            }
            String jsonContent = stripMarkdownFence(content);
            JsonNode payload = objectMapper.readTree(jsonContent);
            return convertPayloadToCandidate(payload);
        } catch (PermanentExtractionException e) {
            throw e;
        } catch (JsonProcessingException e) {
            throw new PermanentExtractionException("Failed to parse LLM JSON output for document " + documentId, e);
        }
    }

    private QuoteCandidate convertPayloadToCandidate(JsonNode payload) {
        JsonNode headerNode = payload.path("header");
        QuoteHeader header = new QuoteHeader(
                asNullableText(headerNode, "quote_number"),
                asNullableText(headerNode, "quote_date"),
                normalizeCurrencyCode(asNullableText(headerNode, "default_currency")));

        List<QuoteLineItem> items = new ArrayList<>();
        JsonNode itemsNode = payload.path("items");
        if (itemsNode.isArray()) {
            int fallbackLine = 1;
            for (JsonNode itemNode : itemsNode) {
                int lineNo = itemNode.has("line_no") && itemNode.get("line_no").canConvertToInt()
                        ? itemNode.get("line_no").asInt()
                        : fallbackLine;
                fallbackLine++;

                JsonNode evidenceNode = itemNode.path("evidence");
                int pageNo = evidenceNode.has("page_no") && evidenceNode.get("page_no").canConvertToInt()
                        ? evidenceNode.get("page_no").asInt()
                        : 1;
                String quote = asNullableText(evidenceNode, "quote");

                String rawCurrency = asNullableText(itemNode, "currency");
                String currency = normalizeCurrencyCode(rawCurrency != null ? rawCurrency : header.defaultCurrency());

                items.add(new QuoteLineItem(
                        lineNo,
                        asNullableText(itemNode, "sku"),
                        asNullableText(itemNode, "item_name"),
                        parseDecimalNullable(itemNode.get("quantity")),
                        asNullableText(itemNode, "unit"),
                        parseDecimalNullable(itemNode.get("unit_price")),
                        currency,
                        parseDecimalNullable(itemNode.get("line_subtotal")),
                        new EvidenceSpan(pageNo, quote),
                        false,
                        null));
            }
        }
        return new QuoteCandidate(header, List.copyOf(items));
    }

    private String buildRequestBody(String supplierId, String documentText, boolean useStrictSchema) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", llmProperties.getModel());
        body.put("temperature", 0);
        body.put("messages", List.of(
                Map.of("role", "system", "content", SYSTEM_PROMPT),
                Map.of("role", "user", "content",
                        "供应商ID: " + supplierId + "\n以下是按页提取的报价单文本，请抽取单头与全部报价明细：\n\n" + documentText)));

        if (useStrictSchema) {
            Map<String, Object> jsonSchema = new LinkedHashMap<>();
            jsonSchema.put("name", "quote_extraction");
            jsonSchema.put("strict", true);
            jsonSchema.put("schema", buildOutputJsonSchema());
            body.put("response_format", Map.of("type", "json_schema", "json_schema", jsonSchema));
        } else {
            body.put("response_format", Map.of("type", "json_object"));
        }

        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new PermanentExtractionException("Failed to serialize LLM request payload", e);
        }
    }

    private static Map<String, Object> buildOutputJsonSchema() {
        Map<String, Object> nullableString = Map.of("type", List.of("string", "null"));

        Map<String, Object> headerProps = new LinkedHashMap<>();
        headerProps.put("quote_number", nullableString);
        headerProps.put("quote_date", nullableString);
        headerProps.put("default_currency", nullableString);

        Map<String, Object> headerSchema = new LinkedHashMap<>();
        headerSchema.put("type", "object");
        headerSchema.put("additionalProperties", false);
        headerSchema.put("properties", headerProps);
        headerSchema.put("required", List.of("quote_number", "quote_date", "default_currency"));

        Map<String, Object> evidenceProps = new LinkedHashMap<>();
        evidenceProps.put("page_no", Map.of("type", "integer"));
        evidenceProps.put("quote", Map.of("type", "string"));

        Map<String, Object> evidenceSchema = new LinkedHashMap<>();
        evidenceSchema.put("type", "object");
        evidenceSchema.put("additionalProperties", false);
        evidenceSchema.put("properties", evidenceProps);
        evidenceSchema.put("required", List.of("page_no", "quote"));

        Map<String, Object> itemProps = new LinkedHashMap<>();
        itemProps.put("line_no", Map.of("type", "integer"));
        itemProps.put("sku", Map.of("type", "string"));
        itemProps.put("item_name", Map.of("type", "string"));
        itemProps.put("quantity", nullableString);
        itemProps.put("unit", Map.of("type", "string"));
        itemProps.put("unit_price", nullableString);
        itemProps.put("currency", Map.of("type", "string"));
        itemProps.put("line_subtotal", nullableString);
        itemProps.put("evidence", evidenceSchema);
        itemProps.put("override_subtotal_mismatch", Map.of("type", "boolean"));
        itemProps.put("override_reason", nullableString);

        Map<String, Object> itemSchema = new LinkedHashMap<>();
        itemSchema.put("type", "object");
        itemSchema.put("additionalProperties", false);
        itemSchema.put("properties", itemProps);
        itemSchema.put("required", List.of(
                "line_no", "sku", "item_name", "quantity", "unit", "unit_price",
                "currency", "line_subtotal", "evidence", "override_subtotal_mismatch", "override_reason"));

        Map<String, Object> rootProps = new LinkedHashMap<>();
        rootProps.put("header", headerSchema);
        rootProps.put("items", Map.of("type", "array", "items", itemSchema));

        Map<String, Object> rootSchema = new LinkedHashMap<>();
        rootSchema.put("type", "object");
        rootSchema.put("additionalProperties", false);
        rootSchema.put("properties", rootProps);
        rootSchema.put("required", List.of("header", "items"));
        return rootSchema;
    }

    static List<String> buildPageChunks(List<ParsedPage> pages) {
        StringBuilder full = new StringBuilder();
        for (ParsedPage page : pages) {
            full.append("=== PAGE ").append(page.pageNo()).append(" ===\n")
                    .append(page.text() == null ? "" : page.text())
                    .append("\n\n");
        }
        if (full.length() <= MAX_PROMPT_CHARS) {
            return List.of(full.toString());
        }

        String page1HeaderContext = extractFirstPageHeaderContext(pages.getFirst());
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < pages.size(); i++) {
            ParsedPage page = pages.get(i);
            String pageBlock = "=== PAGE " + page.pageNo() + " ===\n"
                    + (page.text() == null ? "" : page.text()) + "\n\n";
            if (!current.isEmpty() && current.length() + pageBlock.length() > MAX_PROMPT_CHARS) {
                chunks.add(current.toString());
                current = new StringBuilder();
                if (!page1HeaderContext.isEmpty()) {
                    current.append("=== PAGE 1 HEADER CONTEXT ===\n")
                            .append(page1HeaderContext)
                            .append("\n\n");
                }
            }
            current.append(pageBlock);
        }
        if (!current.isEmpty()) {
            chunks.add(current.toString());
        }
        return chunks;
    }

    private static String extractFirstPageHeaderContext(ParsedPage page1) {
        if (page1 == null || page1.lines() == null || page1.lines().isEmpty()) {
            return "";
        }
        int limit = Math.min(8, page1.lines().size());
        return String.join("\n", page1.lines().subList(0, limit));
    }

    private static String stripMarkdownFence(String content) {
        String trimmed = content.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline > 0) {
                trimmed = trimmed.substring(firstNewline + 1);
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3);
            }
        }
        return trimmed.trim();
    }

    private static String asNullableText(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        return node.get(field).asText();
    }

    private static BigDecimal parseDecimalNullable(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        String text = node.asText("").trim().replace(",", "");
        if (text.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String normalizeCurrencyCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Optional<CurrencyCode> mapped = UnitNormalizer.normalizeCurrency(raw);
        return mapped.map(Enum::name).orElse(raw.trim());
    }

    private static String normalizeBaseUrl(String baseUrl) {
        String trimmed = baseUrl == null ? "https://api.openai.com/v1" : baseUrl.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }
}
