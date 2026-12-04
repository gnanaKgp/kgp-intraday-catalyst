package com.catalyst.terminal.model.funnel;

import java.time.LocalDate;
import java.util.List;

public record BacktestRequest(
        LocalDate fromDate,
        LocalDate toDate,
        List<String> symbols,
        Double capitalInr,
        Double riskPct,
        Double minCompositeScore,
        Integer assumedCatalystScore,
        String strategyMode,
        Double targetPct,
        Double stopLossPct
) {
    public BacktestRequest(
            LocalDate fromDate,
            LocalDate toDate,
            List<String> symbols,
            Double capitalInr,
            Double riskPct,
            Double minCompositeScore,
            Integer assumedCatalystScore
    ) {
        this(fromDate, toDate, symbols, capitalInr, riskPct, minCompositeScore, assumedCatalystScore, null, null, null);
    }

    public BacktestRequest(
            LocalDate fromDate,
            LocalDate toDate,
            List<String> symbols,
            Double capitalInr,
            Double riskPct,
            Double minCompositeScore,
            Integer assumedCatalystScore,
            String strategyMode
    ) {
        this(fromDate, toDate, symbols, capitalInr, riskPct, minCompositeScore, assumedCatalystScore, strategyMode, null, null);
    }
}
