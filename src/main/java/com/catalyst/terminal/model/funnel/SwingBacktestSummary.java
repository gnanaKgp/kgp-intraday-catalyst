package com.catalyst.terminal.model.funnel;

import java.time.LocalDate;
import java.util.List;

public record SwingBacktestSummary(
        LocalDate fromDate,
        LocalDate toDate,
        int symbolsEvaluated,
        int totalTrades,
        int wins,
        int losses,
        double winRatePct,
        double netPnlInr,
        double returnPct,
        double profitFactor,
        double avgRMultiple,
        double maxDrawdownInr,
        double avgHoldingDays,
        int skippedWeakMarketCount,
        String csvFilename,
        List<SwingTradeResult> trades
) {}

