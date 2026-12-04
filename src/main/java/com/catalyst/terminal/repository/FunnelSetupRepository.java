package com.catalyst.terminal.repository;

import com.catalyst.terminal.model.funnel.ExecutionPlan;
import com.catalyst.terminal.model.funnel.FunnelSetupRecord;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Persists ranked intraday funnel setups for post-market audit and win-rate/R:R review.
 */
@Repository
public class FunnelSetupRepository {

    private static final Logger log = LoggerFactory.getLogger(FunnelSetupRepository.class);
    private final JdbcTemplate jdbcTemplate;

    public FunnelSetupRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void initSchema() {
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS funnel_setups (
                id BIGINT AUTO_INCREMENT PRIMARY KEY,
                session_date DATE NOT NULL,
                symbol VARCHAR(32) NOT NULL,
                company_name VARCHAR(255),
                sector VARCHAR(32),
                side VARCHAR(16) NOT NULL,
                composite_score DOUBLE NOT NULL,
                catalyst_score INT NOT NULL,
                ltp DOUBLE NOT NULL,
                rvol DOUBLE,
                atr14 DOUBLE,
                atr_multiple DOUBLE,
                entry_price DOUBLE,
                stop_loss DOUBLE,
                target_price DOUBLE,
                quantity INT,
                rr_ratio DOUBLE,
                guardrails_passed BOOLEAN NOT NULL,
                disqualification_reasons VARCHAR(1024),
                why_moving VARCHAR(512),
                technical_trigger VARCHAR(512),
                evaluated_at TIMESTAMP NOT NULL,
                trigger_price DOUBLE,
                trigger_time_ist TIMESTAMP
            );
            ALTER TABLE funnel_setups ADD COLUMN IF NOT EXISTS trigger_price DOUBLE;
            ALTER TABLE funnel_setups ADD COLUMN IF NOT EXISTS trigger_time_ist TIMESTAMP;
            CREATE INDEX IF NOT EXISTS idx_fs_session_date ON funnel_setups(session_date);
            CREATE INDEX IF NOT EXISTS idx_fs_symbol ON funnel_setups(symbol);
        """);
        log.info("H2 funnel_setups audit schema initialized.");
    }

    public void saveSnapshot(List<FunnelSetupRecord> setups) {
        if (setups == null || setups.isEmpty()) return;
        ZoneId ist = ZoneId.of("Asia/Kolkata");
        for (FunnelSetupRecord s : setups) {
            ExecutionPlan p = s.executionPlan();
            LocalDateTime evalAt = s.evaluatedAt() != null ? s.evaluatedAt() : LocalDateTime.now(ist);
            LocalDate sessionDate = s.triggerTimeIst() != null
                    ? s.triggerTimeIst().toLocalDate()
                    : LocalDate.now(ist);
            java.sql.Date sqlSessionDate = java.sql.Date.valueOf(sessionDate);

            String reasons = s.guardrails() != null && s.guardrails().disqualificationReasons() != null
                    ? String.join("; ", s.guardrails().disqualificationReasons())
                    : "";

            Optional<PreservedTrigger> existingOpt = findPreservedTrigger(sessionDate, s.symbol());
            if (existingOpt.isPresent()) {
                PreservedTrigger existing = existingOpt.get();
                boolean newGuardrailsPassed = s.guardrails() != null && s.guardrails().passed();
                boolean shouldRelock = !existing.guardrailsPassed() && newGuardrailsPassed;
                boolean preserveExisting = existing.triggerPrice() != null && existing.triggerPrice() > 0 && !shouldRelock;

                double triggerPrice = preserveExisting ? existing.triggerPrice() : s.triggerPrice();
                LocalDateTime triggerTime = preserveExisting && existing.triggerTimeIst() != null
                        ? existing.triggerTimeIst()
                        : s.triggerTimeIst();
                Double entry = preserveExisting ? triggerPrice : (p != null ? p.entry() : null);
                Double sl = preserveExisting && existing.stopLoss() != null ? existing.stopLoss() : (p != null ? p.stopLoss() : null);
                Double target = preserveExisting && existing.targetPrice() != null ? existing.targetPrice() : (p != null ? p.target() : null);
                Integer qty = preserveExisting && existing.quantity() != null ? existing.quantity() : (p != null ? p.quantity() : null);
                Double rrRatio = preserveExisting && existing.rrRatio() != null ? existing.rrRatio() : (p != null ? p.rrRatio() : null);

                jdbcTemplate.update("""
                    UPDATE funnel_setups SET
                        company_name = ?, sector = ?, side = ?, composite_score = ?, catalyst_score = ?,
                        ltp = ?, rvol = ?, atr14 = ?, atr_multiple = ?,
                        entry_price = ?, stop_loss = ?, target_price = ?, quantity = ?, rr_ratio = ?,
                        guardrails_passed = ?, disqualification_reasons = ?, why_moving = ?, technical_trigger = ?,
                        evaluated_at = ?, trigger_price = ?, trigger_time_ist = ?
                    WHERE id = ?
                """,
                        trunc(s.companyName(), 255),
                        trunc(s.sector(), 32),
                        s.side().name(),
                        s.compositeScore(),
                        s.catalystScore(),
                        s.ltp(),
                        s.rvol(),
                        s.guardrails() != null ? s.guardrails().atr14() : 0.0,
                        s.guardrails() != null ? s.guardrails().atrMultiple() : 0.0,
                        entry,
                        sl,
                        target,
                        qty,
                        rrRatio,
                        newGuardrailsPassed,
                        trunc(reasons, 1024),
                        trunc(s.whyMoving(), 512),
                        trunc(s.technicalTrigger(), 512),
                        Timestamp.valueOf(evalAt),
                        triggerPrice > 0 ? triggerPrice : null,
                        triggerTime != null ? Timestamp.valueOf(triggerTime) : null,
                        existing.id()
                );
            } else {
                jdbcTemplate.update("""
                    INSERT INTO funnel_setups (
                        session_date, symbol, company_name, sector, side, composite_score, catalyst_score,
                        ltp, rvol, atr14, atr_multiple, entry_price, stop_loss, target_price, quantity, rr_ratio,
                        guardrails_passed, disqualification_reasons, why_moving, technical_trigger, evaluated_at,
                        trigger_price, trigger_time_ist
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                        sqlSessionDate,
                        s.symbol(),
                        trunc(s.companyName(), 255),
                        trunc(s.sector(), 32),
                        s.side().name(),
                        s.compositeScore(),
                        s.catalystScore(),
                        s.ltp(),
                        s.rvol(),
                        s.guardrails() != null ? s.guardrails().atr14() : 0.0,
                        s.guardrails() != null ? s.guardrails().atrMultiple() : 0.0,
                        p != null ? p.entry() : null,
                        p != null ? p.stopLoss() : null,
                        p != null ? p.target() : null,
                        p != null ? p.quantity() : null,
                        p != null ? p.rrRatio() : null,
                        s.guardrails() != null && s.guardrails().passed(),
                        trunc(reasons, 1024),
                        trunc(s.whyMoving(), 512),
                        trunc(s.technicalTrigger(), 512),
                        Timestamp.valueOf(evalAt),
                        s.triggerPrice() > 0 ? s.triggerPrice() : null,
                        s.triggerTimeIst() != null ? Timestamp.valueOf(s.triggerTimeIst()) : null
                );
            }
        }
    }

    public Optional<PreservedTrigger> findPreservedTrigger(LocalDate sessionDate, String symbol) {
        List<PreservedTrigger> rows = jdbcTemplate.query("""
            SELECT id, trigger_price, trigger_time_ist, stop_loss, target_price, quantity, rr_ratio, guardrails_passed
            FROM funnel_setups
            WHERE session_date = ? AND symbol = ?
            ORDER BY id ASC
            LIMIT 1
        """, (rs, rowNum) -> {
            double tp = rs.getDouble("trigger_price");
            Double triggerPrice = rs.wasNull() ? null : tp;
            Timestamp ts = rs.getTimestamp("trigger_time_ist");
            double slVal = rs.getDouble("stop_loss");
            Double sl = rs.wasNull() ? null : slVal;
            double tgtVal = rs.getDouble("target_price");
            Double tgt = rs.wasNull() ? null : tgtVal;
            int q = rs.getInt("quantity");
            Integer qty = rs.wasNull() ? null : q;
            double rrVal = rs.getDouble("rr_ratio");
            Double rr = rs.wasNull() ? null : rrVal;
            return new PreservedTrigger(
                    rs.getLong("id"),
                    triggerPrice,
                    ts != null ? ts.toLocalDateTime() : null,
                    sl,
                    tgt,
                    qty,
                    rr,
                    rs.getBoolean("guardrails_passed")
            );
        }, java.sql.Date.valueOf(sessionDate), symbol);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public record PreservedTrigger(
            long id,
            Double triggerPrice,
            LocalDateTime triggerTimeIst,
            Double stopLoss,
            Double targetPrice,
            Integer quantity,
            Double rrRatio,
            boolean guardrailsPassed
    ) {}

    public List<Map<String, Object>> findRecent(int limit) {
        int safe = Math.max(1, Math.min(limit, 200));
        return jdbcTemplate.queryForList(
                "SELECT * FROM funnel_setups ORDER BY evaluated_at DESC, id DESC LIMIT ?",
                safe
        );
    }

    public List<Map<String, Object>> findByDate(LocalDate date) {
        return jdbcTemplate.queryForList(
                "SELECT * FROM funnel_setups WHERE session_date = ? ORDER BY evaluated_at DESC, id DESC",
                java.sql.Date.valueOf(date)
        );
    }

    private static String trunc(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}

