package com.quote.workflow.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.config.JacksonConfig;
import com.quote.workflow.domain.CanonicalUnit;
import com.quote.workflow.domain.ParsedPage;
import com.quote.workflow.domain.QuoteHeader;
import com.quote.workflow.domain.UnitNormalizer;
import com.quote.workflow.eval.EvalModels.DatasetManifest;
import com.quote.workflow.eval.EvalModels.GroundTruthDocument;
import com.quote.workflow.eval.EvalModels.GroundTruthItem;
import com.quote.workflow.eval.EvalModels.ManifestDocument;
import com.quote.workflow.parsing.PdfQuoteParser;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import org.apache.fontbox.ttf.TrueTypeCollection;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;

/**
 * Deterministic generator for 40 multi-template Chinese/bilingual supplier quotation PDFs (24 Dev + 16 Holdout)
 * using Apache PDFBox 3 and real system Chinese TrueType fonts, with immediate PdfQuoteParser readback verification.
 */
public class SyntheticDatasetGenerator {

    public static final long DEFAULT_SEED = 20261207L;
    public static final Path DEFAULT_OUTPUT_DIR = Path.of("eval", "dataset");

    private static final List<String> DEFAULT_FONT_CANDIDATES = List.of(
            "C:\\Windows\\Fonts\\simhei.ttf",
            "C:\\Windows\\Fonts\\msyh.ttc",
            "C:\\Windows\\Fonts\\simsun.ttc",
            "C:\\Windows\\Fonts\\STZHONGS.TTF",
            "C:\\Windows\\Fonts\\simfang.ttf",
            "C:\\Windows\\Fonts\\simkai.ttf",
            "C:\\Windows\\Fonts\\Deng.ttf",
            "/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc",
            "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
            "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc",
            "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc",
            "/usr/share/fonts/truetype/droid/DroidSansFallbackFull.ttf",
            "/System/Library/Fonts/PingFang.ttc",
            "/System/Library/Fonts/STHeiti Medium.ttc");

    private static final List<String> ZH_ITEMS = List.of(
            "不锈钢球阀 DN50",
            "工业压力表 Y-100",
            "高压液压油管 2M",
            "304不锈钢法兰 DN80",
            "精密滚珠轴承 6205",
            "耐磨氟胶密封圈",
            "防爆控制按钮盒",
            "镀锌六角螺栓 M12",
            "铝制散热器型材",
            "硅胶耐高温垫片",
            "电磁换向阀 24V",
            "气动快速接头 G1/4",
            "不锈钢过滤网芯",
            "变频器制动电阻",
            "伺服电机编码器线",
            "铜芯屏蔽控制电缆",
            "工业级限位开关",
            "液压单向节流阀",
            "碳钢焊接弯头 DN40",
            "聚氨酯减震缓冲垫",
            "耐腐蚀磁力泵叶轮",
            "温度传感器 PT100",
            "安全光栅发射器",
            "直流稳压电源模块");

    private static final List<String> EN_ITEMS = List.of(
            "Stainless Ball Valve DN50",
            "Industrial Pressure Gauge",
            "Hydraulic Hose Assembly",
            "Carbon Steel Flange DN80",
            "Precision Bearing 6205",
            "Viton O-Ring Seal Kit",
            "Hex Socket Bolt M12",
            "Pneumatic Quick Coupler",
            "Solenoid Valve 24VDC",
            "PT100 Temp Sensor",
            "Shielded Control Cable",
            "Limit Switch Heavy Duty");

    private static final List<String> CONFUSING_BOX_ITEMS = List.of(
            "不锈钢箱式外壳",
            "铝合金箱式外壳",
            "防爆箱式外壳",
            "防水箱式外壳",
            "防尘箱式外壳组件");

    private static final List<String> SUPPLIER_NAMES = List.of(
            "上海华东精密机电有限公司",
            "苏州恒泰工业设备制造有限公司",
            "深圳博瑞自动化科技有限公司",
            "宁波海川流体控制有限公司",
            "广州鑫达五金配件有限公司",
            "无锡振华液压器材有限公司");

    private static final List<String> ZH_STANDARD_UNITS = List.of("箱", "件", "套", "个", "支", "公斤");
    private static final List<String> EN_UNITS = List.of("PCS", "BOX", "SET", "KG", "CTN", "PACK");
    private static final List<String> MIXED_UNITS = List.of("CTN", "PCS", "PKG", "箱", "套", "件");
    private static final List<String> T07_UNITS = List.of("盒", "打", "套");
    private static final List<String> T09_UNITS = List.of("箱", "件", "套", "PCS", "BOX", "SET");

    private static final String[] STANDARD_PRICES = {
        "18.50", "24.00", "35.80", "48.00", "62.50", "80.00", "95.00",
        "120.00", "156.40", "210.00", "285.50", "340.00", "420.00"
    };

    private static final String[] HIGH_PRICES = {
        "1050.00", "1250.00", "1680.50", "2350.00", "3120.00"
    };

    private static final String[] QUANTITIES = {
        "2", "4", "5", "6", "8", "10", "12", "15", "20", "25", "30", "50"
    };

    private final ObjectMapper objectMapper;
    private final PdfQuoteParser pdfQuoteParser;

    public SyntheticDatasetGenerator() {
        this.objectMapper = JacksonConfig.createObjectMapper();
        this.pdfQuoteParser = new PdfQuoteParser();
    }

    public static void main(String[] args) throws Exception {
        Path outputDir = DEFAULT_OUTPUT_DIR;
        long seed = DEFAULT_SEED;
        Path explicitFontPath = null;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--output-dir" -> outputDir = Path.of(requireArgValue(args, ++i, "--output-dir"));
                case "--seed" -> seed = Long.parseLong(requireArgValue(args, ++i, "--seed"));
                case "--font-path" -> explicitFontPath = Path.of(requireArgValue(args, ++i, "--font-path"));
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }

