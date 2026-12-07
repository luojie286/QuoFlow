package com.quote.workflow.unit;

import static org.assertj.core.api.Assertions.assertThat;

import com.quote.workflow.domain.CanonicalUnit;
import com.quote.workflow.domain.CurrencyCode;
import com.quote.workflow.domain.UnitNormalizer;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class UnitNormalizerTest {

    @Test
    void normalizesCanonicalUnitsAndKeepsPackagingGroupsDistinct() {
        assertThat(UnitNormalizer.normalizeUnit("箱")).contains(CanonicalUnit.BOX);
        assertThat(UnitNormalizer.normalizeUnit("CTN")).contains(CanonicalUnit.BOX);
        assertThat(UnitNormalizer.normalizeUnit("Cartons")).contains(CanonicalUnit.BOX);

        assertThat(UnitNormalizer.normalizeUnit("盒")).contains(CanonicalUnit.PACK);
        assertThat(UnitNormalizer.normalizeUnit("包")).contains(CanonicalUnit.PACK);
        assertThat(UnitNormalizer.normalizeUnit("PKG")).contains(CanonicalUnit.PACK);

        assertThat(UnitNormalizer.normalizeUnit("件")).contains(CanonicalUnit.PIECE);
        assertThat(UnitNormalizer.normalizeUnit("台")).contains(CanonicalUnit.PIECE);
        assertThat(UnitNormalizer.normalizeUnit("PCS")).contains(CanonicalUnit.PIECE);

        assertThat(UnitNormalizer.normalizeUnit("套")).contains(CanonicalUnit.SET);
        assertThat(UnitNormalizer.normalizeUnit("kit")).contains(CanonicalUnit.SET);

        assertThat(UnitNormalizer.normalizeUnit("打")).contains(CanonicalUnit.DOZEN);
        assertThat(UnitNormalizer.normalizeUnit("doz")).contains(CanonicalUnit.DOZEN);

        assertThat(UnitNormalizer.normalizeUnit("公斤")).contains(CanonicalUnit.KG);
        assertThat(UnitNormalizer.normalizeUnit("克")).contains(CanonicalUnit.G);
        assertThat(UnitNormalizer.normalizeUnit("吨")).contains(CanonicalUnit.TON);
        assertThat(UnitNormalizer.normalizeUnit("米")).contains(CanonicalUnit.METER);
        assertThat(UnitNormalizer.normalizeUnit("升")).contains(CanonicalUnit.LITER);

        assertThat(UnitNormalizer.normalizeUnit("箱")).isNotEqualTo(UnitNormalizer.normalizeUnit("件"));
        assertThat(UnitNormalizer.normalizeUnit("盒")).isNotEqualTo(UnitNormalizer.normalizeUnit("箱"));
        assertThat(UnitNormalizer.normalizeUnit("未知单位")).isEmpty();
    }

    @Test
    void extractsUnitsFromStructuredPositionsWithoutProductNameInterference() {
        // Product name contains "箱式外壳", actual billing unit is "台"
        Set<CanonicalUnit> shellUnits = UnitNormalizer.extractUnitsFromEvidence(
                "SKU-1009 | 不锈钢箱式外壳 | 5 | 台 | 120.00 | 600.00");
        assertThat(shellUnits).containsExactly(CanonicalUnit.PIECE);

        // English product name contains "Control Box", actual billing unit is "PCS"
        Set<CanonicalUnit> englishUnits = UnitNormalizer.extractUnitsFromEvidence(
                "SKU-2001 | Control Box | 10 | PCS | 25.00 | 250.00");
        assertThat(englishUnits).containsExactly(CanonicalUnit.PIECE);

        // Compact Chinese slash price format
        assertThat(UnitNormalizer.extractUnitsFromEvidence("SKU-1001 | 阀门 | 10 | 80.00元/箱 | 800.00"))
                .containsExactly(CanonicalUnit.BOX);

        // Quantity followed directly by unit, avoiding millimeter false match and preferring KG over G
        assertThat(UnitNormalizer.extractUnitsFromEvidence("管材 50毫米 | 10千克 | 25.00 | 250.00"))
                .containsExactly(CanonicalUnit.KG);

        assertThat(UnitNormalizer.extractUnitsFromEvidence("电缆 50米 | 12.50元/米 | 625.00"))
                .containsExactly(CanonicalUnit.METER);

        assertThat(UnitNormalizer.extractUnitsFromEvidence("单价 USD 15.00 / CTN, Qty 20 cartons"))
                .containsExactly(CanonicalUnit.BOX);

        assertThat(UnitNormalizer.extractUnitsFromEvidence("不锈钢紧固件 单位：打 12.00"))
                .containsExactly(CanonicalUnit.DOZEN);

        // Issue 6: Packaging spec inside product name ("12 件装" / "12件装") must NOT be treated as billing unit
        assertThat(UnitNormalizer.extractUnitsFromEvidence(
                "SKU-1001 | 一次性手套 12 件装 | 10 | 箱 | 80.00元/箱 | 800.00"))
                .containsExactly(CanonicalUnit.BOX);
        assertThat(UnitNormalizer.extractUnitsFromEvidence(
                "SKU-1001 | 一次性手套 12件装 | 10 | 80.00元/箱 | 800.00"))
                .containsExactly(CanonicalUnit.BOX);
        assertThat(UnitNormalizer.extractUnitsFromEvidence(
                "SKU-1001 | 12件装工业胶带 | 10箱 | 80.00 | 800.00"))
                .containsExactly(CanonicalUnit.BOX);
    }

    @Test
    void extractsBigDecimalNumbersStrippingSkuAndModelCodes() {
        List<BigDecimal> numbers = UnitNormalizer.extractNumbersFromEvidence(
                "SKU-1001 | 不锈钢阀门 DN50 PN16 | 10 | 箱 | ¥1,250.50/箱 | 12,505.00");

        assertThat(numbers)
                .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .containsExactly(
                        new BigDecimal("10"),
                        new BigDecimal("1250.50"),
                        new BigDecimal("12505.00"));

        // Currency-prefixed numbers like USD80.00 should NOT be stripped
        List<BigDecimal> currencyGlued = UnitNormalizer.extractNumbersFromEvidence(
                "ITEM-99 | Valve | 5 PCS | USD80.00 | USD400.00");
        assertThat(currencyGlued)
                .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .containsExactly(
                        new BigDecimal("5"),
                        new BigDecimal("80.00"),
                        new BigDecimal("400.00"));

        // Issue 2: Negative amounts must preserve their minus sign without corrupting dates or SKU codes
        List<BigDecimal> negativeAmounts = UnitNormalizer.extractNumbersFromEvidence(
                "SKU-1001 | 阀门 | 10 | 箱 | -80.00 | -800.00");
        assertThat(negativeAmounts)
                .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .containsExactly(
                        new BigDecimal("10"),
                        new BigDecimal("-80.00"),
                        new BigDecimal("-800.00"));

        List<BigDecimal> negativeCurrencyAmounts = UnitNormalizer.extractNumbersFromEvidence(
                "PN-101 | Valve 2026-12-01 | 5 | PCS | -$1,250.50 | ¥-6,252.50");
        assertThat(negativeCurrencyAmounts)
                .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .containsExactly(
                        new BigDecimal("2026"),
                        new BigDecimal("12"),
                        new BigDecimal("1"),
                        new BigDecimal("5"),
                        new BigDecimal("-1250.50"),
                        new BigDecimal("-6252.50"));

        // Accounting parenthesized negative amounts: (800.00), ($1,250.50), full-width （800.00）
        List<BigDecimal> accountingNegatives = UnitNormalizer.extractNumbersFromEvidence(
                "PN-101 | Control Valve (CNY) | 10 | PCS | 80.00 | (800.00) | ($1,250.50) | （50.00）");
        assertThat(accountingNegatives)
                .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .containsExactly(
                        new BigDecimal("10"),
                        new BigDecimal("80.00"),
                        new BigDecimal("-800.00"),
                        new BigDecimal("-1250.50"),
                        new BigDecimal("-50.00"));
    }

    @Test
    void extractsAndNormalizesCurrenciesAccurately() {
        assertThat(UnitNormalizer.normalizeCurrency("¥")).contains(CurrencyCode.CNY);
        assertThat(UnitNormalizer.normalizeCurrency("￥")).contains(CurrencyCode.CNY);
        assertThat(UnitNormalizer.normalizeCurrency("RMB")).contains(CurrencyCode.CNY);
        assertThat(UnitNormalizer.normalizeCurrency("US$")).contains(CurrencyCode.USD);
        assertThat(UnitNormalizer.normalizeCurrency("HK$")).contains(CurrencyCode.HKD);
        assertThat(UnitNormalizer.normalizeCurrency("€")).contains(CurrencyCode.EUR);
        assertThat(UnitNormalizer.normalizeCurrency("日元")).contains(CurrencyCode.JPY);

        assertThat(UnitNormalizer.extractCurrenciesFromEvidence("80.00元/箱"))
                .containsExactly(CurrencyCode.CNY);
        assertThat(UnitNormalizer.extractCurrenciesFromEvidence("HK$ 200.00"))
                .containsExactly(CurrencyCode.HKD);
        assertThat(UnitNormalizer.extractCurrenciesFromEvidence("US$ 50.00 美元"))
                .containsExactly(CurrencyCode.USD);
        assertThat(UnitNormalizer.extractCurrenciesFromEvidence("€120.00 欧元"))
                .containsExactly(CurrencyCode.EUR);
        assertThat(UnitNormalizer.extractCurrenciesFromEvidence("JPY ¥5000"))
                .containsExactly(CurrencyCode.JPY);
        assertThat(UnitNormalizer.extractCurrenciesFromEvidence("￥80", CurrencyCode.JPY))
                .containsExactly(CurrencyCode.JPY);
        assertThat(UnitNormalizer.extractCurrenciesFromEvidence("￥80", null))
                .containsExactly(CurrencyCode.CNY);
        assertThat(UnitNormalizer.extractCurrenciesFromEvidence("RMB ￥80", CurrencyCode.JPY))
                .containsExactly(CurrencyCode.CNY);
        assertThat(UnitNormalizer.extractCurrenciesFromEvidence("SKU-1 | 阀门 | 10 | 箱 | 80.00 | 800.00"))
                .isEmpty();
    }

    @Test
    void normalizesTextForEvidenceMatching() {
        String normalized = UnitNormalizer.normalizeForEvidenceMatch("ＳＫＵ-1001　｜　不锈钢阀门  DN50 | 80.00￥/箱");
        assertThat(normalized).isEqualTo("sku-1001 不锈钢阀门 dn50 80.00¥/箱");
    }
}
