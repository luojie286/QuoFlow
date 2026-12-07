package com.quote.workflow.parsing;

import com.quote.workflow.domain.ParsedPage;
import java.io.IOException;
import java.io.Writer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.springframework.stereotype.Component;

@Component
public class PdfQuoteParser {

    public static final int MIN_NON_WHITESPACE_CHARS = 20;
    private static final float ROW_Y_TOLERANCE_PT = 2.5f;

    public record ParseResult(
            boolean hasTextLayer,
            int pageCount,
            int nonWhitespaceCharCount,
            List<ParsedPage> pages,
            String errorMessage) {}

    public ParseResult parse(byte[] pdfBytes) {
        if (pdfBytes == null || pdfBytes.length == 0) {
            return new ParseResult(false, 0, 0, List.of(), "PDF内容为空");
        }
        try (PDDocument document = Loader.loadPDF(pdfBytes)) {
            return extractPages(document);
        } catch (IOException | RuntimeException e) {
            return new ParseResult(false, 0, 0, List.of(), "PDF解析失败: " + e.getMessage());
        }
    }

    public ParseResult parse(Path pdfPath) {
        try (PDDocument document = Loader.loadPDF(pdfPath.toFile())) {
            return extractPages(document);
        } catch (IOException | RuntimeException e) {
            return new ParseResult(false, 0, 0, List.of(), "PDF解析失败: " + e.getMessage());
        }
    }

    private ParseResult extractPages(PDDocument document) throws IOException {
        int pageCount = document.getNumberOfPages();
        List<ParsedPage> pages = new ArrayList<>(pageCount);
        int totalNonWhitespace = 0;

        for (int pageNo = 1; pageNo <= pageCount; pageNo++) {
            CoordinateTableStripper stripper = new CoordinateTableStripper();
            stripper.setSortByPosition(true);
            stripper.setStartPage(pageNo);
            stripper.setEndPage(pageNo);
            stripper.writeText(document, Writer.nullWriter());

            List<String> lines = stripper.buildAlignedLines();
            String pageText = String.join("\n", lines);
            totalNonWhitespace += countNonWhitespace(pageText);
            pages.add(new ParsedPage(pageNo, pageText, lines));
        }

        boolean hasTextLayer = totalNonWhitespace >= MIN_NON_WHITESPACE_CHARS;
        String errorMessage = hasTextLayer ? null : "PDF无可用文字层（有效字符数=" + totalNonWhitespace + "）";
        return new ParseResult(hasTextLayer, pageCount, totalNonWhitespace, List.copyOf(pages), errorMessage);
    }

    public static int countNonWhitespace(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isWhitespace(text.charAt(i))) {
                count++;
            }
        }
        return count;
    }

    private static final class CoordinateTableStripper extends PDFTextStripper {

        private final List<Glyph> glyphs = new ArrayList<>();

        CoordinateTableStripper() throws IOException {
            super();
        }

        @Override
        protected void writeString(String text, List<TextPosition> textPositions) {
            for (TextPosition tp : textPositions) {
                String unicode = tp.getUnicode();
                if (unicode == null || unicode.isEmpty()) {
                    continue;
                }
                float width = tp.getWidthDirAdj();
                float fontSize = tp.getFontSizeInPt() > 0 ? tp.getFontSizeInPt() : 10.0f;
                glyphs.add(new Glyph(
                        tp.getXDirAdj(),
                        tp.getYDirAdj(),
                        Math.max(width, 0.0f),
                        fontSize,
                        unicode,
                        unicode.trim().isEmpty()));
            }
        }

        List<String> buildAlignedLines() {
            if (glyphs.isEmpty()) {
                return List.of();
            }

            List<Glyph> sortedByY = new ArrayList<>(glyphs);
            sortedByY.sort(Comparator.comparingDouble(Glyph::y).thenComparingDouble(Glyph::x));

            List<RowCluster> rows = new ArrayList<>();
            for (Glyph glyph : sortedByY) {
                RowCluster matched = null;
                for (int i = rows.size() - 1; i >= 0; i--) {
                    RowCluster candidate = rows.get(i);
                    if (Math.abs(glyph.y() - candidate.anchorY) <= ROW_Y_TOLERANCE_PT) {
                        matched = candidate;
                        break;
                    }
                    if (glyph.y() - candidate.anchorY > ROW_Y_TOLERANCE_PT) {
                        break;
                    }
                }
                if (matched == null) {
                    RowCluster row = new RowCluster(glyph.y());
                    row.glyphs.add(glyph);
                    rows.add(row);
                } else {
                    matched.glyphs.add(glyph);
                }
            }

            List<String> lines = new ArrayList<>(rows.size());
            for (RowCluster row : rows) {
                String formatted = formatRow(row.glyphs);
                if (!formatted.isEmpty()) {
                    lines.add(formatted);
                }
            }
            return List.copyOf(lines);
        }

        private String formatRow(List<Glyph> rowGlyphs) {
            rowGlyphs.sort(Comparator.comparingDouble(Glyph::x));

            float widthSum = 0.0f;
            int nonSpaceCount = 0;
            float fontSizeSum = 0.0f;
            for (Glyph g : rowGlyphs) {
                if (!g.whitespace() && g.width() > 0.1f) {
                    widthSum += g.width();
                    fontSizeSum += g.fontSize();
                    nonSpaceCount++;
                }
            }
            if (nonSpaceCount == 0) {
                return "";
            }
            float avgCharWidth = widthSum / nonSpaceCount;
            float avgFontSize = fontSizeSum / nonSpaceCount;
            float columnGapThreshold = Math.max(10.0f, Math.min(1.8f * avgCharWidth, avgFontSize * 1.15f));
            float spaceGapThreshold = Math.max(1.5f, avgFontSize * 0.18f);

            StringBuilder sb = new StringBuilder();
            Glyph prevVisible = null;
            boolean sawExplicitSpace = false;

            for (Glyph glyph : rowGlyphs) {
                if (glyph.whitespace()) {
                    if (prevVisible != null) {
                        sawExplicitSpace = true;
                    }
                    continue;
                }
                if (prevVisible != null) {
                    float gap = glyph.x() - (prevVisible.x() + prevVisible.width());
                    if (gap > columnGapThreshold) {
                        sb.append(" | ");
                    } else if (sawExplicitSpace || gap > spaceGapThreshold) {
                        sb.append(' ');
                    }
                }
                sb.append(glyph.text());
                prevVisible = glyph;
                sawExplicitSpace = false;
            }
            return sb.toString().trim();
        }
    }

    private record Glyph(float x, float y, float width, float fontSize, String text, boolean whitespace) {}

    private static final class RowCluster {
        final float anchorY;
        final List<Glyph> glyphs = new ArrayList<>();

        RowCluster(float anchorY) {
            this.anchorY = anchorY;
        }
    }
}