        SyntheticDatasetGenerator generator = new SyntheticDatasetGenerator();
        DatasetManifest manifest = generator.generateAll(outputDir, seed, explicitFontPath);
        System.out.printf(
                "Generated %d synthetic quotation PDFs (dev=%d, holdout=%d) into %s using font %s%n",
                manifest.totalDocuments(),
                manifest.devCount(),
                manifest.holdoutCount(),
                outputDir.toAbsolutePath().normalize(),
                manifest.fontUsed());
    }

    public DatasetManifest generateAll(Path outputDir, long seed, Path explicitFontPath) throws IOException {
        Path fontPath = resolveChineseFontPath(explicitFontPath);
        Path pdfDir = outputDir.resolve("pdfs");
        Path gtDir = outputDir.resolve("ground_truth");
        Files.createDirectories(pdfDir);
        Files.createDirectories(gtDir);

        Random random = new Random(seed);
        List<ManifestDocument> manifestDocs = new ArrayList<>(40);

        List<TemplateSpec> specs = List.of(
                new TemplateSpec("T01", "dev", "标准中式网格表格 (CNY)"),
                new TemplateSpec("T02", "dev", "英文外贸 Commercial Quotation (USD)"),
                new TemplateSpec("T03", "dev", "紧凑单价格式与千分位逗号 (CNY)"),
                new TemplateSpec("T04", "dev", "无小计列报价单 (CNY)"),
                new TemplateSpec("T05", "dev", "两页跨页续表无重复表头 (CNY)"),
                new TemplateSpec("T06", "dev", "异构列名与中英单位混排 (RMB/¥)"),
                new TemplateSpec("T07", "holdout", "左右分栏单头与横线极简表格 (盒/打/套)"),
                new TemplateSpec("T08", "holdout", "中英双语表头跨页表格与干扰备注段"),
                new TemplateSpec("T09", "holdout", "列顺序打乱多币种报价单 (EUR/HKD)"),
                new TemplateSpec("T10", "holdout", "对抗脏单与易混淆品名模板 (箱式外壳/台)"));

        int devCount = 0;
        int holdoutCount = 0;

        for (TemplateSpec spec : specs) {
            for (int variant = 1; variant <= 4; variant++) {
                String docId = String.format("%s_%02d", spec.templateId(), variant);
                String supplierId = String.format("SUP-%s-%02d", spec.templateId(), variant);

                GroundTruthDocument gt = buildGroundTruth(spec, variant, docId, supplierId, random);
                Path pdfPath = pdfDir.resolve(docId + ".pdf");
                Path gtPath = gtDir.resolve(docId + ".json");

                renderPdf(gt, variant, fontPath, pdfPath, random);
                verifyReadback(gt, pdfPath);

                objectMapper.writerWithDefaultPrettyPrinter().writeValue(gtPath.toFile(), gt);

                manifestDocs.add(new ManifestDocument(
                        gt.docId(),
                        gt.templateId(),
                        gt.split(),
                        gt.supplierId(),
                        "pdfs/" + docId + ".pdf",
                        "ground_truth/" + docId + ".json",
                        gt.expectedPageCount(),
                        gt.items().size(),
                        gt.expectAutoApprove(),
                        gt.dirtyType(),
                        spec.description()));

                if ("dev".equals(spec.split())) {
                    devCount++;
                } else {
                    holdoutCount++;
                }
            }
        }

        DatasetManifest manifest = new DatasetManifest(
                seed,
                Instant.now().toString(),
                fontPath.getFileName().toString(),
                manifestDocs.size(),
                devCount,
                holdoutCount,
                List.copyOf(manifestDocs));

        objectMapper
                .writerWithDefaultPrettyPrinter()
                .writeValue(outputDir.resolve("manifest.json").toFile(), manifest);

        return manifest;
    }

    public static Path resolveChineseFontPath(Path explicitFontPath) {
        if (explicitFontPath != null) {
            if (!Files.isRegularFile(explicitFontPath)) {
                throw new IllegalArgumentException("Specified Chinese font file does not exist: " + explicitFontPath);
            }
            return explicitFontPath;
        }
        for (String candidate : DEFAULT_FONT_CANDIDATES) {
            Path path = Path.of(candidate);
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        throw new IllegalStateException(
                "No system Chinese TrueType font found. Pass --font-path to specify a .ttf/.ttc Chinese font.");
    }

    private GroundTruthDocument buildGroundTruth(
            TemplateSpec spec, int variant, String docId, String supplierId, Random random) {
        String quoteNumber = String.format("QT-2026-%s-%02d", spec.templateId(), variant);
        String quoteDate = String.format("2026-12-%02d", 1 + ((variant * 3 + spec.templateId().charAt(2)) % 25));

        return switch (spec.templateId()) {
            case "T01" -> buildStandardItems(spec, docId, supplierId, quoteNumber, quoteDate,
                    "CNY", 5 + (variant % 3), ZH_ITEMS, ZH_STANDARD_UNITS, true, false, 1, 100, random);
            case "T02" -> buildStandardItems(spec, docId, supplierId, quoteNumber, quoteDate,
                    "USD", 5 + (variant % 3), EN_ITEMS, EN_UNITS, true, false, 1, 200, random);
            case "T03" -> buildStandardItems(spec, docId, supplierId, quoteNumber, quoteDate,
                    "CNY", 5 + (variant % 2), ZH_ITEMS, ZH_STANDARD_UNITS, true, true, 1, 300, random);
            case "T04" -> buildStandardItems(spec, docId, supplierId, quoteNumber, quoteDate,
                    "CNY", 5 + (variant % 3), ZH_ITEMS, ZH_STANDARD_UNITS, false, false, 1, 400, random);
            case "T05" -> buildMultiPageItems(spec, docId, supplierId, quoteNumber, quoteDate,
                    18 + (variant - 1) * 2, 12, 500, random);
            case "T06" -> buildStandardItems(spec, docId, supplierId, quoteNumber, quoteDate,
                    "CNY", 5 + (variant % 3), ZH_ITEMS, MIXED_UNITS, true, false, 1, 600, random);
            case "T07" -> buildStandardItems(spec, docId, supplierId, quoteNumber, quoteDate,
                    "CNY", 5 + (variant % 2), ZH_ITEMS, T07_UNITS, true, false, 1, 700, random);
            case "T08" -> buildMultiPageItems(spec, docId, supplierId, quoteNumber, quoteDate,
                    16 + (variant - 1), 10, 800, random);
            case "T09" -> buildStandardItems(spec, docId, supplierId, quoteNumber, quoteDate,
                    variant <= 2 ? "EUR" : "HKD", 5 + (variant % 2), ZH_ITEMS, T09_UNITS, true, false, 1, 900, random);
            case "T10" -> buildAdversarialT10Items(spec, variant, docId, supplierId, quoteNumber, quoteDate, random);
            default -> throw new IllegalArgumentException("Unsupported template: " + spec.templateId());
        };
    }

    private GroundTruthDocument buildStandardItems(
            TemplateSpec spec,
            String docId,
            String supplierId,
            String quoteNumber,
            String quoteDate,
            String currency,
            int count,
            List<String> namePool,
            List<String> unitPool,
            boolean includeSubtotal,
            boolean forceHighPriceRows,
            int pageCount,
            int skuBase,
            Random random) {
        List<GroundTruthItem> items = new ArrayList<>(count);
        int baseOffset = random.nextInt(namePool.size());
        for (int i = 0; i < count; i++) {
            int lineNo = i + 1;
            String sku = String.format("SKU-%d%02d", skuBase + random.nextInt(80), lineNo);
            String name = namePool.get((baseOffset + i) % namePool.size());
            BigDecimal qty = new BigDecimal(QUANTITIES[random.nextInt(QUANTITIES.length)]);
            String unit = unitPool.get((i + random.nextInt(unitPool.size())) % unitPool.size());
            CanonicalUnit canonical = UnitNormalizer.normalizeUnit(unit).orElseThrow();

            BigDecimal unitPrice;
            if (forceHighPriceRows && i < 2) {
                unitPrice = new BigDecimal(HIGH_PRICES[random.nextInt(HIGH_PRICES.length)]);
            } else {
                unitPrice = new BigDecimal(STANDARD_PRICES[random.nextInt(STANDARD_PRICES.length)]);
            }
            BigDecimal subtotal = includeSubtotal
                    ? qty.multiply(unitPrice).setScale(2, RoundingMode.HALF_UP)
                    : null;

            items.add(new GroundTruthItem(
                    lineNo,
                    1,
                    sku,
                    name,
                    qty,
                    unit,
                    canonical.name(),
                    unitPrice,
                    currency,
                    subtotal,
                    false,
                    false,
                    false));
        }

        return new GroundTruthDocument(
                docId,
                spec.templateId(),
                spec.split(),
                supplierId,
                true,
                null,
                pageCount,
                new QuoteHeader(quoteNumber, quoteDate, currency),
                List.copyOf(items));
    }

    private GroundTruthDocument buildMultiPageItems(
            TemplateSpec spec,
            String docId,
            String supplierId,
            String quoteNumber,
            String quoteDate,
            int totalRows,
            int page1Rows,
            int skuBase,
            Random random) {
        List<GroundTruthItem> items = new ArrayList<>(totalRows);
        for (int i = 0; i < totalRows; i++) {
            int lineNo = i + 1;
            int pageNo = lineNo <= page1Rows ? 1 : 2;
            String sku = String.format("SKU-%d%02d", skuBase + (i / 10), lineNo);
            String name = ZH_ITEMS.get(i % ZH_ITEMS.size());
            BigDecimal qty = new BigDecimal(QUANTITIES[random.nextInt(QUANTITIES.length)]);
            String unit = ZH_STANDARD_UNITS.get(random.nextInt(ZH_STANDARD_UNITS.size()));
            CanonicalUnit canonical = UnitNormalizer.normalizeUnit(unit).orElseThrow();
            BigDecimal unitPrice = new BigDecimal(STANDARD_PRICES[random.nextInt(STANDARD_PRICES.length)]);
            BigDecimal subtotal = qty.multiply(unitPrice).setScale(2, RoundingMode.HALF_UP);

            items.add(new GroundTruthItem(
                    lineNo,
                    pageNo,
                    sku,
                    name,
                    qty,
                    unit,
                    canonical.name(),
                    unitPrice,
                    "CNY",
                    subtotal,
                    false,
                    false,
                    false));
        }

        return new GroundTruthDocument(
                docId,
                spec.templateId(),
                spec.split(),
                supplierId,
                true,
                null,
                2,
                new QuoteHeader(quoteNumber, quoteDate, "CNY"),
                List.copyOf(items));
    }

    private GroundTruthDocument buildAdversarialT10Items(
            TemplateSpec spec,
            int variant,
            String docId,
            String supplierId,
            String quoteNumber,
            String quoteDate,
            Random random) {
        List<GroundTruthItem> items = new ArrayList<>(5);
        String dirtyType;
        boolean expectAutoApprove;

        switch (variant) {
            case 1 -> {
                dirtyType = "SUBTOTAL_MISMATCH";
                expectAutoApprove = false;
            }
            case 2 -> {
                dirtyType = "MISSING_UNIT";
                expectAutoApprove = false;
            }
            case 3 -> {
                dirtyType = "MISSING_UNIT_PRICE";
                expectAutoApprove = false;
            }
            default -> {
                dirtyType = null;
                expectAutoApprove = true;
            }
        }

        for (int i = 0; i < 5; i++) {
            int lineNo = i + 1;
            String sku = String.format("SKU-10%d%02d", variant, lineNo);
            boolean isConfusingBoxRow = (i == 0) || (variant == 4 && i == 2);
            String name = isConfusingBoxRow
                    ? CONFUSING_BOX_ITEMS.get((variant + i) % CONFUSING_BOX_ITEMS.size())
                    : ZH_ITEMS.get((variant * 3 + i) % ZH_ITEMS.size());
            BigDecimal qty = new BigDecimal(QUANTITIES[random.nextInt(QUANTITIES.length)]);
            String unit = isConfusingBoxRow ? "台" : ZH_STANDARD_UNITS.get(random.nextInt(ZH_STANDARD_UNITS.size()));
            String canonical = UnitNormalizer.normalizeUnit(unit).orElseThrow().name();
            BigDecimal unitPrice = new BigDecimal(STANDARD_PRICES[random.nextInt(STANDARD_PRICES.length)]);
            BigDecimal subtotal = qty.multiply(unitPrice).setScale(2, RoundingMode.HALF_UP);

            boolean hasSubtotalMismatch = false;
            boolean missingUnit = false;
            boolean missingUnitPrice = false;

            if (variant == 1 && i == 2) {
                // Supplier printed an arithmetic error in subtotal (off by +50.00)
                subtotal = subtotal.add(new BigDecimal("50.00"));
                hasSubtotalMismatch = true;
            } else if (variant == 2 && i == 2) {
                unit = "";
                canonical = null;
                missingUnit = true;
            } else if (variant == 3 && i == 2) {
                unitPrice = null;
                subtotal = null;
                missingUnitPrice = true;
            }

            items.add(new GroundTruthItem(
                    lineNo,
                    1,
                    sku,
                    name,
                    qty,
                    unit,
                    canonical,
                    unitPrice,
                    "CNY",
                    subtotal,
                    hasSubtotalMismatch,
                    missingUnit,
                    missingUnitPrice));
        }

        return new GroundTruthDocument(
                docId,
                spec.templateId(),
                spec.split(),
                supplierId,
                expectAutoApprove,
                dirtyType,
                1,
                new QuoteHeader(quoteNumber, quoteDate, "CNY"),
                List.copyOf(items));
    }

    private void renderPdf(
            GroundTruthDocument gt, int variant, Path fontPath, Path pdfPath, Random random) throws IOException {
        try (PDDocument doc = new PDDocument();
                LoadedFont loadedFont = loadEmbeddedChineseFont(doc, fontPath)) {
            PDFont font = loadedFont.font();
            switch (gt.templateId()) {
                case "T01" -> renderT01GridChinese(doc, font, gt, variant);
                case "T02" -> renderT02EnglishCommercial(doc, font, gt, variant);
                case "T03" -> renderT03CompactPrice(doc, font, gt, variant);
                case "T04" -> renderT04NoSubtotal(doc, font, gt, variant);
                case "T05" -> renderT05MultiPageContinuation(doc, font, gt, variant);
                case "T06" -> renderT06HeterogeneousColumns(doc, font, gt, variant, random);
                case "T07" -> renderT07SplitHeaderMinimalist(doc, font, gt, variant);
                case "T08" -> renderT08BilingualMultiPageWithDistractors(doc, font, gt, variant);
                case "T09" -> renderT09ScrambledColumnsMultiCurrency(doc, font, gt, variant);
                case "T10" -> renderT10AdversarialDirty(doc, font, gt, variant);
                default -> throw new IllegalArgumentException("Unsupported template: " + gt.templateId());
            }
            doc.save(pdfPath.toFile());
        }
    }

    private void renderT01GridChinese(PDDocument doc, PDFont font, GroundTruthDocument gt, int variant)
            throws IOException {
        PDPage page = new PDPage(PDRectangle.A4);
        doc.addPage(page);
        float[] xs = {40, 125, 315, 370, 420, 495};
        float tableRight = 560;
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            drawText(cs, font, 14, 40, 790, "供应商报价单");
            drawText(cs, font, 9.5f, 40, 768,
                    "供应商：" + SUPPLIER_NAMES.get((variant - 1) % SUPPLIER_NAMES.size())
                            + "    报价单号：" + gt.header().quoteNumber()
                            + "    报价日期：" + gt.header().quoteDate()
                            + "    币种：CNY");

            float headerY = 732;
            float rowHeight = 22;
            drawHorizontalLine(cs, 36, tableRight, headerY + 14);
            drawRow(cs, font, 9.5f, headerY, xs, new String[] {"物料编码", "品名", "数量", "单位", "单价", "小计"});
            drawHorizontalLine(cs, 36, tableRight, headerY - 8);

            float y = headerY - rowHeight;
            for (GroundTruthItem item : gt.items()) {
                drawRow(cs, font, 9.5f, y, xs, new String[] {
                    item.sku(),
                    item.itemName(),
                    item.quantity().toPlainString(),
                    item.unit(),
                    formatPlain(item.unitPrice()),
                    formatPlain(item.lineSubtotal())
                });
                drawHorizontalLine(cs, 36, tableRight, y - 8);
                y -= rowHeight;
            }
            float tableBottom = y + rowHeight - 8;
            float[] gridCols = {36, 120, 310, 365, 415, 490, tableRight};
            for (float gx : gridCols) {
                drawVerticalLine(cs, gx, headerY + 14, tableBottom);
            }

            BigDecimal grandTotal = sumSubtotals(gt.items());
            drawText(cs, font, 9.5f, 40, tableBottom - 22, "合计金额（CNY）：" + formatPlain(grandTotal));
        }
    }

    private void renderT02EnglishCommercial(PDDocument doc, PDFont font, GroundTruthDocument gt, int variant)
            throws IOException {
        PDPage page = new PDPage(PDRectangle.A4);
        doc.addPage(page);
        float[] xs = {40, 120, 325, 375, 425, 495};
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            drawText(cs, font, 14, 40, 790, "COMMERCIAL QUOTATION");
            drawText(cs, font, 9.5f, 40, 768,
                    "Quotation No: " + gt.header().quoteNumber()
                            + "    Date: " + gt.header().quoteDate()
                            + "    Currency: USD");
            drawText(cs, font, 9.0f, 40, 750, "Exporter: Pacific Precision Trading Co., Ltd.");

            float y = 718;
            drawHorizontalLine(cs, 36, 560, y + 14);
            drawRow(cs, font, 9.0f, y, xs, new String[] {"Item Code", "Description", "Qty", "UOM", "Unit Price", "Amount"});
            drawHorizontalLine(cs, 36, 560, y - 8);

            y -= 22;
            for (GroundTruthItem item : gt.items()) {
                drawRow(cs, font, 9.0f, y, xs, new String[] {
                    item.sku(),
                    item.itemName(),
                    item.quantity().toPlainString(),
                    item.unit(),
                    "$" + formatPlain(item.unitPrice()),
                    "$" + formatPlain(item.lineSubtotal())
                });
                y -= 20;
            }
            drawHorizontalLine(cs, 36, 560, y + 12);
            drawText(cs, font, 9.0f, 40, y - 10, "Grand Total (USD): $" + formatWithCommas(sumSubtotals(gt.items())));
        }
    }

    private void renderT03CompactPrice(PDDocument doc, PDFont font, GroundTruthDocument gt, int variant)
            throws IOException {
        PDPage page = new PDPage(PDRectangle.A4);
        doc.addPage(page);
        float[] xs = {40, 125, 320, 380, 485};
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            drawText(cs, font, 14, 40, 790, "产品报价清单（紧凑格式）");
            drawText(cs, font, 9.5f, 40, 768,
                    "报价单号：" + gt.header().quoteNumber()
                            + "    日期：" + gt.header().quoteDate()
                            + "    结算币种：人民币");

            float y = 732;
            drawHorizontalLine(cs, 36, 560, y + 14);
            drawRow(cs, font, 9.5f, y, xs, new String[] {"物料编码", "品名规格", "数量", "单价", "小计"});
            drawHorizontalLine(cs, 36, 560, y - 8);

            y -= 22;
            for (GroundTruthItem item : gt.items()) {
                String compactPrice = formatWithCommas(item.unitPrice()) + "元/" + item.unit();
                String formattedSub = formatWithCommas(item.lineSubtotal());
                drawRow(cs, font, 9.5f, y, xs, new String[] {
                    item.sku(),
                    item.itemName(),
                    item.quantity().toPlainString(),
                    compactPrice,
                    formattedSub
                });
                y -= 22;
            }
            drawHorizontalLine(cs, 36, 560, y + 12);
            drawText(cs, font, 9.0f, 40, y - 12, "总计：¥" + formatWithCommas(sumSubtotals(gt.items())));
        }
    }

    private void renderT04NoSubtotal(PDDocument doc, PDFont font, GroundTruthDocument gt, int variant)
            throws IOException {
        PDPage page = new PDPage(PDRectangle.A4);
        doc.addPage(page);
        float[] xs = {40, 130, 345, 405, 470};
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            drawText(cs, font, 14, 40, 790, "单价确认报价表");
            drawText(cs, font, 9.5f, 40, 768,
                    "报价单号：" + gt.header().quoteNumber()
                            + "    报价日期：" + gt.header().quoteDate()
                            + "    币种：CNY");

            float y = 732;
            drawHorizontalLine(cs, 36, 555, y + 14);
            drawRow(cs, font, 9.5f, y, xs, new String[] {"物料编码", "商品名称", "数量", "计价单位", "单价(CNY)"});
            drawHorizontalLine(cs, 36, 555, y - 8);

            y -= 22;
            for (GroundTruthItem item : gt.items()) {
                drawRow(cs, font, 9.5f, y, xs, new String[] {
                    item.sku(),
                    item.itemName(),
                    item.quantity().toPlainString(),
                    item.unit(),
                    formatPlain(item.unitPrice())
                });
                y -= 22;
            }
            drawHorizontalLine(cs, 36, 555, y + 12);
            drawText(cs, font, 9.0f, 40, y - 12, "注：本报价单仅列示核定单价，未列示行小计金额。");
        }
    }

    private void renderT05MultiPageContinuation(PDDocument doc, PDFont font, GroundTruthDocument gt, int variant)
            throws IOException {
        float[] xs = {40, 125, 315, 370, 420, 495};

        PDPage page1 = new PDPage(PDRectangle.A4);
        doc.addPage(page1);
        try (PDPageContentStream cs = new PDPageContentStream(doc, page1)) {
            drawText(cs, font, 14, 40, 790, "批量采购年度报价单");
            drawText(cs, font, 9.5f, 40, 768,
                    "报价单号：" + gt.header().quoteNumber()
                            + "    报价日期：" + gt.header().quoteDate()
                            + "    币种：CNY    第 1 页 / 共 2 页");

            float y = 732;
            drawHorizontalLine(cs, 36, 560, y + 14);
            drawRow(cs, font, 9.5f, y, xs, new String[] {"物料编码", "品名规格", "数量", "单位", "单价", "小计"});
            drawHorizontalLine(cs, 36, 560, y - 8);

            y -= 24;
            for (GroundTruthItem item : gt.items()) {
                if (item.pageNo() != 1) {
                    continue;
                }
                drawRow(cs, font, 9.5f, y, xs, new String[] {
                    item.sku(),
                    item.itemName(),
                    item.quantity().toPlainString(),
                    item.unit(),
                    formatPlain(item.unitPrice()),
                    formatPlain(item.lineSubtotal())
                });
                y -= 26;
            }
            drawHorizontalLine(cs, 36, 560, y + 14);
        }

        // Page 2: continuation rows WITHOUT repeating header
        PDPage page2 = new PDPage(PDRectangle.A4);
        doc.addPage(page2);
        try (PDPageContentStream cs = new PDPageContentStream(doc, page2)) {
            drawText(cs, font, 9.0f, 40, 795, gt.header().quoteNumber() + "（续表 - 第 2 页 / 共 2 页）");
            float y = 760;
            for (GroundTruthItem item : gt.items()) {
                if (item.pageNo() != 2) {
                    continue;
                }
                drawRow(cs, font, 9.5f, y, xs, new String[] {
                    item.sku(),
                    item.itemName(),
                    item.quantity().toPlainString(),
                    item.unit(),
                    formatPlain(item.unitPrice()),
                    formatPlain(item.lineSubtotal())
                });
                y -= 26;
            }
            drawHorizontalLine(cs, 36, 560, y + 14);
            drawText(cs, font, 9.5f, 40, y - 12, "合计金额（CNY）：" + formatWithCommas(sumSubtotals(gt.items())));
        }
    }

    private void renderT06HeterogeneousColumns(
            PDDocument doc, PDFont font, GroundTruthDocument gt, int variant, Random random) throws IOException {
        PDPage page = new PDPage(PDRectangle.A4);
        doc.addPage(page);
        float[] xs = {38, 115, 290, 345, 395, 462, 505};
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            drawText(cs, font, 14, 40, 790, "物料询比价回复单");
            drawText(cs, font, 9.5f, 40, 768,
                    "单号：" + gt.header().quoteNumber()
                            + "    日期：" + gt.header().quoteDate()
                            + "    默认币别：RMB");

            float y = 732;
            drawHorizontalLine(cs, 34, 565, y + 14);
            drawRow(cs, font, 9.0f, y, xs, new String[] {"货号", "物料名称", "采购数量", "计价单位", "未税单价", "币别", "金额"});
            drawHorizontalLine(cs, 34, 565, y - 8);

            y -= 22;
            for (int i = 0; i < gt.items().size(); i++) {
                GroundTruthItem item = gt.items().get(i);
                boolean useYuanSymbol = (i + variant) % 2 == 0;
                String priceDisplay = useYuanSymbol ? "¥" + formatPlain(item.unitPrice()) : formatPlain(item.unitPrice());
                String currDisplay = useYuanSymbol ? "¥" : "RMB";
                drawRow(cs, font, 9.0f, y, xs, new String[] {
                    item.sku(),
                    item.itemName(),
                    item.quantity().toPlainString(),
                    item.unit(),
                    priceDisplay,
                    currDisplay,
                    formatPlain(item.lineSubtotal())
                });
                y -= 22;
            }
            drawHorizontalLine(cs, 34, 565, y + 12);
            drawText(cs, font, 9.0f, 40, y - 12, "总计 RMB " + formatWithCommas(sumSubtotals(gt.items())));
        }
    }

    private void renderT07SplitHeaderMinimalist(PDDocument doc, PDFont font, GroundTruthDocument gt, int variant)
            throws IOException {
        PDPage page = new PDPage(PDRectangle.A4);
        doc.addPage(page);
        float[] xs = {40, 125, 315, 370, 420, 495};
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            drawText(cs, font, 14, 40, 792, "合作供应商正式报价单");

            // Left-right split header block
            drawText(cs, font, 9.0f, 40, 766, "供应商：" + SUPPLIER_NAMES.get((variant + 1) % SUPPLIER_NAMES.size()));
            drawText(cs, font, 9.0f, 345, 766, "报价单号：" + gt.header().quoteNumber());

            drawText(cs, font, 9.0f, 40, 750, "联系人：李工（华东大区）");
            drawText(cs, font, 9.0f, 345, 750, "报价日期：" + gt.header().quoteDate());

            drawText(cs, font, 9.0f, 40, 734, "联系电话：021-609020" + variant);
            drawText(cs, font, 9.0f, 345, 734, "结算币种：人民币 (CNY)");

            // Minimalist horizontal-lines-only table
            float y = 702;
            drawHorizontalLine(cs, 36, 560, y + 14);
            drawRow(cs, font, 9.5f, y, xs, new String[] {"物料编码", "产品名称", "数量", "单位", "单价", "小计"});
            drawHorizontalLine(cs, 36, 560, y - 8);

            y -= 24;
            for (GroundTruthItem item : gt.items()) {
                drawRow(cs, font, 9.5f, y, xs, new String[] {
                    item.sku(),
                    item.itemName(),
                    item.quantity().toPlainString(),
                    item.unit(),
                    formatPlain(item.unitPrice()),
                    formatPlain(item.lineSubtotal())
                });
                drawHorizontalLine(cs, 36, 560, y - 8);
                y -= 24;
            }

            drawText(cs, font, 9.5f, 40, y - 10, "合计（人民币）：" + formatPlain(sumSubtotals(gt.items())) + "元");
        }
    }

    private void renderT08BilingualMultiPageWithDistractors(
            PDDocument doc, PDFont font, GroundTruthDocument gt, int variant) throws IOException {
        float[] xs = {36, 120, 305, 360, 415, 490};

        PDPage page1 = new PDPage(PDRectangle.A4);
        doc.addPage(page1);
        try (PDPageContentStream cs = new PDPageContentStream(doc, page1)) {
            drawText(cs, font, 13.5f, 36, 795, "供应商双语报价单 / Bilingual Quotation");
            drawText(cs, font, 9.0f, 36, 774,
                    "Quotation No: " + gt.header().quoteNumber()
                            + "    Date: " + gt.header().quoteDate()
                            + "    Currency: CNY");

            // Distractor note above table with historical prices and freight fee
            drawText(cs, font, 8.5f, 36, 754,
                    "备注说明：2025年历史参考价为 65.00元/箱 或 120.00元/套，仅供参考不计入本次报价。");
            drawText(cs, font, 8.5f, 36, 740,
                    "运费条款：订单满 5,000.00 元包邮，不足另收物流运费 150.00 元/单。");

            float y = 710;
            drawHorizontalLine(cs, 34, 562, y + 13);
            drawRow(cs, font, 8.5f, y, xs, new String[] {
                "料号/Part No", "品名/Description", "数量/Qty", "单位/Unit", "单价/Price", "金额/Amount"
            });
            drawHorizontalLine(cs, 34, 562, y - 7);

            y -= 24;
            for (GroundTruthItem item : gt.items()) {
                if (item.pageNo() != 1) {
                    continue;
                }
                drawRow(cs, font, 9.0f, y, xs, new String[] {
                    item.sku(),
                    item.itemName(),
                    item.quantity().toPlainString(),
                    item.unit(),
                    formatPlain(item.unitPrice()),
                    formatPlain(item.lineSubtotal())
                });
                y -= 26;
            }
            drawHorizontalLine(cs, 34, 562, y + 14);
            drawText(cs, font, 8.5f, 36, y - 10, "Page 1 of 2 - Continued on next page");
        }

        PDPage page2 = new PDPage(PDRectangle.A4);
        doc.addPage(page2);
        try (PDPageContentStream cs = new PDPageContentStream(doc, page2)) {
            drawText(cs, font, 9.0f, 36, 795, "Continued / 续页 - " + gt.header().quoteNumber() + " (Page 2 of 2)");
            float y = 762;
            for (GroundTruthItem item : gt.items()) {
                if (item.pageNo() != 2) {
                    continue;
                }
                drawRow(cs, font, 9.0f, y, xs, new String[] {
                    item.sku(),
                    item.itemName(),
                    item.quantity().toPlainString(),
                    item.unit(),
                    formatPlain(item.unitPrice()),
                    formatPlain(item.lineSubtotal())
                });
                y -= 26;
            }
            drawHorizontalLine(cs, 34, 562, y + 14);
            drawText(cs, font, 9.0f, 36, y - 10, "Grand Total / 总计 (CNY): " + formatWithCommas(sumSubtotals(gt.items())));
            drawText(cs, font, 8.5f, 36, y - 28,
                    "历史价格备忘：上季度均价 78.00元/件；加急空运附加费 300.00 元，请勿误作商品行录入。");
        }
    }

    private void renderT09ScrambledColumnsMultiCurrency(
            PDDocument doc, PDFont font, GroundTruthDocument gt, int variant) throws IOException {
        PDPage page = new PDPage(PDRectangle.A4);
        doc.addPage(page);
        // Scrambled column order: Item Name | Unit Price | Unit | Quantity | Subtotal | SKU
        float[] xs = {38, 225, 305, 355, 410, 490};
        String currency = gt.header().defaultCurrency();
        String symbol = "EUR".equals(currency) ? "€" : "HK$";

        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            drawText(cs, font, 14, 38, 790, "外币专项报价单 (" + currency + ")");
            drawText(cs, font, 9.5f, 38, 768,
                    "报价单号：" + gt.header().quoteNumber()
                            + "    报价日期：" + gt.header().quoteDate()
                            + "    币种：" + currency);

            float y = 732;
            drawHorizontalLine(cs, 34, 564, y + 14);
            drawRow(cs, font, 9.0f, y, xs, new String[] {"商品名称", "单价", "单位", "数量", "小计", "物料编码"});
            drawHorizontalLine(cs, 34, 564, y - 8);

            y -= 22;
            for (GroundTruthItem item : gt.items()) {
                drawRow(cs, font, 9.0f, y, xs, new String[] {
                    item.itemName(),
                    symbol + formatPlain(item.unitPrice()),
                    item.unit(),
                    item.quantity().toPlainString(),
                    symbol + formatPlain(item.lineSubtotal()),
                    item.sku()
                });
                y -= 22;
            }
            drawHorizontalLine(cs, 34, 564, y + 12);
            drawText(cs, font, 9.0f, 38, y - 12,
                    "Total Amount (" + currency + "): " + symbol + formatWithCommas(sumSubtotals(gt.items())));
        }
    }

    private void renderT10AdversarialDirty(PDDocument doc, PDFont font, GroundTruthDocument gt, int variant)
            throws IOException {
        PDPage page = new PDPage(PDRectangle.A4);
        doc.addPage(page);
        float[] xs = {40, 125, 315, 370, 420, 495};
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            drawText(cs, font, 14, 40, 790, "供应商报价单（专机配件）");
            drawText(cs, font, 9.5f, 40, 768,
                    "报价单号：" + gt.header().quoteNumber()
                            + "    报价日期：" + gt.header().quoteDate()
                            + "    币种：CNY");

            float y = 732;
            drawHorizontalLine(cs, 36, 560, y + 14);
            drawRow(cs, font, 9.5f, y, xs, new String[] {"物料编码", "品名规格", "数量", "单位", "单价", "小计"});
            drawHorizontalLine(cs, 36, 560, y - 8);

            y -= 22;
            for (GroundTruthItem item : gt.items()) {
                String unitDisplay = item.missingUnit() ? "-" : item.unit();
                String priceDisplay = item.missingUnitPrice() ? "待定" : formatPlain(item.unitPrice());
                String subtotalDisplay = item.missingUnitPrice()
                        ? "待定"
                        : formatPlain(item.lineSubtotal());

                drawRow(cs, font, 9.5f, y, xs, new String[] {
                    item.sku(),
                    item.itemName(),
                    item.quantity().toPlainString(),
                    unitDisplay,
                    priceDisplay,
                    subtotalDisplay
                });
                y -= 22;
            }
            drawHorizontalLine(cs, 36, 560, y + 12);
            drawText(cs, font, 9.0f, 40, y - 12, "说明：外壳类产品均按实际计价单位列示，请财务复核明细。");
        }
    }

    private void verifyReadback(GroundTruthDocument gt, Path pdfPath) {
        PdfQuoteParser.ParseResult parsed = pdfQuoteParser.parse(pdfPath);
        if (!parsed.hasTextLayer()) {
            throw new IllegalStateException("Readback failed (no text layer) for " + gt.docId());
        }
        if (parsed.pageCount() != gt.expectedPageCount()) {
            throw new IllegalStateException("Readback page count mismatch for " + gt.docId()
                    + ": expected=" + gt.expectedPageCount() + ", actual=" + parsed.pageCount());
        }

        StringBuilder allText = new StringBuilder();
        for (ParsedPage page : parsed.pages()) {
            if (page.text().indexOf('\uFFFD') >= 0) {
                throw new IllegalStateException("Readback mojibake (U+FFFD) detected in " + gt.docId());
            }
            allText.append(page.text()).append('\n');
        }
        String combinedNormalized = UnitNormalizer.normalizeForEvidenceMatch(allText.toString());
        if (!combinedNormalized.contains(UnitNormalizer.normalizeForEvidenceMatch(gt.header().quoteNumber()))) {
            throw new IllegalStateException("Quote number missing in readback for " + gt.docId());
        }

        for (GroundTruthItem item : gt.items()) {
            ParsedPage page = parsed.pages().get(item.pageNo() - 1);
            String normalizedPage = UnitNormalizer.normalizeForEvidenceMatch(page.text());
            if (!normalizedPage.contains(UnitNormalizer.normalizeForEvidenceMatch(item.sku()))) {
                throw new IllegalStateException("SKU " + item.sku() + " missing on page " + item.pageNo()
                        + " of " + gt.docId());
            }
            if (!normalizedPage.contains(UnitNormalizer.normalizeForEvidenceMatch(item.itemName()))) {
                throw new IllegalStateException("Item name '" + item.itemName() + "' missing/corrupted on page "
                        + item.pageNo() + " of " + gt.docId());
            }
            if (!item.missingUnit() && !normalizedPage.contains(UnitNormalizer.normalizeForEvidenceMatch(item.unit()))) {
                throw new IllegalStateException("Unit '" + item.unit() + "' missing on page " + item.pageNo()
                        + " of " + gt.docId());
            }
            if (!item.missingUnitPrice()) {
                List<BigDecimal> pageNumbers = UnitNormalizer.extractNumbersFromEvidence(page.text());
                boolean priceFound = pageNumbers.stream().anyMatch(n -> n.compareTo(item.unitPrice()) == 0);
                if (!priceFound) {
                    throw new IllegalStateException("Unit price " + item.unitPrice() + " missing on page "
                            + item.pageNo() + " of " + gt.docId());
                }
            }
        }
    }

    private static LoadedFont loadEmbeddedChineseFont(PDDocument doc, Path fontPath) throws IOException {
        File file = fontPath.toFile();
        String lower = fontPath.getFileName().toString().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".ttc")) {
            TrueTypeCollection ttc = new TrueTypeCollection(file);
            List<TrueTypeFont> fonts = new ArrayList<>();
            ttc.processAllFonts(fonts::add);
            if (fonts.isEmpty()) {
                ttc.close();
                throw new IOException("No TrueTypeFont found inside TTC: " + fontPath);
            }
            PDType0Font loaded = PDType0Font.load(doc, fonts.getFirst(), true);
            return new LoadedFont(loaded, ttc);
        }
        PDType0Font loaded = PDType0Font.load(doc, file);
        return new LoadedFont(loaded, null);
    }

    private static void drawRow(
            PDPageContentStream cs, PDFont font, float fontSize, float y, float[] xs, String[] cells)
            throws IOException {
        for (int i = 0; i < cells.length; i++) {
            if (cells[i] != null && !cells[i].isEmpty()) {
                drawText(cs, font, fontSize, xs[i], y, cells[i]);
            }
        }
    }

    private static void drawText(
            PDPageContentStream cs, PDFont font, float fontSize, float x, float y, String text)
            throws IOException {
        String renderable = normalizeForFont(font, text);
        cs.beginText();
        cs.setFont(font, fontSize);
        cs.newLineAtOffset(x, y);
        cs.showText(renderable);
        cs.endText();
    }

    private static String normalizeForFont(PDFont font, String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (canEncodeChar(font, c)) {
                sb.append(c);
            } else if (c == '\u00A5' && canEncodeChar(font, '\uFFE5')) {
                sb.append('\uFFE5');
            } else if (c == '\uFFE5' && canEncodeChar(font, '\u00A5')) {
                sb.append('\u00A5');
            } else if (c == '\u20AC') {
                sb.append("EUR ");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean canEncodeChar(PDFont font, char c) {
        try {
            font.encode(String.valueOf(c));
            return true;
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
    }

    private static void drawHorizontalLine(PDPageContentStream cs, float x1, float x2, float y) throws IOException {
        cs.setLineWidth(0.5f);
        cs.moveTo(x1, y);
        cs.lineTo(x2, y);
        cs.stroke();
    }

    private static void drawVerticalLine(PDPageContentStream cs, float x, float y1, float y2) throws IOException {
        cs.setLineWidth(0.5f);
        cs.moveTo(x, y1);
        cs.lineTo(x, y2);
        cs.stroke();
    }

    private static BigDecimal sumSubtotals(List<GroundTruthItem> items) {
        BigDecimal total = BigDecimal.ZERO;
        for (GroundTruthItem item : items) {
            if (item.lineSubtotal() != null) {
                total = total.add(item.lineSubtotal());
            }
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    private static String formatPlain(BigDecimal value) {
        return value == null ? "" : value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String formatWithCommas(BigDecimal value) {
        if (value == null) {
            return "";
        }
        DecimalFormatSymbols symbols = DecimalFormatSymbols.getInstance(Locale.US);
        DecimalFormat df = new DecimalFormat("#,##0.00", symbols);
        df.setRoundingMode(RoundingMode.HALF_UP);
        return df.format(value.setScale(2, RoundingMode.HALF_UP));
    }

    private static String requireArgValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for argument " + flag);
        }
        return args[index];
    }

    private record TemplateSpec(String templateId, String split, String description) {}

    private record LoadedFont(PDFont font, Closeable extraResource) implements Closeable {
        @Override
        public void close() throws IOException {
            if (extraResource != null) {
                extraResource.close();
            }
        }
    }
}
