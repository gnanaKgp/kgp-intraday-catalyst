package com.catalyst.terminal.model.funnel;

import java.util.List;

public record GuardrailStatus(
        boolean passed,
        boolean liquidityPassed,
        boolean exhaustionPassed,
        boolean middayChopPassed,
        boolean riskRewardPassed,
        boolean middayPullbackOnly,
        double atr14,
        double atrMultiple,
        double avgTurnover20dCr,
        double spreadPct,
        List<String> disqualificationReasons,
        String liquidityTier
) {
    public GuardrailStatus(
            boolean passed,
            boolean liquidityPassed,
            boolean exhaustionPassed,
            boolean middayChopPassed,
            boolean riskRewardPassed,
            boolean middayPullbackOnly,
            double atr14,
            double atrMultiple,
            double avgTurnover20dCr,
            double spreadPct,
            List<String> disqualificationReasons
    ) {
        this(
                passed, liquidityPassed, exhaustionPassed, middayChopPassed, riskRewardPassed,
                middayPullbackOnly, atr14, atrMultiple, avgTurnover20dCr, spreadPct,
                disqualificationReasons, liquidityPassed ? "NIFTY_500" : "BLOCKED"
        );
    }
}

