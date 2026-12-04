package com.catalyst.terminal.service.funnel;

import com.catalyst.terminal.model.funnel.*;
import com.catalyst.terminal.repository.FunnelSetupRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FunnelSetupRepositoryTest {

    private FunnelSetupRepository repository;

    @BeforeEach
    void setUp() {
        DataSource ds = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).build();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        repository = new FunnelSetupRepository(jdbc);
        repository.initSchema();
        jdbc.execute("DELETE FROM funnel_setups");
    }

    @Test
    void preservesOriginalTriggerPriceStopLossTargetAndQtyAcrossSubsequentRankerTicks() {
        LocalDateTime firstTrigger = LocalDate.now().atTime(9, 45);
        LocalDateTime laterTick = LocalDate.now().atTime(14, 20);

        FunnelSetupRecord initial = new FunnelSetupRecord(
                "PAYTM", "6705", "One 97 Communications", "NIFTY", TradeSide.SHORT,
                76.5, 75, "LIVE_FEED", "Catalyst", "Broke 15m ORL",
                1736.70, -1.2, 1738.0, 1742.0, 1737.0, 1750.0, 1720.0, 2.3, -0.5, -0.4,
                new ScoreBreakdown(75, 80, 75, 70, 80, 76.5),
                new GuardrailStatus(true, true, true, true, true, false, 15.0, 0.8, 120.0, 0.05, List.of()),
                new ExecutionPlan(TradeSide.SHORT, 1736.70, 1738.60, 1732.90, 256, 1000.0, 1.90, 3.80, 2.0),
                firstTrigger, 1736.70, firstTrigger
        );
        repository.saveSnapshot(List.of(initial));

        // Simulate a later 60-second ranker tick where LTP has dropped to 1710.00
        FunnelSetupRecord subsequentTick = new FunnelSetupRecord(
                "PAYTM", "6705", "One 97 Communications", "NIFTY", TradeSide.SHORT,
                82.0, 75, "LIVE_FEED", "Catalyst", "Below ORL",
                1710.00, -2.7, 1725.0, 1742.0, 1737.0, 1750.0, 1720.0, 3.1, -1.5, -1.2,
                new ScoreBreakdown(75, 90, 85, 80, 80, 82.0),
                new GuardrailStatus(true, true, true, true, true, false, 15.0, 1.5, 120.0, 0.05, List.of()),
                new ExecutionPlan(TradeSide.SHORT, 1710.00, 1715.00, 1700.00, 200, 1000.0, 5.00, 10.00, 2.0),
                laterTick, 1710.00, laterTick
        );
        repository.saveSnapshot(List.of(subsequentTick));

        List<Map<String, Object>> rows = repository.findByDate(LocalDate.now());
        assertEquals(1, rows.size(), "Upsert should maintain 1 row per (session_date, symbol)");
        Map<String, Object> row = rows.get(0);

        // Preserved fields from first trigger
        assertEquals(1736.70, ((Number) row.get("TRIGGER_PRICE")).doubleValue(), 0.01);
        assertEquals(1736.70, ((Number) row.get("ENTRY_PRICE")).doubleValue(), 0.01);
        assertEquals(1738.60, ((Number) row.get("STOP_LOSS")).doubleValue(), 0.01);
        assertEquals(1732.90, ((Number) row.get("TARGET_PRICE")).doubleValue(), 0.01);
        assertEquals(256, ((Number) row.get("QUANTITY")).intValue());
        assertEquals(firstTrigger, ((java.sql.Timestamp) row.get("TRIGGER_TIME_IST")).toLocalDateTime());

        // Updated live tracking fields
        assertEquals(1710.00, ((Number) row.get("LTP")).doubleValue(), 0.01);
        assertEquals(82.0, ((Number) row.get("COMPOSITE_SCORE")).doubleValue(), 0.01);
        assertEquals(3.1, ((Number) row.get("RVOL")).doubleValue(), 0.01);
    }

    @Test
    void relocksTriggerPlanOnFilteredToGuardrailedTransitionAndStaysImmutableAfter() {
        LocalDateTime t0930 = LocalDate.now().atTime(9, 30);
        LocalDateTime t1015 = LocalDate.now().atTime(10, 15);
        LocalDateTime t1100 = LocalDate.now().atTime(11, 0);

        FunnelSetupRecord filtered0930 = new FunnelSetupRecord(
                "INOXINDIA", "20534", "INOX India Limited", "NIFTY", TradeSide.LONG,
                72.0, 85, "LIVE_FEED", "Order win", "Below VWAP",
                500.00, 0.5, 502.0, 504.0, 498.0, 505.0, 495.0, 1.4, 0.2, 0.1,
                new ScoreBreakdown(85, 35, 60, 55, 80, 72.0),
                new GuardrailStatus(false, true, true, true, false, false, 10.0, 0.4, 45.0, 0.05, List.of("R:R 0.28 < 2.0 minimum")),
                new ExecutionPlan(TradeSide.LONG, 500.00, 490.00, 502.80, 100, 1000.0, 10.00, 2.80, 0.28),
                t0930, 500.00, t0930
        );
        repository.saveSnapshot(List.of(filtered0930));

        // 10:15 IST: stock breaks out and transitions FILTERED -> GUARDRAILED (R:R = 2.00)
        FunnelSetupRecord guardrailed1015 = new FunnelSetupRecord(
                "INOXINDIA", "20534", "INOX India Limited", "NIFTY", TradeSide.LONG,
                84.5, 85, "LIVE_FEED", "Order win", "ORH breakout",
                515.00, 3.5, 507.0, 504.0, 498.0, 535.0, 495.0, 3.2, 1.4, 1.0,
                new ScoreBreakdown(85, 100, 85, 85, 80, 84.5),
                new GuardrailStatus(true, true, true, true, true, false, 10.0, 1.2, 45.0, 0.04, List.of()),
                new ExecutionPlan(TradeSide.LONG, 515.00, 505.00, 535.00, 100, 1000.0, 10.00, 20.00, 2.00),
                t1015, 515.00, t1015
        );
        repository.saveSnapshot(List.of(guardrailed1015));

        // 11:00 IST: subsequent tick must NOT overwrite the 10:15 qualifying trigger plan
        FunnelSetupRecord later1100 = new FunnelSetupRecord(
                "INOXINDIA", "20534", "INOX India Limited", "NIFTY", TradeSide.LONG,
                86.0, 85, "LIVE_FEED", "Order win", "Above ORH",
                528.00, 6.0, 514.0, 504.0, 498.0, 550.0, 495.0, 3.6, 2.0, 1.5,
                new ScoreBreakdown(85, 100, 90, 85, 80, 86.0),
                new GuardrailStatus(true, true, true, true, true, false, 10.0, 1.8, 45.0, 0.04, List.of()),
                new ExecutionPlan(TradeSide.LONG, 528.00, 516.00, 552.00, 83, 1000.0, 12.00, 24.00, 2.00),
                t1100, 528.00, t1100
        );
        repository.saveSnapshot(List.of(later1100));

        List<Map<String, Object>> rows = repository.findByDate(LocalDate.now());
        assertEquals(1, rows.size());
        Map<String, Object> row = rows.get(0);

        assertTrue((Boolean) row.get("GUARDRAILS_PASSED"));
        assertEquals(515.00, ((Number) row.get("TRIGGER_PRICE")).doubleValue(), 0.01);
        assertEquals(515.00, ((Number) row.get("ENTRY_PRICE")).doubleValue(), 0.01);
        assertEquals(505.00, ((Number) row.get("STOP_LOSS")).doubleValue(), 0.01);
        assertEquals(535.00, ((Number) row.get("TARGET_PRICE")).doubleValue(), 0.01);
        assertEquals(2.00, ((Number) row.get("RR_RATIO")).doubleValue(), 0.01);
        assertEquals(100, ((Number) row.get("QUANTITY")).intValue());
        assertEquals(t1015, ((java.sql.Timestamp) row.get("TRIGGER_TIME_IST")).toLocalDateTime());
        assertEquals(528.00, ((Number) row.get("LTP")).doubleValue(), 0.01);
    }
}

