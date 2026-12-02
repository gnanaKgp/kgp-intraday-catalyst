package com.catalyst.terminal.repository;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Persistent 7-day H2 cache for equity market capitalization (₹ Cr) so
 * Order-to-MCap % and Gemini scoring never degrade on transient API misses.
 */
@Repository
public class SymbolFundamentalsRepository {

    private static final Logger log = LoggerFactory.getLogger(SymbolFundamentalsRepository.class);
    private final JdbcTemplate jdbcTemplate;

    public SymbolFundamentalsRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void initSchema() {
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS symbol_fundamentals (
                symbol VARCHAR(32) PRIMARY KEY,
                market_cap_cr DOUBLE NOT NULL,
                source VARCHAR(32),
                updated_at TIMESTAMP NOT NULL
            )
        """);
        log.info("H2 symbol_fundamentals cache initialized.");
    }

    public Optional<CachedFundamental> findFresh(String symbol, Duration ttl) {
        if (symbol == null || symbol.isBlank()) return Optional.empty();
        String key = symbol.trim().toUpperCase();
        Instant cutoff = Instant.now().minus(ttl);
        List<CachedFundamental> rows = jdbcTemplate.query("""
            SELECT symbol, market_cap_cr, source, updated_at
            FROM symbol_fundamentals
            WHERE symbol = ? AND updated_at >= ?
        """, (rs, rowNum) -> {
            Timestamp ts = rs.getTimestamp("updated_at");
            return new CachedFundamental(
                    rs.getString("symbol"),
                    rs.getDouble("market_cap_cr"),
                    rs.getString("source"),
                    ts != null ? ts.toInstant() : Instant.now()
            );
        }, key, Timestamp.from(cutoff));
        return rows.stream().filter(r -> r.marketCapCr() > 0).findFirst();
    }

    public Map<String, CachedFundamental> findAllFresh(Duration ttl) {
        Instant cutoff = Instant.now().minus(ttl);
        Map<String, CachedFundamental> out = new LinkedHashMap<>();
        jdbcTemplate.query("""
            SELECT symbol, market_cap_cr, source, updated_at
            FROM symbol_fundamentals
            WHERE updated_at >= ? AND market_cap_cr > 0
        """, rs -> {
            String sym = rs.getString("symbol");
            Timestamp ts = rs.getTimestamp("updated_at");
            out.put(sym, new CachedFundamental(
                    sym,
                    rs.getDouble("market_cap_cr"),
                    rs.getString("source"),
                    ts != null ? ts.toInstant() : Instant.now()
            ));
        }, Timestamp.from(cutoff));
        return out;
    }

    public void upsert(String symbol, double marketCapCr, String source) {
        if (symbol == null || symbol.isBlank() || marketCapCr <= 0) return;
        String key = symbol.trim().toUpperCase();
        jdbcTemplate.update("""
            MERGE INTO symbol_fundamentals (symbol, market_cap_cr, source, updated_at)
            KEY(symbol) VALUES (?, ?, ?, ?)
        """, key, marketCapCr, source != null ? source : "API", Timestamp.from(Instant.now()));
    }

    public record CachedFundamental(String symbol, double marketCapCr, String source, Instant updatedAt) {}
}

