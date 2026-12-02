package com.catalyst.terminal.service;

import com.catalyst.terminal.config.AppProperties;
import com.catalyst.terminal.gateway.NseFeedGateway;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.Locale;

@Service
public class PdfExtractorService {

    private static final Logger log = LoggerFactory.getLogger(PdfExtractorService.class);

    private final NseFeedGateway feedGateway;
    private final AppProperties properties;

    public PdfExtractorService(NseFeedGateway feedGateway, AppProperties properties) {
        this.feedGateway = feedGateway;
        this.properties = properties;
    }

    public String extractFromUrl(String attachmentUrl) {
        return extractFromUrl(attachmentUrl, properties.getPdf().getMaxPages(), Integer.MAX_VALUE);
    }

    public String extractFromUrl(String attachmentUrl, int maxPages, int maxChars) {
        if (!isValidPdfUrl(attachmentUrl)) {
            return "";
        }
        try {
            byte[] bytes = feedGateway.downloadAttachmentBytes(attachmentUrl);
            return extractFromBytes(bytes, maxPages, maxChars);
        } catch (Exception e) {
            log.warn("PDF download failed for {}: {}", attachmentUrl, e.getMessage());
            return "";
        }
    }

    public String extractFromBytes(byte[] pdfBytes) {
        return extractFromBytes(pdfBytes, properties.getPdf().getMaxPages(), Integer.MAX_VALUE);
    }

    public String extractFromBytes(byte[] pdfBytes, int maxPages, int maxChars) {
        if (pdfBytes == null || pdfBytes.length == 0) {
            return "";
        }
        try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setEndPage(Math.max(1, maxPages));
            String text = stripper.getText(doc);
            if (text == null) {
                return "";
            }
            String trimmed = text.trim();
            if (maxChars > 0 && trimmed.length() > maxChars) {
                return trimmed.substring(0, maxChars);
            }
            return trimmed;
        } catch (Exception e) {
            log.warn("Failed to parse PDF bytes: {}", e.getMessage());
            return "";
        }
    }

    public static boolean isValidPdfUrl(String attachmentUrl) {
        if (attachmentUrl == null || attachmentUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(attachmentUrl.trim());
            String scheme = uri.getScheme();
            String path = uri.getPath();
            if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
                return false;
            }
            return path != null && path.toLowerCase(Locale.ROOT).endsWith(".pdf");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}

