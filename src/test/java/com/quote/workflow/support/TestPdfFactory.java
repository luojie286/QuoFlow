package com.quote.workflow.support;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

public final class TestPdfFactory {

    public static final String STANDARD_QUOTE_LINE =
            "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00";
    public static final String BAD_SUBTOTAL_QUOTE_LINE =
            "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 850.00";

    private TestPdfFactory() {}

    public static byte[] createStandardChineseQuotePdf(String quoteNumber) throws IOException {
        return createTableQuotePdf(
                "供应商报价单 " + quoteNumber,
                new String[] {"物料编码", "品名规格", "数量", "单位", "单价", "小计"},
                List.<String[]>of(
                        new String[] {"SKU-1001", "不锈钢阀门 DN50", "10", "箱", "80.00元/箱", "800.00"}));
    }

    public static byte[] createSubtotalMismatchChineseQuotePdf(String quoteNumber) throws IOException {
        return createTableQuotePdf(
                "供应商报价单 " + quoteNumber,
                new String[] {"物料编码", "品名规格", "数量", "单位", "单价", "小计"},
                List.<String[]>of(
                        new String[] {"SKU-1001", "不锈钢阀门 DN50", "10", "箱", "80.00元/箱", "850.00"}));
    }

    public static byte[] createTableQuotePdf(String title, String[] headers, List<String[]> rows) throws IOException {
        try (PDDocument doc = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            PDFont font = loadChineseFont(doc);
            float[] xs = new float[] {40, 125, 290, 340, 390, 480};

            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                drawText(cs, font, 14, 40, 780, title);
                drawRow(cs, font, 10, 740, xs, headers);
                float y = 716;
                for (String[] row : rows) {
                    drawRow(cs, font, 10, y, xs, row);
                    y -= 22;
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    public static byte[] createScannedBlankPdf(String markerSeed) throws IOException {
        try (PDDocument doc = new PDDocument();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                // Vector-only rectangle, no text layer (varying coordinates slightly per seed for unique SHA-256)
                float offset = Math.abs(markerSeed.hashCode() % 50);
                cs.addRect(50 + offset, 500, 400, 200);
                cs.stroke();
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    public static PDFont loadChineseFont(PDDocument doc) throws IOException {
        List<String> candidates = List.of(
                "C:\\Windows\\Fonts\\simhei.ttf",
                "C:\\Windows\\Fonts\\STZHONGS.TTF",
                "C:\\Windows\\Fonts\\simfang.ttf",
                "C:\\Windows\\Fonts\\simkai.ttf",
                "/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc",
                "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc");
        for (String path : candidates) {
            File file = new File(path);
            if (Files.isRegularFile(file.toPath()) && path.toLowerCase().endsWith(".ttf")) {
                return PDType0Font.load(doc, file);
            }
        }
        return new PDType1Font(Standard14Fonts.FontName.HELVETICA);
    }

    private static void drawRow(
            PDPageContentStream cs, PDFont font, float fontSize, float y, float[] xs, String[] cells)
            throws IOException {
        for (int i = 0; i < cells.length; i++) {
            drawText(cs, font, fontSize, xs[i], y, cells[i]);
        }
    }

    private static void drawText(
            PDPageContentStream cs, PDFont font, float fontSize, float x, float y, String text)
            throws IOException {
        cs.beginText();
        cs.setFont(font, fontSize);
        cs.newLineAtOffset(x, y);
        cs.showText(text);
        cs.endText();
    }
}
