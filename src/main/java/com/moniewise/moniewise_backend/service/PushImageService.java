package com.moniewise.moniewise_backend.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Iterator;
import java.util.Locale;
import java.util.UUID;

/**
 * Turns a pasted picture link into one phones will show. Android drops
 * notification pictures over 1 MB without a word, and some sites are slow or
 * block Google's servers, so the server downloads the picture, checks it is
 * really a JPG, PNG or GIF, shrinks it if needed, and sends its own copy.
 * Pictures already uploaded through the admin page are used as they are.
 */
@Service
public class PushImageService {

    private static final Logger logger = LoggerFactory.getLogger(PushImageService.class);

    /** Under Firebase's 1 MB with room to spare. */
    static final int TARGET_BYTES = 900 * 1024;
    /** Plenty for a notification; Android shows them about 1000 px wide at most. */
    static final int MAX_SIDE = 1440;
    private static final int MIN_SIDE = 320;
    /** Refuse pictures so large that opening them could exhaust memory. */
    private static final long MAX_PIXELS = 50_000_000L;
    private static final float[] QUALITIES = {0.85f, 0.75f, 0.65f, 0.55f, 0.45f};

    public record Prepared(String imageUrl, String stillImageUrl) {}

    private final PushImageFetcher fetcher;
    private final PushImageStore store;

    public PushImageService(PushImageFetcher fetcher, PushImageStore store) {
        this.fetcher = fetcher;
        this.store = store;
    }

    /**
     * The links to send. Our own uploads come back unchanged. Anything else is
     * downloaded, checked, shrunk under 1 MB if needed, and saved as our copy;
     * a GIF also gets a still first frame for Android.
     */
    public Prepared prepare(String imageUrl, String stillImageUrl) {
        if (imageUrl == null) {
            return new Prepared(null, null);
        }
        if (!imageUrl.toLowerCase(Locale.ROOT).startsWith("https://")) {
            throw new IllegalArgumentException("The picture link must start with https://");
        }
        if (isOurs(imageUrl)) {
            return new Prepared(imageUrl, stillImageUrl);
        }
        PushImageFetcher.Download download = fetcher.fetch(imageUrl);
        byte[] bytes = download.bytes();
        String type = typeOf(bytes);
        String base = "push/images/" + LocalDate.now() + "-" + UUID.randomUUID().toString().substring(0, 8);

        if ("image/gif".equals(type)) {
            if (bytes.length > BlogService.MAX_PUSH_GIF_SIZE) {
                throw new IllegalArgumentException("That GIF is over 4 MB. Use a smaller one.");
            }
            String gifUrl = save(bytes, "image/gif", base + ".gif");
            byte[] still = BlogService.stillFor(bytes);
            String stillUrl = still == null ? null : save(still, "image/png", base + ".gif.still.png");
            logger.info("[PUSH-IMAGE] saved a pasted GIF ({} bytes, still={})", bytes.length, still != null);
            return new Prepared(gifUrl, stillUrl);
        }
        if ("image/jpeg".equals(type) || "image/png".equals(type)) {
            if (bytes.length <= TARGET_BYTES) {
                String url = save(bytes, type, base + ("image/png".equals(type) ? ".png" : ".jpg"));
                return new Prepared(url, null);
            }
            byte[] small = shrink(bytes);
            logger.info("[PUSH-IMAGE] shrank a pasted picture from {} to {} bytes", bytes.length, small.length);
            return new Prepared(save(small, "image/jpeg", base + ".jpg"), null);
        }
        throw new IllegalArgumentException(notAPicture(type, download.contentType(), bytes));
    }

    private String save(byte[] bytes, String contentType, String blobName) {
        try {
            return store.save(bytes, contentType, blobName);
        } catch (RuntimeException e) {
            logger.warn("[PUSH-IMAGE] could not save {}: {}", blobName, e.getMessage());
            throw new IllegalArgumentException("We couldn't save that picture. Try again.", e);
        }
    }

    /** A picture already saved by us, from the upload button or an earlier paste. */
    static boolean isOurs(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.startsWith("https://firebasestorage.googleapis.com/") && lower.contains("/o/push%2fimages%2f");
    }

    /** What went wrong, in words an admin can act on. */
    private static String notAPicture(String type, String served, byte[] bytes) {
        if ("image/webp".equals(type)) {
            return "That picture is WEBP, which some phones can't show. Use a JPG or PNG.";
        }
        if (served.contains("html") || looksLikeText(bytes)) {
            return "That link opens a web page, not a picture. Open the picture itself, then copy its link.";
        }
        return "That link isn't a JPG, PNG or GIF picture.";
    }

    /** "image/png", "image/jpeg", "image/gif", "image/webp" from the first bytes, or null. */
    static String typeOf(byte[] b) {
        if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) {
            return "image/png";
        }
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8'
                && (b[4] == '7' || b[4] == '9') && b[5] == 'a') {
            return "image/gif";
        }
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    private static boolean looksLikeText(byte[] bytes) {
        String head = new String(bytes, 0, Math.min(bytes.length, 512), StandardCharsets.UTF_8)
                .trim().toLowerCase(Locale.ROOT);
        return head.startsWith("<") || head.startsWith("{");
    }

    /**
     * A JPEG under {@link #TARGET_BYTES}: at most {@link #MAX_SIDE} on its long
     * side, see-through parts made white, quality lowered and then size
     * reduced until it fits.
     */
    static byte[] shrink(byte[] original) {
        BufferedImage image;
        try {
            image = readSmall(original);
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("We couldn't read that picture. Try a different JPG or PNG.");
        }
        int longSide = Math.max(image.getWidth(), image.getHeight());
        int side = Math.min(longSide, MAX_SIDE);
        while (true) {
            BufferedImage scaled = scaled(image, side / (double) longSide);
            for (float q : QUALITIES) {
                byte[] jpeg = jpeg(scaled, q);
                if (jpeg.length <= TARGET_BYTES) {
                    return jpeg;
                }
            }
            if (side <= MIN_SIDE) {
                throw new IllegalArgumentException("We couldn't make that picture small enough. Try a different one.");
            }
            side = Math.max(MIN_SIDE, (int) (side * 0.75));
        }
    }

    /**
     * Decodes the picture, skipping pixels for very large ones so a 6000 px
     * photo doesn't need hundreds of MB of memory.
     */
    private static BufferedImage readSmall(byte[] bytes) throws IOException {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                throw new IOException("No reader");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                if ((long) w * h > MAX_PIXELS) {
                    throw new IOException("Too many pixels");
                }
                ImageReadParam param = reader.getDefaultReadParam();
                int step = Math.max(1, Math.max(w, h) / (MAX_SIDE * 2));
                param.setSourceSubsampling(step, step, 0, 0);
                BufferedImage img = reader.read(0, param);
                if (img == null) {
                    throw new IOException("Not readable");
                }
                return img;
            } finally {
                reader.dispose();
            }
        }
    }

    private static BufferedImage scaled(BufferedImage src, double factor) {
        int w = Math.max(1, (int) Math.round(src.getWidth() * Math.min(1.0, factor)));
        int h = Math.max(1, (int) Math.round(src.getHeight() * Math.min(1.0, factor)));
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.drawImage(src, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    private static byte[] jpeg(BufferedImage image, float quality) {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ImageOutputStream out = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(out);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            writer.write(null, new IIOImage(image, null, null), param);
        } catch (IOException e) {
            throw new IllegalStateException("JPEG encoding failed", e);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }
}
