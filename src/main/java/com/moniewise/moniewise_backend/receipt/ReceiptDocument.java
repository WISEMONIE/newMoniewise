package com.moniewise.moniewise_backend.receipt;

import com.lowagie.text.Document;
import com.lowagie.text.Element;
import com.lowagie.text.Rectangle;
import com.lowagie.text.pdf.BaseFont;
import com.lowagie.text.pdf.PdfContentByte;
import com.lowagie.text.pdf.PdfShading;
import com.lowagie.text.pdf.PdfWriter;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * One narrow slip. The PDF is the document. The PNG is that same page,
 * rendered at 3x, so the two files cannot drift.
 */
public final class ReceiptDocument {

    public enum Tone { SUCCESS, PENDING, FAILED }

    public record Slip(
            String sender,
            String recipient,
            String bank,
            String account,
            BigDecimal amount,
            BigDecimal fee,
            BigDecimal stampDuty,
            String statusLabel,
            Tone tone,
            String whenText,
            String reference,
            String heading) {
    }

    private static final float PAGE_WIDTH = 320f;
    private static final float MARGIN_X = 24f;
    private static final float CONTENT_WIDTH = PAGE_WIDTH - (MARGIN_X * 2f);
    private static final float CARD_X = 16f;
    private static final float CARD_PAD = 18f;
    private static final float INNER_X = CARD_X + CARD_PAD;
    private static final float INNER_WIDTH = PAGE_WIDTH - (INNER_X * 2f);
    private static final float VALUE_WIDTH = INNER_WIDTH - 84f;
    private static final float NAME_X = INNER_X + 22f;
    private static final float NAME_WIDTH = INNER_WIDTH - 22f;
    private static final float ROW = 24f;
    private static final float PNG_SCALE = 3f;

    private static final Color PAGE = new Color(0xED, 0xF4, 0xF0);
    private static final Color DEEP = new Color(0x08, 0x2E, 0x2B);
    private static final Color TEAL = new Color(0x13, 0x6B, 0x5B);
    private static final Color SOFT = new Color(0xB9, 0xD3, 0xCA);
    private static final Color LIME = new Color(0xC8, 0xF5, 0x63);
    private static final Color GREEN = new Color(0x1E, 0xA8, 0x62);
    private static final Color AMBER = new Color(0xFF, 0xC8, 0x57);
    private static final Color RED = new Color(0xFF, 0x9A, 0x8F);
    private static final Color EDGE = new Color(0xD8, 0xE5, 0xDE);
    private static final Color RULE = new Color(0xC6, 0xD6, 0xCF);
    private static final Color INK = new Color(0x0B, 0x26, 0x23);
    private static final Color LABEL = new Color(0x5C, 0x74, 0x6D);

    private static volatile Fonts fonts;

    private ReceiptDocument() {
    }

    public static byte[] pdf(Slip slip) {
        try {
            return draw(slip);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Could not draw the receipt.", ex);
        }
    }

