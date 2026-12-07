package com.quote.workflow.unit;

import static org.assertj.core.api.Assertions.assertThat;

import com.quote.workflow.parsing.PdfQuoteParser;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PdfQuoteParserTest {

    private final PdfQuoteParser parser = new PdfQuoteParser();

    @TempDir
    Path tempDir;

    @Test
    void extractsChineseSinglePageTablePreservingColumnOrderAndSeparators() throws Exception {
        Path pdfPath = tempDir.resolve("chinese_quote.pdf");
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            PDFont font = loadChineseFont(doc);

            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                drawText(cs, font, 14, 50, 780, "供应商报价单 Q-2026-088");
                drawRow(cs, font, 10, 740,
                        new float[] {50, 130, 290, 340, 390, 470},
                        new String[] {"物料编码", "品名规格", "数量", "单位", "单价", "小计"});
                drawRow(cs, font, 10, 718,
                        new float[] {50, 130, 290, 340, 390, 470},
                        new String[] {"SKU-1001", "不锈钢阀门 DN50", "10", "箱", "80.00元/箱", "800.00"});
                drawRow(cs, font, 10, 696,
                        new float[] {50, 130, 290, 340, 390, 470},
                        new String[] {"SKU-1002", "不锈钢箱式外壳", "5", "台", "1,250.00", "6,250.00"});
            }
            doc.save(pdfPath.toFile());
        }

        PdfQuoteParser.ParseResult result = parser.parse(pdfPath);
        assertThat(result.hasTextLayer()).isTrue();
        assertThat(result.pageCount()).isEqualTo(1);
        assertThat(result.pages()).hasSize(1);

        String pageText = result.pages().getFirst().text();
        assertThat(pageText).contains("供应商报价单");
        assertThat(pageText).contains("SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00");
        assertThat(pageText).contains("SKU-1002 | 不锈钢箱式外壳 | 5 | 台 | 1,250.00 | 6,250.00");
    }

    @Test
    void extractsMultiPageContinuationTableWithAccuratePageNumbers() throws Exception {
        Path pdfPath = tempDir.resolve("multipage_quote.pdf");
        try (PDDocument doc = new PDDocument()) {
            PDFont font = loadChineseFont(doc);

            PDPage page1 = new PDPage(PDRectangle.A4);
            doc.addPage(page1);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page1)) {
                drawText(cs, font, 12, 50, 780, "Commercial Quotation Q-MP-01");
                drawRow(cs, font, 10, 740,
                        new float[] {50, 140, 300, 350, 410, 480},
                        new String[] {"SKU-2001", "工业球阀", "20", "件", "45.50", "910.00"});
            }

            PDPage page2 = new PDPage(PDRectangle.A4);
            doc.addPage(page2);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page2)) {
                // Page 2 continuation without header
                drawRow(cs, font, 10, 760,
                        new float[] {50, 140, 300, 350, 410, 480},
                        new String[] {"SKU-2002", "高压密封圈", "100", "套", "12.00", "1,200.00"});
            }

            doc.save(pdfPath.toFile());
        }

        PdfQuoteParser.ParseResult result = parser.parse(pdfPath);
        assertThat(result.hasTextLayer()).isTrue();
        assertThat(result.pageCount()).isEqualTo(2);
        assertThat(result.pages()).hasSize(2);
        assertThat(result.pages().get(0).pageNo()).isEqualTo(1);
        assertThat(result.pages().get(0).text()).contains("SKU-2001 | 工业球阀 | 20 | 件 | 45.50 | 910.00");
        assertThat(result.pages().get(1).pageNo()).isEqualTo(2);
        assertThat(result.pages().get(1).text()).contains("SKU-2002 | 高压密封圈 | 100 | 套 | 12.00 | 1,200.00");
    }

    @Test
    void detectsScannedOrBlankPdfWithoutTextLayer() throws Exception {
        Path pdfPath = tempDir.resolve("scanned_blank.pdf");
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                // Vector box only, no text layer (simulating scanned image-only PDF)
                cs.addRect(50, 500, 400, 200);
                cs.stroke();
            }
            doc.save(pdfPath.toFile());
        }

        PdfQuoteParser.ParseResult result = parser.parse(pdfPath);
        assertThat(result.hasTextLayer()).isFalse();
        assertThat(result.pageCount()).isEqualTo(1);
        assertThat(result.nonWhitespaceCharCount()).isLessThan(PdfQuoteParser.MIN_NON_WHITESPACE_CHARS);
    }

    @Test
    void handlesCorruptPdfGracefully() {
        byte[] garbage = "%PDF-1.4\nnot-actually-valid-pdf".getBytes(StandardCharsets.UTF_8);
        PdfQuoteParser.ParseResult result = parser.parse(garbage);
        assertThat(result.hasTextLayer()).isFalse();
        assertThat(result.errorMessage()).isNotBlank();
    }

    private static PDFont loadChineseFont(PDDocument doc) throws IOException {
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
