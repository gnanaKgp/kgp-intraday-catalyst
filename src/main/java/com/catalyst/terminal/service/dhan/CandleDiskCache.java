package com.catalyst.terminal.service.dhan;

import com.catalyst.terminal.model.funnel.Candle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Lightweight CSV disk cache under ./data/candles/ so historical daily and intraday candles
 * are downloaded from DhanHQ once and replayed locally in milliseconds.
 */
final class CandleDiskCache {

    private static final Logger log = LoggerFactory.getLogger(CandleDiskCache.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private final Path cacheDir;

    CandleDiskCache(Path cacheDir) {
        this.cacheDir = cacheDir;
    }

    Optional<List<Candle>> readIfValid(String segment, String secId, String interval, LocalDate from, LocalDate to, Duration mutableTtl) {
        Path file = resolvePath(segment, secId, interval, from, to);
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        try {
            LocalDate todayIst = LocalDate.now(IST);
            // Strictly historical ranges (to < today) are immutable; ranges including today obey mutableTtl
            if (!to.isBefore(todayIst)) {
                Instant mtime = Files.getLastModifiedTime(file).toInstant();
                if (Duration.between(mtime, Instant.now()).compareTo(mutableTtl) >= 0) {
                    return Optional.empty();
                }
            }
            List<Candle> candles = new ArrayList<>();
            try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank() || line.startsWith("ts,")) continue;
                    String[] p = line.split(",");
                    if (p.length < 6) continue;
                    candles.add(new Candle(
                            Long.parseLong(p[0]),
                            Double.parseDouble(p[1]),
                            Double.parseDouble(p[2]),
                            Double.parseDouble(p[3]),
                            Double.parseDouble(p[4]),
                            Long.parseLong(p[5])
                    ));
                }
            }
            return candles.isEmpty() ? Optional.empty() : Optional.of(candles);
        } catch (Exception e) {
            log.debug("Failed reading candle cache {}: {}", file.getFileName(), e.getMessage());
            return Optional.empty();
        }
    }

    void write(String segment, String secId, String interval, LocalDate from, LocalDate to, List<Candle> candles) {
        if (candles == null || candles.isEmpty()) return;
        Path file = resolvePath(segment, secId, interval, from, to);
        try {
            Files.createDirectories(cacheDir);
            try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                writer.write("ts,open,high,low,close,volume\n");
                for (Candle c : candles) {
                    writer.write(c.timestampEpoch() + "," + c.open() + "," + c.high() + ","
                            + c.low() + "," + c.close() + "," + c.volume() + "\n");
                }
            }
        } catch (IOException e) {
            log.debug("Failed writing candle cache {}: {}", file.getFileName(), e.getMessage());
        }
    }

    private Path resolvePath(String segment, String secId, String interval, LocalDate from, LocalDate to) {
        String safeSeg = segment.replaceAll("[^A-Za-z0-9_]", "_");
        String safeId = secId.trim().replaceAll("[^A-Za-z0-9_]", "_");
        String safeInt = interval.replaceAll("[^A-Za-z0-9_]", "_");
        return cacheDir.resolve(safeSeg + "_" + safeId + "_" + safeInt + "_" + from + "_" + to + ".csv");
    }
}

