package com.quote.workflow.domain;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class UnitNormalizer {

    private static final Map<String, CanonicalUnit> UNIT_SYNONYMS = buildUnitSynonyms();
    private static final Map<String, CurrencyCode> CURRENCY_SYNONYMS = buildCurrencySynonyms();

    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");
    private static final Pattern HYPHENATED_CODE_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9])[A-Za-z]{1,12}-\\d+[A-Za-z0-9-]*(?![A-Za-z0-9])");
    private static final Pattern ALPHANUMERIC_MODEL_CODE_PATTERN =
            Pattern.compile(
                    "(?<![A-Za-z0-9])(?!USD\\d|CNY\\d|RMB\\d|EUR\\d|HKD\\d|JPY\\d)[A-Za-z]{1,8}\\d+[A-Za-z0-9-]*(?![A-Za-z0-9.])",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMBER_PATTERN = Pattern.compile(
            "(?:(?:[¥￥$€]|US\\$|HK\\$|RMB|CNY|USD|EUR|HKD|JPY)\\s*)?\\(\\s*(?:[¥￥$€]|US\\$|HK\\$|RMB|CNY|USD|EUR|HKD|JPY)?\\s*"
                    + "(?<pnum>(?<!\\d)\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)\\s*(?:元|美元|欧元|港币|日元)?\\s*\\)"
                    + "|(?:(?<![\\dA-Za-z])(?<neg>-)(?:\\s*(?:[¥￥$€]|US\\$|HK\\$|RMB|CNY|USD|EUR|HKD|JPY)\\s*)?)?"
                    + "(?<num>(?<!\\d)\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SLASH_UNIT_PATTERN;
    private static final Pattern PER_ENGLISH_UNIT_PATTERN;
    private static final Pattern AFTER_NUMBER_UNIT_PATTERN;
    private static final Pattern PURE_NUMBER_UNIT_CELL_PATTERN;
    private static final Pattern LABELED_UNIT_PATTERN;

    private static final Pattern HK_DOLLAR = Pattern.compile("HK\\$", Pattern.CASE_INSENSITIVE);
    private static final Pattern HKD_WORD = Pattern.compile("(?<![A-Za-z])HKD(?![A-Za-z])", Pattern.CASE_INSENSITIVE);
    private static final Pattern US_DOLLAR = Pattern.compile("US\\$", Pattern.CASE_INSENSITIVE);
    private static final Pattern USD_WORD = Pattern.compile("(?<![A-Za-z])USD(?![A-Za-z])", Pattern.CASE_INSENSITIVE);
    private static final Pattern EUR_WORD = Pattern.compile("(?<![A-Za-z])EUR(?![A-Za-z])", Pattern.CASE_INSENSITIVE);
    private static final Pattern JPY_WORD = Pattern.compile("(?<![A-Za-z])JPY(?![A-Za-z])", Pattern.CASE_INSENSITIVE);
    private static final Pattern CNY_WORD = Pattern.compile("(?<![A-Za-z])(?:CNY|RMB)(?![A-Za-z])", Pattern.CASE_INSENSITIVE);
    private static final Pattern YUAN_CHAR = Pattern.compile("(?<![美欧日港])元");

    static {
        List<String> chineseUnits = UNIT_SYNONYMS.keySet().stream()
                .filter(UnitNormalizer::containsNonAscii)
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
        List<String> englishUnits = UNIT_SYNONYMS.keySet().stream()
                .filter(s -> !containsNonAscii(s))
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();

        String chineseGroup = chineseUnits.stream().map(Pattern::quote).collect(Collectors.joining("|"));
        String englishGroup = englishUnits.stream().map(Pattern::quote).collect(Collectors.joining("|"));

        // Chinese unit cannot be followed by compound-noun or packaging-spec modifier characters
        // (e.g. 箱式外壳, 12件装, 10片入)
        String unitChoice = "(?:(?<zh>" + chineseGroup + ")(?![式型体盖门壳内外装入])|(?<en>" + englishGroup + ")(?![A-Za-z]))";

        SLASH_UNIT_PATTERN = Pattern.compile("/\\s*" + unitChoice, Pattern.CASE_INSENSITIVE);
        PER_ENGLISH_UNIT_PATTERN = Pattern.compile(
                "(?<![A-Za-z])per\\s+(?<en>" + englishGroup + ")(?![A-Za-z])",
                Pattern.CASE_INSENSITIVE);
        AFTER_NUMBER_UNIT_PATTERN = Pattern.compile(
                "(?<![A-Za-z0-9])(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?\\s*" + unitChoice,
                Pattern.CASE_INSENSITIVE);
        PURE_NUMBER_UNIT_CELL_PATTERN = Pattern.compile(
                "^\\s*(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?\\s*" + unitChoice + "\\s*$",
                Pattern.CASE_INSENSITIVE);
        LABELED_UNIT_PATTERN = Pattern.compile(
                "(?:计价单位|单位|(?<![A-Za-z])uom|(?<![A-Za-z])unit)\\s*[:：]\\s*" + unitChoice,
                Pattern.CASE_INSENSITIVE);
    }

    private UnitNormalizer() {}

    public static String toHalfWidth(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\u3000') {
                sb.append(' ');
            } else if (c == '\uFFE5') {
                sb.append('¥');
            } else if (c == '\u2212') {
                sb.append('-');
            } else if (c >= '\uFF01' && c <= '\uFF5E') {
                sb.append((char) (c - 0xFEE0));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public static String normalizeForEvidenceMatch(String raw) {
        if (raw == null) {
            return "";
        }
        String half = toHalfWidth(raw).replace('|', ' ');
        return WHITESPACE_PATTERN.matcher(half).replaceAll(" ").trim().toLowerCase(Locale.ROOT);
    }

    public static Optional<CanonicalUnit> normalizeUnit(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String key = toHalfWidth(raw).trim().toLowerCase(Locale.ROOT);
        return Optional.ofNullable(UNIT_SYNONYMS.get(key));
    }

    public static Optional<CurrencyCode> normalizeCurrency(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String key = toHalfWidth(raw).trim().toUpperCase(Locale.ROOT);
        return Optional.ofNullable(CURRENCY_SYNONYMS.get(key));
    }

    public static String stripAlphanumericCodes(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String half = toHalfWidth(raw);
        String withoutHyphenCodes = HYPHENATED_CODE_PATTERN.matcher(half).replaceAll(" ");
        return ALPHANUMERIC_MODEL_CODE_PATTERN.matcher(withoutHyphenCodes).replaceAll(" ");
    }

    public static List<BigDecimal> extractNumbersFromEvidence(String quote) {
        if (quote == null || quote.isBlank()) {
            return List.of();
        }
        String cleaned = stripAlphanumericCodes(quote);
        List<BigDecimal> numbers = new ArrayList<>();
        Matcher matcher = NUMBER_PATTERN.matcher(cleaned);
        while (matcher.find()) {
            String parenDigits = matcher.group("pnum");
            if (parenDigits != null) {
                numbers.add(new BigDecimal("-" + parenDigits.replace(",", "")));
                continue;
            }
            String digits = matcher.group("num").replace(",", "");
            boolean negative = matcher.group("neg") != null;
            numbers.add(new BigDecimal(negative ? "-" + digits : digits));
        }
        return numbers;
    }

    public static Set<CanonicalUnit> extractPriceDenominatorUnits(String text) {
        EnumSet<CanonicalUnit> found = EnumSet.noneOf(CanonicalUnit.class);
        if (text == null || text.isBlank()) {
            return found;
        }
        String half = toHalfWidth(text);
        collectMatchedUnits(SLASH_UNIT_PATTERN.matcher(half), found);
        collectMatchedUnits(PER_ENGLISH_UNIT_PATTERN.matcher(half), found);
        return found;
    }

    public static Set<CanonicalUnit> extractUnitsFromEvidence(String quote) {
        EnumSet<CanonicalUnit> authoritative = EnumSet.noneOf(CanonicalUnit.class);
        if (quote == null || quote.isBlank()) {
            return authoritative;
        }
        String half = toHalfWidth(quote);

        // Tier 1 (authoritative billing-unit sources):
        // 1a. Standalone table cells delimited by '|' (e.g. "| 箱 |", "| 台 |", "| PCS |")
        String[] cells = half.split("\\|");
        for (String cell : cells) {
            String trimmed = cell.trim();
            normalizeUnit(trimmed).ifPresent(authoritative::add);
        }

        // 1b. Unit immediately after '/' (e.g. 80.00元/箱, 80/box, 80 / PCS) or "per <unit>"
        collectMatchedUnits(SLASH_UNIT_PATTERN.matcher(half), authoritative);
        collectMatchedUnits(PER_ENGLISH_UNIT_PATTERN.matcher(half), authoritative);

        // 1c. Unit after explicit label like "单位: 箱" or "UOM: PCS"
        collectMatchedUnits(LABELED_UNIT_PATTERN.matcher(half), authoritative);

        if (!authoritative.isEmpty()) {
            return authoritative;
        }

        // Tier 2 (fallback when no dedicated unit column / denominator / label exists):
        // Extract unit glued to quantity (e.g. "10千克", "50米"), avoiding product-name packaging specs like "12件装"
        EnumSet<CanonicalUnit> fallback = EnumSet.noneOf(CanonicalUnit.class);
        if (cells.length > 1) {
            for (String cell : cells) {
                String trimmed = cell.trim();
                collectMatchedUnits(PURE_NUMBER_UNIT_CELL_PATTERN.matcher(trimmed), fallback);
            }
        } else {
            String codeStripped = stripAlphanumericCodes(half);
            collectMatchedUnits(AFTER_NUMBER_UNIT_PATTERN.matcher(codeStripped), fallback);
        }
        return fallback;
    }

    public static Set<CurrencyCode> extractCurrenciesFromEvidence(String quote) {
        return extractCurrenciesFromEvidence(quote, null);
    }

    public static Set<CurrencyCode> extractCurrenciesFromEvidence(String quote, CurrencyCode documentCurrencyHint) {
        EnumSet<CurrencyCode> found = EnumSet.noneOf(CurrencyCode.class);
        if (quote == null || quote.isBlank()) {
            return found;
        }
        String working = toHalfWidth(quote);

        if (HK_DOLLAR.matcher(working).find() || HKD_WORD.matcher(working).find() || working.contains("港币")) {
            found.add(CurrencyCode.HKD);
            working = HK_DOLLAR.matcher(working).replaceAll(" ");
        }
        if (US_DOLLAR.matcher(working).find() || USD_WORD.matcher(working).find() || working.contains("美元")) {
            found.add(CurrencyCode.USD);
            working = US_DOLLAR.matcher(working).replaceAll(" ").replace("美元", " ");
        }
        if (working.indexOf('€') >= 0 || EUR_WORD.matcher(working).find() || working.contains("欧元")) {
            found.add(CurrencyCode.EUR);
            working = working.replace("欧元", " ");
        }
        if (JPY_WORD.matcher(working).find() || working.contains("日元")) {
            found.add(CurrencyCode.JPY);
            working = working.replace("日元", " ");
        }
        if (working.indexOf('$') >= 0) {
            found.add(CurrencyCode.USD);
        }
        if (CNY_WORD.matcher(working).find() || working.contains("人民币") || YUAN_CHAR.matcher(working).find()) {
            found.add(CurrencyCode.CNY);
        }
        if (working.indexOf('¥') >= 0 && !found.contains(CurrencyCode.JPY)) {
            if (documentCurrencyHint == CurrencyCode.JPY && !found.contains(CurrencyCode.CNY)) {
                found.add(CurrencyCode.JPY);
            } else {
                found.add(CurrencyCode.CNY);
            }
        }
        return found;
    }

    private static void collectMatchedUnits(Matcher matcher, Set<CanonicalUnit> target) {
        while (matcher.find()) {
            String token = null;
            try {
                token = matcher.group("zh");
            } catch (IllegalArgumentException ignored) {
                // Pattern does not have group 'zh'
            }
            if (token == null) {
                try {
                    token = matcher.group("en");
                } catch (IllegalArgumentException ignored) {
                    // Pattern does not have group 'en'
                }
            }
            if (token != null) {
                normalizeUnit(token).ifPresent(target::add);
            }
        }
    }

    private static boolean containsNonAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 127) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, CanonicalUnit> buildUnitSynonyms() {
        Map<String, CanonicalUnit> map = new LinkedHashMap<>();
        register(map, CanonicalUnit.BOX, "箱", "box", "boxes", "ctn", "ctns", "carton", "cartons");
        register(map, CanonicalUnit.PACK, "盒", "包", "袋", "pack", "packs", "pkg", "bag", "bags");
        register(map, CanonicalUnit.PIECE,
                "件", "个", "支", "把", "台", "张", "根", "片",
                "pc", "pcs", "piece", "pieces", "ea", "each", "unit", "units");
        register(map, CanonicalUnit.SET, "套", "组", "副", "set", "sets", "kit", "kits");
        register(map, CanonicalUnit.DOZEN, "打", "doz", "dozen");
        register(map, CanonicalUnit.KG, "千克", "公斤", "kg", "kgs", "kilogram", "kilograms");
        register(map, CanonicalUnit.G, "克", "g", "gram", "grams");
        register(map, CanonicalUnit.TON, "吨", "t", "ton", "tons", "mt");
        register(map, CanonicalUnit.METER, "米", "m", "meter", "meters");
        register(map, CanonicalUnit.LITER, "升", "l", "liter", "liters");
        return Map.copyOf(map);
    }

    private static void register(Map<String, CanonicalUnit> map, CanonicalUnit unit, String... synonyms) {
        for (String synonym : synonyms) {
            map.put(synonym.toLowerCase(Locale.ROOT), unit);
        }
    }

    private static Map<String, CurrencyCode> buildCurrencySynonyms() {
        Map<String, CurrencyCode> map = new LinkedHashMap<>();
        for (String s : List.of("¥", "RMB", "CNY", "元", "人民币")) {
            map.put(s, CurrencyCode.CNY);
        }
        for (String s : List.of("$", "US$", "USD", "美元")) {
            map.put(s, CurrencyCode.USD);
        }
        for (String s : List.of("€", "EUR", "欧元")) {
            map.put(s, CurrencyCode.EUR);
        }
        for (String s : List.of("HK$", "HKD", "港币")) {
            map.put(s, CurrencyCode.HKD);
        }
        for (String s : List.of("JPY", "日元")) {
            map.put(s, CurrencyCode.JPY);
        }
        return Map.copyOf(map);
    }
}
