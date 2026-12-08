package com.moniewise.moniewise_backend.service;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;

/**
 * Downloads a picture an admin pasted as a link, so the server can check it
 * and keep its own copy. Only public https addresses, a few redirects at
 * most, and never more than {@link #MAX_BYTES}.
 */
@Component
public class PushImageFetcher {

    /** Bigger than any picture worth shrinking for a notification. */
    static final int MAX_BYTES = 15 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 3;

    public record Download(byte[] bytes, String contentType) {}

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public Download fetch(String link) {
        URI uri = checked(link);
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpResponse<InputStream> res = send(uri);
            int status = res.statusCode();
            if (status >= 300 && status < 400) {
                String next = res.headers().firstValue("location").orElse(null);
                closeQuietly(res.body());
                if (next == null) {
                    throw new IllegalArgumentException("We couldn't open that picture link.");
                }
                uri = checked(uri.resolve(next).toString());
                continue;
            }
            if (status != 200) {
                closeQuietly(res.body());
                throw new IllegalArgumentException("We couldn't open that picture link (it answered " + status + ").");
            }
            String type = res.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
            try (InputStream in = res.body()) {
                byte[] bytes = in.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) {
                    throw new IllegalArgumentException("That picture is over 15 MB. Use a smaller one.");
                }
                return new Download(bytes, type);
            } catch (IOException e) {
                throw new IllegalArgumentException("We couldn't download that picture. Try again or upload it.");
            }
        }
        throw new IllegalArgumentException("That picture link redirects too many times.");
    }

    private HttpResponse<InputStream> send(URI uri) {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "image/jpeg,image/png,image/gif,image/*;q=0.8")
                .header("User-Agent", "Mozilla/5.0 (compatible; WisemoniePushImage/1.0)")
                .GET()
                .build();
        try {
            return client.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw new IllegalArgumentException("We couldn't download that picture. Try again or upload it.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("We couldn't download that picture. Try again or upload it.");
        }
    }

    /** A public https address, or an error saying what is wrong with it. */
    static URI checked(String link) {
        URI uri;
        try {
            uri = URI.create(link.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("That picture link isn't a valid web address.");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
            throw new IllegalArgumentException("The picture link must start with https://");
        }
        if (uri.getPort() != -1 && uri.getPort() != 443) {
            throw new IllegalArgumentException("That picture link isn't a public web address.");
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(uri.getHost());
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("We couldn't find that picture's website.");
        }
        for (InetAddress a : addresses) {
            if (!isPublic(a)) {
                throw new IllegalArgumentException("That picture link isn't a public web address.");
            }
        }
        return uri;
    }

    /** False for this machine, home and office networks, and other addresses not on the open internet. */
    static boolean isPublic(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                || a.isSiteLocalAddress() || a.isMulticastAddress()) {
            return false;
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet4Address) {
            int first = b[0] & 0xFF;
            int second = b[1] & 0xFF;
            // 0.0.0.0/8, 100.64.0.0/10 (carrier NAT), 192.0.0.0/24, 198.18.0.0/15
            if (first == 0 || (first == 100 && second >= 64 && second <= 127)
                    || (first == 192 && second == 0 && (b[2] & 0xFF) == 0)
                    || (first == 198 && (second == 18 || second == 19)) || first >= 240) {
                return false;
            }
        }
        if (a instanceof Inet6Address) {
            // fc00::/7, private IPv6
            if ((b[0] & 0xFE) == 0xFC) {
                return false;
            }
        }
        return true;
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }
}
