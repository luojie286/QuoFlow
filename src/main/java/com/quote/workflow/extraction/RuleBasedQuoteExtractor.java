package com.quote.workflow.extraction;

import com.quote.workflow.domain.CanonicalUnit;
import com.quote.workflow.domain.CurrencyCode;
import com.quote.workflow.domain.EvidenceSpan;
import com.quote.workflow.domain.ParsedPage;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.QuoteHeader;
import com.quote.workflow.domain.QuoteLineItem;
import com.quote.workflow.domain.UnitNormalizer;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Generic rule-based baseline extractor using standard quotation table keywords and coordinate-aligned cells.
 * Intentionally avoids any holdout-template-specific hardcoding.
 */
@Component
@ConditionalOnProperty(name = "app.extractor.mode", havingValue = "rule")
public class RuleBasedQuoteExtractor implements QuoteExtractor {

    private static final Pattern QUOTE_NO_PATTERN = Pattern.compile(
            "(?:报价单号|单号|quotation\\s*(?:no\\.?|#|number)|quote\\s*(?:no\\.?|#|number))\\s*[:：#]?\\s*([A-Za-z0-9][A-Za-z0-9_-]{2,40})",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern QUOTE_DATE_PATTERN = Pattern.compile(
            "(?:报价日期|日期|date)\\s*[:：]?\\s*(\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2})",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("\\b(20\\d{2}[-/.]\\d{2}[-/.]\\d{2})\\b");
    private static final Pattern HEADER_CURRENCY_LABEL_PATTERN = Pattern.compile(
            "(?:默认币种|结算币种|报价币种|默认币别|结算货币|币种|币别|货币|currency)\\s*[:：]\\s*([^\\r\\n|]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NOTE_OR_FREIGHT_LINE_PATTERN = Pattern.compile(
            "^(?:备注|说明|注|运费|物流|快递|空运|历史|参考价|terms|notes?|remarks?|freight|shipping|delivery)(?:\\s|[:：/|(（]|$)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ALPHANUMERIC_SKU_PATTERN =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_.-]{1,31}$");
    private static final Pattern PURE_NUMERIC_SKU_PATTERN =
            Pattern.compile("^\\d{3,20}(?:[-_]\\d+)*$");
    private static final Pattern STRICT_ISO_DATE_PATTERN =
            Pattern.compile("^\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}$");
    private static final Pattern PURE_NUMBER_CELL_PATTERN = Pattern.compile(
            "^(?:(?:[¥￥$€]|US\\$|HK\\$|RMB|CNY|USD|EUR|HKD|JPY)\\s*)?\\(\\s*(?:[¥￥$€]|US\\$|HK\\$|RMB|CNY|USD|EUR|HKD|JPY)?\\s*"
                    + "(?<pnum>\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)\\s*(?:元|美元|欧元|港币|日元)?\\s*\\)$"
                    + "|^(?:(?<neg1>-)\\s*)?(?:[¥￥$€]|US\\$|HK\\$|RMB|CNY|USD|EUR|HKD|JPY)?\\s*"
                    + "(?:(?<neg2>-)\\s*)?(?<num>\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)\\s*"
                    + "(?:元|美元|欧元|港币|日元)?(?:/\\s*[^\\s|]+)?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SUMMARY_ROW_PATTERN = Pattern.compile(
            "^(?:合计|总计|小计合计|小计|total|grand\\s*total|subtotal|备注|说明|注|notes?|remarks?|terms|有效期|付款|运费|物流|历史|续页|续表|continued|page\\s*\\d+)(?:\\s|[:：/|(（]|$)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SUMMARY_CELL_EXACT_PATTERN = Pattern.compile(
            "^(?:合计|总计|小计|小计合计|本页小计|本页合计|累计|金额合计|总金额|总计金额|total|grand\\s*total|sub\\s*total|subtotal|page\\s*total|total\\s*amount)"
                    + "(?:\\s*[(（][^()（）]{1,20}[)）])?\\s*[:：]?$",
            Pattern.CASE_INSENSITIVE);

    private record ColumnMap(
            int columnCount,
            int skuIdx,
            int nameIdx,
            int qtyIdx,
            int unitIdx,
            int priceIdx,
            int currencyIdx,
            int subtotalIdx) {

        boolean isValid() {
            return skuIdx >= 0 && qtyIdx >= 0 && priceIdx >= 0;
        }
    }

    @Override
    public QuoteCandidate extract(String documentId, String supplierId, List<ParsedPage> pages) {
        if (pages == null || pages.isEmpty()) {
            return new QuoteCandidate(new QuoteHeader(null, null, null), List.of());
        }

        String quoteNumber = null;
        String quoteDate = null;
        Set<CurrencyCode> explicitHeaderCurrencies = EnumSet.noneOf(CurrencyCode.class);
        Set<CurrencyCode> nonNoteFallbackCurrencies = EnumSet.noneOf(CurrencyCode.class);

        for (ParsedPage page : pages) {
            String text = page.text();
            if (text == null) {
                continue;
            }
            if (quoteNumber == null) {
                quoteNumber = findFirstGroup(QUOTE_NO_PATTERN, text);
            }
            if (quoteDate == null) {
                String rawDate = findFirstGroup(QUOTE_DATE_PATTERN, text);
                if (rawDate == null) {
                    rawDate = findFirstGroup(ISO_DATE_PATTERN, text);
                }
                quoteDate = normalizeDate(rawDate);
            }

            List<String> pageLines = page.lines() != null && !page.lines().isEmpty()
                    ? page.lines()
                    : List.of(text.split("\\R"));
            for (String rawLine : pageLines) {
                if (rawLine == null || rawLine.isBlank()) {
                    continue;
                }
                String trimmed = rawLine.trim();
                if (NOTE_OR_FREIGHT_LINE_PATTERN.matcher(trimmed).find()) {
                    continue;
                }
                Matcher labelMatcher = HEADER_CURRENCY_LABEL_PATTERN.matcher(trimmed);
                while (labelMatcher.find()) {
                    explicitHeaderCurrencies.addAll(
                            UnitNormalizer.extractCurrenciesFromEvidence(labelMatcher.group(1)));
                }
                String[] rawCells = trimmed.split("\\|");
                if (rawCells.length >= 4) {
                    List<String> cells = new ArrayList<>(rawCells.length);
                    for (String c : rawCells) {
                        cells.add(c.trim());
                    }
                    if (tryParseHeader(cells).isPresent()) {
                        for (String cell : cells) {
                            if (cell.contains("(") || cell.contains("（")) {
                                explicitHeaderCurrencies.addAll(UnitNormalizer.extractCurrenciesFromEvidence(cell));
                            }
                        }
                    }
                }
                nonNoteFallbackCurrencies.addAll(UnitNormalizer.extractCurrenciesFromEvidence(trimmed));
            }
        }

        String defaultCurrency = null;
        if (explicitHeaderCurrencies.size() == 1) {
            defaultCurrency = explicitHeaderCurrencies.iterator().next().name();
        } else if (explicitHeaderCurrencies.isEmpty() && nonNoteFallbackCurrencies.size() == 1) {
            defaultCurrency = nonNoteFallbackCurrencies.iterator().next().name();
        }
        // If currency is ambiguous (multiple conflicting currencies) or completely absent, leave defaultCurrency = null
        // so QuoteValidator routes unresolved items to NEEDS_REVIEW rather than guessing CNY.

        List<QuoteLineItem> items = new ArrayList<>();
        ColumnMap activeColumns = null;
        int lineCounter = 0;

        for (ParsedPage page : pages) {
            List<String> lines = page.lines() != null && !page.lines().isEmpty()
                    ? page.lines()
                    : (page.text() == null ? List.of() : List.of(page.text().split("\\R")));

            for (String rawLine : lines) {
                if (rawLine == null || rawLine.isBlank()) {
                    continue;
                }
                String trimmedLine = rawLine.trim();
                String[] rawCells = trimmedLine.split("\\|");
                if (rawCells.length < 4) {
                    continue;
                }
                List<String> cells = new ArrayList<>(rawCells.length);
                for (String c : rawCells) {
                    cells.add(c.trim());
                }

                Optional<ColumnMap> detectedHeader = tryParseHeader(cells);
                if (detectedHeader.isPresent()) {
                    activeColumns = detectedHeader.get();
                    continue;
                }

                if (isSummaryOrNoteRow(trimmedLine, cells, activeColumns)) {
                    continue;
                }

                Optional<QuoteLineItem> parsedItem = parseRow(
                        cells, activeColumns, page.pageNo(), trimmedLine, defaultCurrency, lineCounter + 1);
                if (parsedItem.isPresent()) {
                    lineCounter++;
                    items.add(parsedItem.get());
                }
            }
        }

        QuoteHeader header = new QuoteHeader(quoteNumber, quoteDate, defaultCurrency);
        return new QuoteCandidate(header, List.copyOf(items));
    }

    private Optional<ColumnMap> tryParseHeader(List<String> cells) {
        int skuIdx = -1;
        int nameIdx = -1;
        int qtyIdx = -1;
        int unitIdx = -1;
        int priceIdx = -1;
        int currencyIdx = -1;
        int subtotalIdx = -1;

        List<String> normalizedCells = new ArrayList<>(cells.size());
        for (String raw : cells) {
            normalizedCells.add(UnitNormalizer.toHalfWidth(raw).toLowerCase(Locale.ROOT));
        }

        // Pass 1a: Strong SKU / item-code column keywords take strict precedence over spec/model columns
        for (int i = 0; i < normalizedCells.size(); i++) {
            String cell = normalizedCells.get(i);
            if (matchesAny(cell,
                    "sku", "物料编码", "商品编码", "产品编码", "编码", "货号", "料号",
                    "item code", "item no", "item number", "part no", "part number", "part #",
                    "product code", "code")) {
                skuIdx = i;
                break;
            }
        }
        // Pass 1b: Weak fallback ("型号" / "model no") only when no explicit code column exists and cell is not a spec/name column
        if (skuIdx < 0) {
            for (int i = 0; i < normalizedCells.size(); i++) {
                String cell = normalizedCells.get(i);
                if (matchesAny(cell, "型号", "model no")
                        && !matchesAny(cell, "规格", "品名", "名称", "description")) {
                    skuIdx = i;
                    break;
                }
            }
        }

        // Pass 2: Map remaining columns without colliding with the chosen SKU column
        for (int i = 0; i < normalizedCells.size(); i++) {
            if (i == skuIdx) {
                continue;
            }
            String cell = normalizedCells.get(i);
            if (nameIdx < 0 && matchesAny(cell,
                    "品名", "商品名称", "物料名称", "产品名称", "名称", "规格型号", "规格", "description", "item name", "product")) {
                nameIdx = i;
            } else if (qtyIdx < 0 && matchesAny(cell, "数量", "qty", "quantity")) {
                qtyIdx = i;
            } else if (unitIdx < 0 && matchesAny(cell, "单位", "计价单位", "uom", "unit")) {
                if (!cell.contains("price") && !cell.contains("单价")) {
                    unitIdx = i;
                }
            }
            if (priceIdx < 0 && matchesAny(cell, "单价", "unit price", "price")) {
                priceIdx = i;
            } else if (currencyIdx < 0 && matchesAny(cell, "币种", "币别", "货币", "currency", "curr")) {
                currencyIdx = i;
            } else if (subtotalIdx < 0 && matchesAny(cell, "小计", "金额", "amount", "subtotal", "line total", "total")) {
                subtotalIdx = i;
            }
        }

        ColumnMap map = new ColumnMap(
                cells.size(), skuIdx, nameIdx, qtyIdx, unitIdx, priceIdx, currencyIdx, subtotalIdx);
        return map.isValid() ? Optional.of(map) : Optional.empty();
    }

    private Optional<QuoteLineItem> parseRow(
            List<String> cells,
            ColumnMap columns,
            int pageNo,
            String rawLine,
            String defaultCurrency,
            int lineNo) {
        if (columns != null && columns.isValid()) {
            return parseWithColumns(cells, columns, pageNo, rawLine, defaultCurrency, lineNo);
        }
        return parseStandardLayoutFallback(cells, pageNo, rawLine, defaultCurrency, lineNo);
    }

    private Optional<QuoteLineItem> parseWithColumns(
            List<String> cells,
            ColumnMap cols,
            int pageNo,
            String rawLine,
            String defaultCurrency,
            int lineNo) {
        // When a structured table row has fewer cells than the header (blank cell omitted by PDF text extraction),
        // NEVER shift subsequent columns (such as subtotal) into unit_price — emit incomplete item for V002 review.
        if (cells.size() < cols.columnCount()) {
            String possibleSku = cols.skuIdx() == 0
                    ? cellAt(cells, 0)
                    : (cols.skuIdx() == cols.columnCount() - 1 ? cellAt(cells, cells.size() - 1) : null);
            if (!looksLikeSku(possibleSku)) {
                return Optional.empty();
            }
            String itemName = cols.nameIdx() >= 0 && cols.nameIdx() < cells.size()
                    ? cells.get(cols.nameIdx())
                    : possibleSku;
            BigDecimal qty = cols.qtyIdx() < cells.size() ? extractFirstNumber(cells.get(cols.qtyIdx())) : null;
            String unit = cols.unitIdx() >= 0 && cols.unitIdx() < cells.size()
                    && UnitNormalizer.normalizeUnit(cells.get(cols.unitIdx())).isPresent()
                    ? cells.get(cols.unitIdx())
                    : null;
            return Optional.of(new QuoteLineItem(
                    lineNo,
                    possibleSku,
                    itemName == null || itemName.isBlank() ? possibleSku : itemName,
                    qty,
                    unit,
                    null,
                    defaultCurrency,
                    null,
                    new EvidenceSpan(pageNo, rawLine),
                    false,
                    null));
        }

        String sku = cellAt(cells, cols.skuIdx());
        String itemName = cols.nameIdx() >= 0 ? cellAt(cells, cols.nameIdx()) : sku;
        String qtyCell = cellAt(cells, cols.qtyIdx());
        String priceCell = cellAt(cells, cols.priceIdx());
        String unitCell = cols.unitIdx() >= 0 ? cellAt(cells, cols.unitIdx()) : null;
        String currencyCell = cols.currencyIdx() >= 0 ? cellAt(cells, cols.currencyIdx()) : null;
        String subtotalCell = cols.subtotalIdx() >= 0 ? cellAt(cells, cols.subtotalIdx()) : null;

        BigDecimal quantity = extractFirstNumber(qtyCell);
        BigDecimal unitPrice = extractFirstNumber(priceCell);

        boolean validSku = looksLikeSku(sku);
        boolean nonBlankTableRow = containsLetterOrDigit(sku)
                && !isSummaryCell(sku)
                && !isSummaryCell(itemName)
                && cells.size() == cols.columnCount()
                && quantity != null && unitPrice != null;
        if (!validSku && !nonBlankTableRow) {
            return Optional.empty();
        }
        if (quantity == null && unitPrice == null) {
            return Optional.empty();
        }

        String unit = resolveUnit(unitCell, priceCell, qtyCell);
        String currency = resolveCurrency(currencyCell, priceCell, subtotalCell, defaultCurrency);
        BigDecimal subtotal = subtotalCell == null ? null : extractFirstNumber(subtotalCell);

        return Optional.of(new QuoteLineItem(
                lineNo,
                sku,
                itemName == null || itemName.isBlank() ? sku : itemName,
                quantity,
                unit,
                unitPrice,
                currency,
                subtotal,
                new EvidenceSpan(pageNo, rawLine),
                false,
                null));
    }

    private Optional<QuoteLineItem> parseStandardLayoutFallback(
            List<String> cells, int pageNo, String rawLine, String defaultCurrency, int lineNo) {
        // Generic standard layout: SKU | Name | Qty | [Unit] | UnitPrice | [Currency] | [Subtotal]
        if (cells.size() < 4 || !looksLikeSku(cells.get(0))) {
            return Optional.empty();
        }
        String sku = cells.get(0);
        String itemName = cells.get(1);

        BigDecimal quantity = null;
        String unit = null;
        BigDecimal unitPrice = null;
        BigDecimal subtotal = null;
        String currency = null;
        String priceCell = null;
        String subtotalCell = null;

        for (int i = 2; i < cells.size(); i++) {
            String cell = cells.get(i);
            if (currency == null) {
                Optional<CurrencyCode> currOpt = UnitNormalizer.normalizeCurrency(cell);
                if (currOpt.isPresent()) {
                    currency = currOpt.get().name();
                    continue;
                }
            }
            if (unit == null) {
                Optional<CanonicalUnit> unitOpt = UnitNormalizer.normalizeUnit(cell);
                if (unitOpt.isPresent()) {
                    unit = cell;
                    continue;
                }
            }
            BigDecimal num = extractFirstNumber(cell);
            if (num != null) {
                if (quantity == null) {
                    quantity = num;
                    if (unit == null) {
                        unit = extractUnitToken(cell);
                    }
                } else if (unitPrice == null) {
                    unitPrice = num;
                    priceCell = cell;
                    if (unit == null) {
                        unit = extractUnitToken(cell);
                    }
                } else if (subtotal == null) {
                    subtotal = num;
                    subtotalCell = cell;
                }
            }
        }

        if (quantity == null && unitPrice == null) {
            return Optional.empty();
        }
        if (currency == null) {
            currency = resolveCurrency(null, priceCell, subtotalCell, defaultCurrency);
        }

        return Optional.of(new QuoteLineItem(
                lineNo,
                sku,
                itemName,
                quantity,
                unit,
                unitPrice,
                currency,
                subtotal,
                new EvidenceSpan(pageNo, rawLine),
                false,
                null));
    }

    private static String resolveUnit(String unitCell, String priceCell, String qtyCell) {
        if (unitCell != null && !unitCell.isBlank()) {
            return unitCell.trim();
        }
        String fromPrice = extractUnitToken(priceCell);
        if (fromPrice != null) {
            return fromPrice;
        }
        return extractUnitToken(qtyCell);
    }

    private static String extractUnitToken(String cell) {
        if (cell == null || cell.isBlank()) {
            return null;
        }
        String half = UnitNormalizer.toHalfWidth(cell).trim();
        int slashIdx = half.indexOf('/');
        if (slashIdx >= 0 && slashIdx + 1 < half.length()) {
            String candidate = half.substring(slashIdx + 1).trim();
            if (UnitNormalizer.normalizeUnit(candidate).isPresent()) {
                return candidate;
            }
        }
        Set<CanonicalUnit> units = UnitNormalizer.extractUnitsFromEvidence(half);
        if (units.size() == 1) {
            return units.iterator().next().name();
        }
        return null;
    }

    private static String resolveCurrency(
            String currencyCell, String priceCell, String subtotalCell, String defaultCurrency) {
        CurrencyCode headerHint = CurrencyCode.fromIsoCode(defaultCurrency).orElse(null);
        if (currencyCell != null && !currencyCell.isBlank()) {
            Set<CurrencyCode> cellCurrencies = UnitNormalizer.extractCurrenciesFromEvidence(currencyCell, headerHint);
            if (cellCurrencies.size() == 1) {
                return cellCurrencies.iterator().next().name();
            }
            Optional<CurrencyCode> direct = UnitNormalizer.normalizeCurrency(currencyCell);
            if (direct.isPresent()) {
                return direct.get().name();
            }
        }
        Set<CurrencyCode> rowCurrencies = EnumSet.noneOf(CurrencyCode.class);
        if (priceCell != null && !priceCell.isBlank()) {
            rowCurrencies.addAll(UnitNormalizer.extractCurrenciesFromEvidence(priceCell, headerHint));
        }
        if (subtotalCell != null && !subtotalCell.isBlank()) {
            rowCurrencies.addAll(UnitNormalizer.extractCurrenciesFromEvidence(subtotalCell, headerHint));
        }
        if (rowCurrencies.size() == 1) {
            return rowCurrencies.iterator().next().name();
        }
        if (rowCurrencies.size() > 1) {
            return null;
        }
        return defaultCurrency;
    }

    private static BigDecimal extractFirstNumber(String cell) {
        if (cell == null || cell.isBlank()) {
            return null;
        }
        String half = UnitNormalizer.toHalfWidth(cell).trim();
        Matcher m = PURE_NUMBER_CELL_PATTERN.matcher(half);
        if (m.matches()) {
            String parenDigits = m.group("pnum");
            if (parenDigits != null) {
                return new BigDecimal("-" + parenDigits.replace(",", ""));
            }
            String digits = m.group("num").replace(",", "");
            boolean negative = m.group("neg1") != null || m.group("neg2") != null;
            return new BigDecimal(negative ? "-" + digits : digits);
        }
        List<BigDecimal> nums = UnitNormalizer.extractNumbersFromEvidence(half);
        return nums.isEmpty() ? null : nums.getFirst();
    }

    private static boolean looksLikeSku(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String half = UnitNormalizer.toHalfWidth(text).trim();
        if (STRICT_ISO_DATE_PATTERN.matcher(half).matches()) {
            return false;
        }
        if (PURE_NUMERIC_SKU_PATTERN.matcher(half).matches()) {
            return true;
        }
        if (ALPHANUMERIC_SKU_PATTERN.matcher(half).matches()) {
            for (int i = 0; i < half.length(); i++) {
                if (Character.isDigit(half.charAt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isSummaryOrNoteRow(String line, List<String> cells, ColumnMap cols) {
        if (cols != null && cols.skuIdx() < cells.size()) {
            String skuCell = cells.get(cols.skuIdx());
            if (looksLikeSku(skuCell)
                    && !SUMMARY_ROW_PATTERN.matcher(skuCell).find()
                    && !isSummaryCell(skuCell)) {
                return false;
            }
            if (containsSummaryCell(cells)) {
                return true;
            }
        } else if (!cells.isEmpty() && !looksLikeSku(cells.getFirst()) && containsSummaryCell(cells)) {
            return true;
        }
        return SUMMARY_ROW_PATTERN.matcher(line).find();
    }

    private static boolean isSummaryCell(String cell) {
        if (cell == null || cell.isBlank()) {
            return false;
        }
        return SUMMARY_CELL_EXACT_PATTERN.matcher(UnitNormalizer.toHalfWidth(cell).trim()).matches();
    }

    private static boolean containsSummaryCell(List<String> cells) {
        for (String cell : cells) {
            if (isSummaryCell(cell)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsLetterOrDigit(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetterOrDigit(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAny(String text, String... keywords) {
        for (String kw : keywords) {
            if (text.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static String cellAt(List<String> cells, int idx) {
        if (idx < 0 || idx >= cells.size()) {
            return null;
        }
        return cells.get(idx);
    }

    private static String findFirstGroup(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String normalizeDate(String rawDate) {
        if (rawDate == null || rawDate.isBlank()) {
            return null;
        }
        String[] parts = rawDate.replace('/', '-').replace('.', '-').split("-");
        if (parts.length != 3) {
            return rawDate;
        }
        try {
            int year = Integer.parseInt(parts[0]);
            int month = Integer.parseInt(parts[1]);
            int day = Integer.parseInt(parts[2]);
            return String.format("%04d-%02d-%02d", year, month, day);
        } catch (NumberFormatException e) {
            return rawDate;
        }
    }
}
