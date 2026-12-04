package com.catalyst.terminal.service;

import com.catalyst.terminal.model.funnel.BacktestSummary;
import com.catalyst.terminal.model.funnel.BacktestTradeResult;
import com.catalyst.terminal.model.funnel.TradeSide;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CsvExportServiceTest {

    @Test
    void exportsPassedAndFilteredBacktestTradesToCsv() {
        CsvExportService svc = new CsvExportService();
        BacktestTradeResult passed = new BacktestTradeResult(
                LocalDate.of(2026, 12, 1), "BEL", "NIFTY DEFENCE", TradeSide.LONG,
                "09:45", 82.5, 85, "NSE_FILING", 2.4, 295.10, 296.0, 292.0, 6.2, 0.9,
                296.50, 294.00, 301.50, 400, 2.0, "11:15", 301.50,
                "TARGET_HIT", 1880.0, 1.88, 1.9, -0.2, 300.10, true, List.of()
        );
        BacktestTradeResult filtered = new BacktestTradeResult(
                LocalDate.of(2026, 12, 1), "KOPRAN", "NIFTY PHARMA", TradeSide.LONG,
                "12:00", 61.0, 0, "NONE", 1.2, 295.0, 296.0, 293.0, 8.0, 2.6,
                296.00, 294.00, 300.00, 500, 2.0, "15:05", 294.50,
                "TIME_EXIT_LOSS", -820.0, -0.82, 0.3, -0.6, 294.50, false,
                List.of("Exhausted: moved 2.60x 14d ATR", "Midday Chop Mute")
        );

        BacktestSummary summary = new BacktestSummary(
                LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 4),
                4, 10, 1, 1, 1, 0, 1, 0, 0, 100.0, 1880.0, 1.88, 99.9, 1.88, 0.0, 100.0,
                List.of(passed), List.of(filtered)
        );

        String csvWithFiltered = new String(svc.exportBacktestResults(summary, true), StandardCharsets.UTF_8);
        assertTrue(csvWithFiltered.contains("SetupStatus,SessionDate,Symbol"));
        assertTrue(csvWithFiltered.contains("PASSED,2026-12-01,BEL,NIFTY DEFENCE,LONG,09:45"));
        assertTrue(csvWithFiltered.contains("FILTERED,2026-12-01,KOPRAN,NIFTY PHARMA,LONG,12:00"));
        assertTrue(csvWithFiltered.contains("Exhausted: moved 2.60x 14d ATR | Midday Chop Mute"));

        String csvPassedOnly = new String(svc.exportBacktestResults(summary, false), StandardCharsets.UTF_8);
        assertTrue(csvPassedOnly.contains("PASSED,2026-12-01,BEL"));
        assertFalse(csvPassedOnly.contains("FILTERED,2026-12-01,KOPRAN"));
    }
}

