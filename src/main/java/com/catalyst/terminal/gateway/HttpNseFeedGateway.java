package com.catalyst.terminal.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

@Component
public class HttpNseFeedGateway implements NseFeedGateway {

    private static final Logger log = LoggerFactory.getLogger(HttpNseFeedGateway.class);
    private static final int MAX_PDF_BYTES = 5 * 1024 * 1024; // 5 MB cap
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private final Supplier<HttpClient> httpClientSupplier;
    private final AtomicReference<HttpClient> pdfHttpClientRef = new AtomicReference<>();

    public HttpNseFeedGateway(Supplier<HttpClient> httpClientSupplier) {
        this.httpClientSupplier = httpClientSupplier;
    }

    @Override
    public Optional<String> fetchAnnouncementsXml(String feedUrl) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(feedUrl))
                    .header("User-Agent", USER_AGENT)
                    .header("Referer", "https://www.nseindia.com/")
                    .header("Accept", "application/xml, text/xml, */*")
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();

            HttpResponse<String> res = httpClientSupplier.get()
                    .sendAsync(req, HttpResponse.BodyHandlers.ofString())
                    .get(9, TimeUnit.SECONDS);

            if (res.statusCode() == 200) {
                return Optional.ofNullable(res.body());
            }
            log.warn("NSE RSS feed returned HTTP {}", res.statusCode());
        } catch (Exception e) {
            log.warn("NSE RSS feed poll failed: {}", e.getMessage());
        }
        return Optional.empty();
    }

    @Override
    public byte[] downloadAttachmentBytes(String attachmentUrl) {
        if (attachmentUrl == null || attachmentUrl.isBlank()) {
            return new byte[0];
        }
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(attachmentUrl.trim()))
                    .header("User-Agent", USER_AGENT)
                    .header("Referer", "https://www.nseindia.com/")
                    .header("Accept", "application/pdf,*/*")
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();

            HttpResponse<InputStream> res = getPdfHttpClient()
                    .sendAsync(req, HttpResponse.BodyHandlers.ofInputStream())
                    .get(6, TimeUnit.SECONDS);

            if (res.statusCode() != 200 || res.body() == null) {
                log.warn("PDF download failed (HTTP {}) for {}", res.statusCode(), attachmentUrl);
                return new byte[0];
            }

            Optional<String> contentType = res.headers().firstValue("Content-Type");
            if (contentType.isPresent()) {
                String ct = contentType.get().toLowerCase(Locale.ROOT);
                if (ct.contains("text/html") || (ct.startsWith("text/") && !ct.contains("pdf"))) {
                    log.warn("PDF download returned non-PDF Content-Type ({}) for {}", ct, attachmentUrl);
                    return new byte[0];
                }
            }

            long declaredLen = res.headers().firstValueAsLong("Content-Length").orElse(-1L);
            if (declaredLen > MAX_PDF_BYTES) {
                log.warn("PDF exceeds 5 MB limit ({} bytes) for {}", declaredLen, attachmentUrl);
                return new byte[0];
            }

            try (InputStream in = res.body(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int total = 0;
                int read;
                while ((read = in.read(buf)) != -1) {
                    total += read;
                    if (total > MAX_PDF_BYTES) {
                        log.warn("PDF stream exceeded 5 MB limit for {}", attachmentUrl);
                        return new byte[0];
                    }
                    out.write(buf, 0, read);
                }
                byte[] bytes = out.toByteArray();
                if (bytes.length < 4 || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F') {
                    log.warn("Downloaded payload is not a valid PDF header for {}", attachmentUrl);
                    return new byte[0];
                }
                return bytes;
            }
        } catch (Exception e) {
            log.warn("PDF download exception for {}: {}", attachmentUrl, e.getMessage());
        }
        return new byte[0];
    }

    private HttpClient getPdfHttpClient() {
        HttpClient existing = pdfHttpClientRef.get();
        if (existing != null) {
            return existing;
        }
        HttpClient created = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        pdfHttpClientRef.compareAndSet(null, created);
        return pdfHttpClientRef.get();
    }
}