    /** The image is the PDF page. There is no second layout. */
    public static byte[] png(byte[] pdf) {
        System.setProperty("java.awt.headless", "true");
        try (PDDocument document = PDDocument.load(pdf)) {
            PDFRenderer renderer = new PDFRenderer(document);
            var image = renderer.renderImage(0, PNG_SCALE, ImageType.RGB);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(image, "PNG", out)) {
                throw new IllegalStateException("Could not write the receipt image.");
            }
            return out.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Could not write the receipt image.", ex);
        }
    }

    private static byte[] draw(Slip slip) throws Exception {
        Fonts loaded = fonts();
        List<Line> rows = lines(slip);
        String digits = slip.amount() == null ? "\u2014" : moneyDigits(slip.amount());
        float amountSize = fitAmount(loaded.bold, loaded.naira, digits);
        List<String> from = wrap(loaded.semibold, 12f, clip(slip.sender()), NAME_WIDTH);
        List<String> to = wrap(loaded.semibold, 12f, clip(slip.recipient()), NAME_WIDTH);
        float cardTop = cardTop(amountSize);
        float height = cardTop + partiesHeight(from, to) + rows.size() * ROW + 70f;

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document document = new Document(new Rectangle(PAGE_WIDTH, height), 0, 0, 0, 0);
        PdfWriter writer = PdfWriter.getInstance(document, out);
        document.open();
        try {
            document.addTitle(heading(slip));
            document.addAuthor("Wisemonie");
            document.addCreator("Wisemonie");
            paint(writer.getDirectContent(), loaded, slip, rows, from, to, digits, amountSize, height);
        } finally {
            document.close();
        }
        return out.toByteArray();
    }

    private static float cardTop(float amountSize) {
        return 182f + amountSize * 0.75f;
    }

    private static float partiesHeight(List<String> from, List<String> to) {
        return 20f + party(from) + party(to) + 8f;
    }

    private static float party(List<String> name) {
        return name.isEmpty() ? 0f : 18f + name.size() * 15f + 8f;
    }

    private static void paint(
            PdfContentByte canvas,
            Fonts loaded,
            Slip slip,
            List<Line> rows,
            List<String> from,
            List<String> to,
            String digits,
            float amountSize,
            float h) throws Exception {
        float cardTop = cardTop(amountSize);
        float headEnd = cardTop + 30f;
        box(canvas, PAGE, 0, 0, PAGE_WIDTH, h, 0);

        canvas.saveState();
        canvas.rectangle(0, h - headEnd, PAGE_WIDTH, headEnd);
        canvas.clip();
        canvas.newPath();
        canvas.paintShading(PdfShading.simpleAxial(canvas.getPdfWriter(),
                0, h - headEnd, PAGE_WIDTH, h, DEEP, TEAL));
        canvas.restoreState();

        com.lowagie.text.Image logo = com.lowagie.text.Image.getInstance(loaded.logo);
        float logoHeight = 22f;
        float logoWidth = logoHeight * logo.getWidth() / Math.max(1f, logo.getHeight());
        logo.scaleAbsolute(logoWidth, logoHeight);
        logo.setAbsolutePosition(MARGIN_X, h - 22f - logoHeight);
        canvas.addImage(logo);
        text(canvas, loaded.bold, 14f, Color.WHITE, "Wisemonie",
                MARGIN_X + logoWidth + 8f, h - 38f, Element.ALIGN_LEFT, 0f);
        text(canvas, loaded.regular, 9.5f, SOFT, heading(slip),
                PAGE_WIDTH - MARGIN_X, h - 37f, Element.ALIGN_RIGHT, 0f);

        Tone tone = slip.tone() == null ? Tone.PENDING : slip.tone();
        Color mood = switch (tone) {
            case SUCCESS -> LIME;
            case FAILED -> RED;
            case PENDING -> AMBER;
        };
        float middle = PAGE_WIDTH / 2f;
        mark(canvas, tone, mood, middle, h - 90f);
        text(canvas, loaded.medium, 11f, mood, blank(slip.statusLabel()) ? "Pending" : slip.statusLabel().trim(),
                middle, h - 131f, Element.ALIGN_CENTER, 0f);

        float amountBaseline = h - 142f - amountSize * 0.75f;
        float amountWidth = loaded.bold.getWidthPoint(digits, amountSize);
        if (slip.amount() != null) {
            Naira mark = Naira.of(loaded.naira, loaded.bold, amountSize);
            float start = middle - (amountWidth + mark.advance()) / 2f;
            mark.paint(canvas, start, amountBaseline, Color.WHITE);
            text(canvas, loaded.bold, amountSize, Color.WHITE, digits,
                    start + mark.advance(), amountBaseline, Element.ALIGN_LEFT, 0f);
        } else {
            text(canvas, loaded.bold, amountSize, Color.WHITE, digits,
                    middle, amountBaseline, Element.ALIGN_CENTER, 0f);
        }
        text(canvas, loaded.regular, 9.5f, SOFT, blank(slip.whenText()) ? "\u2014" : slip.whenText(),
                middle, amountBaseline - 19f, Element.ALIGN_CENTER, 0f);

        float cardHeight = partiesHeight(from, to) + rows.size() * ROW + 20f;
        float cardBottom = h - cardTop - cardHeight;
        float cardWidth = PAGE_WIDTH - CARD_X * 2f;
        box(canvas, EDGE, CARD_X, cardBottom - 3f, cardWidth, cardHeight, 18f);
        box(canvas, Color.WHITE, CARD_X, cardBottom, cardWidth, cardHeight, 18f);

        float y = h - cardTop - 20f;
        float dotX = INNER_X + 5f;
        float fromDot = y - 5f;
        float toDot = fromDot - party(from);
        if (!from.isEmpty() && !to.isEmpty()) {
            canvas.saveState();
            canvas.setLineWidth(1.4f);
            canvas.setRGBColorStroke(RULE.getRed(), RULE.getGreen(), RULE.getBlue());
            canvas.moveTo(dotX, fromDot - 8f);
            canvas.lineTo(dotX, toDot + 8f);
            canvas.stroke();
            canvas.restoreState();
        }
        if (!from.isEmpty()) {
            dot(canvas, TEAL, dotX, fromDot);
            name(canvas, loaded, "From", from, y);
            y -= party(from);
        }
        if (!to.isEmpty()) {
            dot(canvas, GREEN, dotX, toDot);
            name(canvas, loaded, "To", to, y);
            y -= party(to);
        }

        tear(canvas, y);
        y -= 10f;

        float right = PAGE_WIDTH - INNER_X;
        for (Line row : rows) {
            float valueSize = fitValue(loaded.semibold, loaded.naira, row.value(), row.money());
            float baseline = y - 14f;
            text(canvas, loaded.regular, 10f, LABEL, row.label(), INNER_X, baseline, Element.ALIGN_LEFT, 0f);
            if (row.money()) {
                Naira small = Naira.of(loaded.naira, loaded.semibold, valueSize);
                float start = right - loaded.semibold.getWidthPoint(row.value(), valueSize) - small.advance();
                small.paint(canvas, start, baseline, INK);
                text(canvas, loaded.semibold, valueSize, INK, row.value(),
                        start + small.advance(), baseline, Element.ALIGN_LEFT, 0f);
            } else {
                text(canvas, loaded.semibold, valueSize, INK, row.value(), right, baseline, Element.ALIGN_RIGHT, 0f);
            }
            y -= ROW;
        }

        text(canvas, loaded.medium, 9f, LABEL, "wisemonie.app", middle, 21f, Element.ALIGN_CENTER, 0f);
    }

    private static void name(PdfContentByte canvas, Fonts loaded, String label, List<String> lines, float y) {
        text(canvas, loaded.regular, 9.5f, LABEL, label, NAME_X, y - 8f, Element.ALIGN_LEFT, 0f);
        float baseline = y - 23f;
        for (String line : lines) {
            text(canvas, loaded.semibold, 12f, INK, line, NAME_X, baseline, Element.ALIGN_LEFT, 0f);
            baseline -= 15f;
        }
    }

    private static void box(PdfContentByte canvas, Color color, float x, float y, float w, float height, float round) {
        canvas.saveState();
        canvas.setRGBColorFill(color.getRed(), color.getGreen(), color.getBlue());
        if (round > 0f) {
            canvas.roundRectangle(x, y, w, height, round);
        } else {
            canvas.rectangle(x, y, w, height);
        }
        canvas.fill();
        canvas.restoreState();
    }

    private static void dot(PdfContentByte canvas, Color color, float x, float y) {
        box(canvas, color, x - 4.5f, y - 4.5f, 9f, 9f, 4.5f);
        box(canvas, Color.WHITE, x - 1.8f, y - 1.8f, 3.6f, 3.6f, 1.8f);
    }

    /** A tick, a clock or a cross, drawn so no icon font is needed. */
    private static void mark(PdfContentByte canvas, Tone tone, Color color, float x, float y) {
        box(canvas, color, x - 22f, y - 22f, 44f, 44f, 22f);
        canvas.saveState();
        canvas.setLineWidth(4f);
        canvas.setLineCap(PdfContentByte.LINE_CAP_ROUND);
        canvas.setLineJoin(PdfContentByte.LINE_JOIN_ROUND);
        canvas.setRGBColorStroke(DEEP.getRed(), DEEP.getGreen(), DEEP.getBlue());
        switch (tone) {
            case SUCCESS -> {
                canvas.moveTo(x - 9f, y - 0.5f);
                canvas.lineTo(x - 2.5f, y - 7f);
                canvas.lineTo(x + 9.5f, y + 6.5f);
            }
            case PENDING -> {
                canvas.moveTo(x, y + 9f);
                canvas.lineTo(x, y - 1f);
                canvas.lineTo(x + 6.5f, y - 5f);
            }
            case FAILED -> {
                canvas.moveTo(x - 7f, y - 7f);
                canvas.lineTo(x + 7f, y + 7f);
                canvas.moveTo(x - 7f, y + 7f);
                canvas.lineTo(x + 7f, y - 7f);
            }
        }
        canvas.stroke();
        canvas.restoreState();
    }

    /** The torn line across the ticket, with a notch at each side. */
    private static void tear(PdfContentByte canvas, float y) {
        box(canvas, PAGE, CARD_X - 7f, y - 7f, 14f, 14f, 7f);
        box(canvas, PAGE, PAGE_WIDTH - CARD_X - 7f, y - 7f, 14f, 14f, 7f);
        canvas.saveState();
        canvas.setLineWidth(1f);
        canvas.setLineDash(4f, 3.5f, 0f);
        canvas.setRGBColorStroke(RULE.getRed(), RULE.getGreen(), RULE.getBlue());
        canvas.moveTo(INNER_X, y);
        canvas.lineTo(PAGE_WIDTH - INNER_X, y);
        canvas.stroke();
        canvas.restoreState();
    }

    /** Whole words on as many lines as they need. A name is never cut short. */
    private static List<String> wrap(BaseFont font, float size, String value, float width) {
        List<String> lines = new ArrayList<>();
        if (value == null) {
            return lines;
        }
        String line = "";
        for (String word : value.split(" ")) {
            String longer = line.isEmpty() ? word : line + " " + word;
            if (!line.isEmpty() && font.getWidthPoint(longer, size) > width) {
                lines.add(line);
                line = word;
            } else {
                line = longer;
            }
            while (font.getWidthPoint(line, size) > width && line.length() > 1) {
                int end = line.length() - 1;
                while (end > 1 && font.getWidthPoint(line.substring(0, end), size) > width) {
                    end--;
                }
                lines.add(line.substring(0, end));
                line = line.substring(end);
            }
        }
        lines.add(line);
        return lines;
    }

    private static List<Line> lines(Slip slip) {
        List<Line> rows = new ArrayList<>();
        addText(rows, "Bank", slip.bank());
        addText(rows, "Account", slip.account());
        addMoney(rows, "Fee", slip.fee());
        addMoney(rows, "Stamp duty", slip.stampDuty());
        String reference = clip(slip.reference());
        rows.add(new Line("Reference", reference == null ? "\u2014" : reference, false));
        return rows;
    }

    private static void addText(List<Line> rows, String label, String value) {
        String shown = clip(value);
        if (shown != null) {
            rows.add(new Line(label, shown, false));
        }
    }

    private static void addMoney(List<Line> rows, String label, BigDecimal amount) {
        if (amount != null && amount.compareTo(BigDecimal.ZERO) > 0) {
            rows.add(new Line(label, moneyDigits(amount), true));
        }
    }

    private static String moneyDigits(BigDecimal amount) {
        DecimalFormat format = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.US));
        BigDecimal value = amount == null ? BigDecimal.ZERO : amount.abs();
        return format.format(value);
    }

    private static String clip(String value) {
        if (value == null) {
            return null;
        }
        String line = value.replace('\r', ' ').replace('\n', ' ').trim().replaceAll("\\s+", " ");
        if (line.isEmpty()) {
            return null;
        }
        if (line.length() <= 64) {
            return line;
        }
        return line.substring(0, 63) + "\u2026";
    }

    private static String heading(Slip slip) {
        String line = slip.heading() == null ? "" : slip.heading().trim();
        return line.isEmpty() ? "Transaction receipt" : line;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static float fitAmount(BaseFont digits, BaseFont naira, String text) {
        float size = 34f;
        while (size > 16f) {
            float used = Naira.advance(naira, digits, size) + digits.getWidthPoint(text, size);
            if (used <= CONTENT_WIDTH) {
                return size;
            }
            size -= 0.5f;
        }
        return 16f;
    }

    private static float fitValue(BaseFont digits, BaseFont naira, String value, boolean money) {
        float size = 10f;
        while (size > 7.5f) {
            float extra = money ? Naira.advance(naira, digits, size) : 0f;
            if (extra + digits.getWidthPoint(value, size) <= VALUE_WIDTH) {
                return size;
            }
            size -= 0.25f;
        }
        return 7.5f;
    }

    private static void text(
            PdfContentByte canvas,
            BaseFont font,
            float size,
            Color color,
            String value,
            float x,
            float y,
            int align,
            float tracking) {
        if (value == null || value.isEmpty()) {
            return;
        }
        float width = font.getWidthPoint(value, size) + (tracking * Math.max(0, value.length() - 1));
        float start = x;
        if (align == Element.ALIGN_RIGHT) {
            start = x - width;
        } else if (align == Element.ALIGN_CENTER) {
            start = x - (width / 2f);
        }
        canvas.saveState();
        canvas.setRGBColorFill(color.getRed(), color.getGreen(), color.getBlue());
        canvas.beginText();
        canvas.setFontAndSize(font, size);
        canvas.setCharacterSpacing(tracking);
        canvas.setTextMatrix(start, y);
        canvas.showText(value);
        canvas.setCharacterSpacing(0);
        canvas.endText();
        canvas.restoreState();
    }

    /**
     * The DM Sans files in the app have no naira. Roboto Medium does.
     * It is set to the same cap-height as the digits beside it.
     */
    private static final class Naira {
        private final BaseFont font;
        private final float size;
        private final float gap;

        private Naira(BaseFont font, float size, float gap) {
            this.font = font;
            this.size = size;
            this.gap = gap;
        }

        static Naira of(BaseFont nairaFont, BaseFont digitFont, float digitSize) {
            float digitCap = digitFont.getFontDescriptor(BaseFont.CAPHEIGHT, digitSize);
            float unitCap = nairaFont.getFontDescriptor(BaseFont.CAPHEIGHT, 1f);
            float size = unitCap <= 0f || digitCap <= 0f ? digitSize : digitCap / unitCap;
            return new Naira(nairaFont, size, Math.max(1.6f, digitSize * 0.06f));
        }

        static float advance(BaseFont nairaFont, BaseFont digitFont, float digitSize) {
            return of(nairaFont, digitFont, digitSize).advance();
        }

        float advance() {
            return font.getWidthPoint("\u20A6", size) + gap;
        }

        void paint(PdfContentByte canvas, float x, float baseline, Color color) {
            text(canvas, font, size, color, "\u20A6", x, baseline, Element.ALIGN_LEFT, 0f);
        }
    }

    private static Fonts fonts() {
        Fonts loaded = fonts;
        if (loaded == null) {
            synchronized (ReceiptDocument.class) {
                if (fonts == null) {
                    fonts = new Fonts(
                            font("DMSans-Regular.ttf", "/fonts/DMSans-Regular.ttf"),
                            font("DMSans-Medium.ttf", "/fonts/DMSans-Medium.ttf"),
                            font("DMSans-SemiBold.ttf", "/fonts/DMSans-SemiBold.ttf"),
                            font("DMSans-Bold.ttf", "/fonts/DMSans-Bold.ttf"),
                            font("Roboto-Medium.ttf", "/fonts/Roboto-Medium.ttf"),
                            read("/receipts/logo.png"));
                }
                loaded = fonts;
            }
        }
        return loaded;
    }

    private static BaseFont font(String name, String path) {
        try {
            return BaseFont.createFont(name, BaseFont.IDENTITY_H, BaseFont.EMBEDDED, true, read(path), null);
        } catch (Exception ex) {
            throw new IllegalStateException("Receipt font could not be embedded: " + name, ex);
        }
    }

    private static byte[] read(String path) {
        try (InputStream in = ReceiptDocument.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Receipt resource is missing: " + path);
            }
            return in.readAllBytes();
        } catch (IOException ex) {
            throw new IllegalStateException("Receipt resource could not be read: " + path, ex);
        }
    }

    private record Line(String label, String value, boolean money) {
    }

    private record Fonts(
            BaseFont regular,
            BaseFont medium,
            BaseFont semibold,
            BaseFont bold,
            BaseFont naira,
            byte[] logo) {
    }
}
