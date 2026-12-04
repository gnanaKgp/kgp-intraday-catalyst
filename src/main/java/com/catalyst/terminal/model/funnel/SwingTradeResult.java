package com.catalyst.terminal.model.funnel;

import java.time.LocalDate;

public record SwingTradeResult(
        String symbol,
        LocalDate breakoutDate,
        LocalDate entryDate,
        LocalDate exitDate,
        double entryPrice,
        double stopLoss,
        double tranche1Target,
        int qty,
        double tranche1ExitPrice,
        double tranche2ExitPrice,
        double grossPnl,
        double frictionCost,
        double netPnl,
        double rMultiple,
        double maxFavorableExcursionPct,
        double maxAdverseExcursionPct,
        String niftyRegime,
        String exitReason
) {}

