package com.moniewise.moniewise_backend.service;

import org.junit.jupiter.api.Test;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Pasted push pictures: checked, shrunk under 1 MB so Android shows them,
 * and saved as our own copy. Nothing here touches the network or Firebase.
 */
class PushImageServiceTest {

    private static final String OURS =
            "https://firebasestorage.googleapis.com/v0/b/wisemonie/o/push%2Fimages%2Fpromo.png?alt=media&token=a";

    private final PushImageFetcher fetcher = mock(PushImageFetcher.class);
    private final PushImageStore store = mock(PushImageStore.class);
    private final PushImageService service = new PushImageService(fetcher, store);

    private void serve(byte[] bytes, String type) {
        when(fetcher.fetch(anyString())).thenReturn(new PushImageFetcher.Download(bytes, type));
        when(store.save(any(), anyString(), anyString()))
                .thenAnswer(a -> "https://firebasestorage.googleapis.com/v0/b/wisemonie/o/"
                        + ((String) a.getArgument(2)).replace("/", "%2F") + "?alt=media&token=t");
    }

    /** Random pixels compress badly, like a big photo. */
    private static BufferedImage noise(int w, int h, int type) {
        BufferedImage img = new BufferedImage(w, h, type);
        Random r = new Random(7);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                img.setRGB(x, y, type == BufferedImage.TYPE_INT_ARGB ? r.nextInt() : r.nextInt() | 0xFF000000);
            }
        }
        return img;
    }

    private static byte[] jpeg(BufferedImage img, float quality) throws Exception {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            ImageWriteParam p = writer.getDefaultWriteParam();
            p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(quality);
            writer.write(null, new IIOImage(img, null, null), p);
        }
        writer.dispose();
        return out.toByteArray();
    }

    private static byte[] png(BufferedImage img) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    @Test
    void aBigPhotoIsShrunkUnderOneMegabyteAndSavedAsOurs() throws Exception {
        byte[] big = jpeg(noise(2400, 1600, BufferedImage.TYPE_INT_RGB), 0.95f);
        assertTrue(big.length > 1024 * 1024, "the test photo is over 1 MB: " + big.length);
        serve(big, "image/jpeg");

        PushImageService.Prepared p = service.prepare("https://th.bing.test/photo.jpg", null);

        var saved = org.mockito.ArgumentCaptor.forClass(byte[].class);
        verify(store).save(saved.capture(), eq("image/jpeg"), argThat(n -> n.startsWith("push/images/") && n.endsWith(".jpg")));
        byte[] small = saved.getValue();
        assertTrue(small.length <= PushImageService.TARGET_BYTES, "under Android's limit: " + small.length);
        BufferedImage out = ImageIO.read(new ByteArrayInputStream(small));
        assertNotNull(out, "a real JPEG");
        assertTrue(Math.max(out.getWidth(), out.getHeight()) <= PushImageService.MAX_SIDE);
        assertEquals(1.5, out.getWidth() / (double) out.getHeight(), 0.02, "same shape");
        assertTrue(PushImageService.isOurs(p.imageUrl()), p.imageUrl());
        assertNull(p.stillImageUrl());
    }

    @Test
    void aSmallPictureIsKeptAsItIs() throws Exception {
        byte[] small = png(noise(200, 100, BufferedImage.TYPE_INT_RGB));
        serve(small, "image/png");

        service.prepare("https://example.test/a.png", null);

        verify(store).save(eq(small), eq("image/png"), endsWith(".png"));
    }

    @Test
    void aBigSeeThroughPngBecomesAJpegOnWhite() throws Exception {
        BufferedImage img = noise(1200, 1200, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 100; y++) {
            for (int x = 0; x < 100; x++) {
                img.setRGB(x, y, 0x00000000);
            }
        }
        byte[] big = png(img);
        assertTrue(big.length > PushImageService.TARGET_BYTES);
        serve(big, "image/png");

        service.prepare("https://example.test/logo.png", null);

        var saved = org.mockito.ArgumentCaptor.forClass(byte[].class);
        verify(store).save(saved.capture(), eq("image/jpeg"), endsWith(".jpg"));
        BufferedImage out = ImageIO.read(new ByteArrayInputStream(saved.getValue()));
        Color corner = new Color(out.getRGB(2, 2));
        assertTrue(corner.getRed() > 240 && corner.getGreen() > 240 && corner.getBlue() > 240,
                "see-through becomes white, not black: " + corner);
    }

    @Test
    void ourOwnUploadsAreNotDownloadedAgain() {
        PushImageService.Prepared p = service.prepare(OURS, OURS + "-still");

        assertEquals(OURS, p.imageUrl());
        assertEquals(OURS + "-still", p.stillImageUrl());
        verifyNoInteractions(fetcher, store);
    }

    @Test
    void aWebPageLinkIsRefusedWithAClearMessage() {
        serve("<!DOCTYPE html><html><body>Photo</body></html>".getBytes(StandardCharsets.UTF_8), "text/html; charset=utf-8");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.prepare("https://example.test/gallery", null));

        assertEquals("That link opens a web page, not a picture. Open the picture itself, then copy its link.", e.getMessage());
        verify(store, never()).save(any(), anyString(), anyString());
    }

    @Test
    void webpIsRefusedAskingForJpgOrPng() {
        byte[] webp = "RIFF\0\0\0\0WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1);
        serve(webp, "image/webp");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.prepare("https://example.test/a.webp", null));

        assertTrue(e.getMessage().contains("Use a JPG or PNG"), e.getMessage());
    }

    @Test
    void aPictureThatCantBeReadIsRefused() {
        byte[] broken = new byte[PushImageService.TARGET_BYTES + 10];
        broken[0] = (byte) 0xFF;
        broken[1] = (byte) 0xD8;
        broken[2] = (byte) 0xFF;
        serve(broken, "image/jpeg");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.prepare("https://example.test/broken.jpg", null));

        assertTrue(e.getMessage().startsWith("We couldn't read that picture"), e.getMessage());
    }

    @Test
    void aPastedGifIsKeptWithAStillForAndroid() throws Exception {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("gif").next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            writer.write(noise(40, 20, BufferedImage.TYPE_INT_RGB));
        }
        serve(out.toByteArray(), "image/gif");

        PushImageService.Prepared p = service.prepare("https://example.test/a.gif", null);

        verify(store).save(any(), eq("image/gif"), endsWith(".gif"));
        verify(store).save(any(), eq("image/png"), endsWith(".gif.still.png"));
        assertTrue(p.imageUrl().endsWith(".gif?alt=media&token=t"), p.imageUrl());
        assertNotNull(p.stillImageUrl());
    }

    @Test
    void storageTroubleSaysSoPlainly() throws Exception {
        serve(png(noise(10, 10, BufferedImage.TYPE_INT_RGB)), "image/png");
        when(store.save(any(), anyString(), anyString())).thenThrow(new RuntimeException("bucket down"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.prepare("https://example.test/a.png", null));

        assertEquals("We couldn't save that picture. Try again.", e.getMessage());
    }

    @Test
    void onlyPublicHttpsAddressesAreFetched() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> PushImageFetcher.checked("http://example.com/a.png"));
        assertThrows(IllegalArgumentException.class, () -> PushImageFetcher.checked("https://127.0.0.1/a.png"));
        assertThrows(IllegalArgumentException.class, () -> PushImageFetcher.checked("https://localhost/a.png"));
        assertThrows(IllegalArgumentException.class, () -> PushImageFetcher.checked("https://10.0.0.5/a.png"));
        assertThrows(IllegalArgumentException.class, () -> PushImageFetcher.checked("https://169.254.169.254/latest"));
        assertThrows(IllegalArgumentException.class, () -> PushImageFetcher.checked("https://8.8.8.8:8443/a.png"));

        for (String a : new String[]{"192.168.1.1", "172.16.0.1", "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1"}) {
            assertFalse(PushImageFetcher.isPublic(InetAddress.getByName(a)), a);
        }
        assertTrue(PushImageFetcher.isPublic(InetAddress.getByName("8.8.8.8")));
        assertTrue(PushImageFetcher.isPublic(InetAddress.getByName("2001:4860:4860::8888")));
    }

    @Test
    void picturesAreRecognisedByTheirBytes() {
        assertEquals("image/jpeg", PushImageService.typeOf(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0}));
        assertEquals("image/gif", PushImageService.typeOf("GIF89a....".getBytes(StandardCharsets.ISO_8859_1)));
        assertNull(PushImageService.typeOf("<html>".getBytes(StandardCharsets.UTF_8)));
        assertNull(PushImageService.typeOf(new byte[0]));
    }
}
