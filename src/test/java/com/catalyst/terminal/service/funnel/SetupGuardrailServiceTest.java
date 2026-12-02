package com.catalyst.terminal.service.funnel;

import com.catalyst.terminal.config.FunnelProperties;
import com.catalyst.terminal.model.funnel.TradeSide;
import org.junit.jupiter.api.Test;

import java.time.LocalTime;

import static org.junit.jupiter.api.Assertions.*;

class SetupGuardrailServiceTest {

    private final SetupGuardrailService guardrails = new SetupGuardrailService(new FunnelProperties());

    @Test
    void passesValidSetupAndCalculates1PctRiskQuantity() {
        // Capital 100,000, 1% risk = 1,000. Entry=510, Stop=500 (VWAP ~501), Risk=10 => Qty=100, Target=530
        var eval = guardrails.evaluate(
                true, 65.0, 510.0, 500.0, 12.0,
                501.0, 498.0, 512.0, 508.0, 492.0,
                510.0, 498.0, 0.04, TradeSide.LONG, LocalTime.of(10, 15)
        );
        assertTrue(eval.status().passed(), "Reasons: " + eval.status().disqualificationReasons());
        assertNotNull(eval.executionPlan());
        assertEquals(100, eval.executionPlan().quantity());
        assertTrue(eval.executionPlan().rrRatio() >= 2.0);
    }

    @Test
    void rejectsExhaustedAndIlliquidAndMiddayBreakout() {
        // Moved 20% = 40 pts on ATR14=10 => 4.0x ATR exhausted; outside Nifty 500; midday chop
        var eval = guardrails.evaluate(
                false, 12.0, 222.0, 185.0, 10.0,
                210.0, 205.0, 222.0, 190.0, 180.0,
                222.0, 185.0, 0.10, TradeSide.LONG, LocalTime.of(12, 15)
        );
        assertFalse(eval.status().passed());
        assertFalse(eval.status().liquidityPassed());
        assertFalse(eval.status().exhaustionPassed());
        assertFalse(eval.status().middayChopPassed());
        assertTrue(eval.atrPenalty() > 0);
    }

    @Test
    void rejectsSetupWhenOverheadResistanceCapsRewardBelow2R() {
        // Entry=510, Stop=500 (risk=10), PDH resistance at 522 (reward=12 => 1.2R < 2.0R)
        var eval = guardrails.evaluate(
                true, 60.0, 510.0, 500.0, 15.0,
                501.0, 498.0, 512.0, 522.0, 490.0,
                512.0, 498.0, 0.04, TradeSide.LONG, LocalTime.of(10, 0)
        );
        assertFalse(eval.status().riskRewardPassed());
        assertFalse(eval.status().passed());
    }

    @Test
    void appliesTenPointPenaltyForSoftAtrExtension() {
        // Moved 22 pts on ATR14=10 => 2.20x ATR (between 2.0x soft and 2.5x hard limit)
        var eval = guardrails.evaluate(
                true, 60.0, 522.0, 500.0, 10.0,
                512.0, 508.0, 524.0, 510.0, 492.0,
                524.0, 500.0, 0.04, TradeSide.LONG, LocalTime.of(10, 15)
        );
        assertTrue(eval.status().exhaustionPassed());
        assertTrue(eval.status().passed(), "Reasons: " + eval.status().disqualificationReasons());
        assertEquals(10.0, eval.atrPenalty());
    }

    @Test
    void clampsMicroscopicStopLossToMinimumFloorAndRecomputesRr() {
        // Raw swingLow is ₹0.05 below LTP=200.00; ATR14=10.0 => minSlDist = max(1.00, 3.50) = 3.50
        // Clamped SL = 196.50, PDH = 205.00 => reward = 5.00 / 3.50 = 1.43R (< 2.0R minimum)
        var eval = guardrails.evaluate(
                true, 60.0, 200.0, 198.0, 10.0,
                199.0, 199.95, 201.0, 205.0, 194.0,
                201.0, 199.5, 0.04, TradeSide.LONG, LocalTime.of(10, 15)
        );
        assertNotNull(eval.executionPlan());
        assertEquals(196.50, eval.executionPlan().stopLoss(), 0.01);
        assertEquals(3.50, eval.executionPlan().riskPerShare(), 0.01);
        assertEquals(1.43, eval.executionPlan().rrRatio(), 0.01);
        assertFalse(eval.status().riskRewardPassed());
    }

    @Test
    void capsPositionSizeAtFourTimesAccountCapital() {
        FunnelProperties customProps = new FunnelProperties();
        customProps.setCapitalInr(100_000.0);
        customProps.setRiskPerTradePct(3.0); // ₹3,000 risk -> at 0.50 SL distance, riskBasedQty = 6,000 (₹6,00,000)
        SetupGuardrailService svc = new SetupGuardrailService(customProps);

        var eval = svc.evaluate(
                true, 60.0, 100.0, 99.0, 1.0,
                99.5, 99.95, 100.5, 105.0, 96.0,
                100.5, 99.5, 0.04, TradeSide.LONG, LocalTime.of(10, 15)
        );
        assertNotNull(eval.executionPlan());
        double notional = eval.executionPlan().entry() * eval.executionPlan().quantity();
        assertTrue(notional <= customProps.getCapitalInr() * 4.0,
                "Notional " + notional + " must not exceed 4x capital");
        assertEquals(4000, eval.executionPlan().quantity());
    }

    @Test
    void allowsNonNifty500HighConvictionCatalystRunnerViaTierBBypass() {
        // Non-Nifty-500 with catalyst=95, liveTurnover=20Cr, RVOL=4.0, circuitHeadroom=8.0% => Tier B PASS
        var eval = guardrails.evaluate(
                false, 4.0, 510.0, 500.0, 12.0,
                501.0, 498.0, 512.0, 540.0, 492.0,
                512.0, 498.0, 0.04, TradeSide.LONG, LocalTime.of(10, 15),
                95, 20.0, 4.0, 8.0
        );
        assertTrue(eval.status().liquidityPassed());
        assertTrue(eval.status().passed(), "Reasons: " + eval.status().disqualificationReasons());
        assertEquals("CATALYST_BYPASS", eval.status().liquidityTier());
    }

    @Test
    void blocksNonNifty500WhenCatalystOrLiveTurnoverInsufficient() {
        // Catalyst=70 (< 85) -> BLOCKED even with strong volume/turnover
        var lowCat = guardrails.evaluate(
                false, 4.0, 510.0, 500.0, 12.0,
                501.0, 498.0, 512.0, 540.0, 492.0,
                512.0, 498.0, 0.04, TradeSide.LONG, LocalTime.of(10, 15),
                70, 20.0, 4.0, 8.0
        );
        assertFalse(lowCat.status().liquidityPassed());
        assertFalse(lowCat.status().passed());
        assertEquals("BLOCKED", lowCat.status().liquidityTier());

        // Live turnover=3 Cr (< 15 Cr) -> BLOCKED even with catalyst=95
        var lowTurn = guardrails.evaluate(
                false, 4.0, 510.0, 500.0, 12.0,
                501.0, 498.0, 512.0, 540.0, 492.0,
                512.0, 498.0, 0.04, TradeSide.LONG, LocalTime.of(10, 15),
                95, 3.0, 4.0, 8.0
        );
        assertFalse(lowTurn.status().liquidityPassed());
        assertFalse(lowTurn.status().passed());
        assertEquals("BLOCKED", lowTurn.status().liquidityTier());
    }

    @Test
    void blocksLiveLongSetupWithin2PctOfUpperCircuitAndPassesWith8PctHeadroom() {
        double ltp = 510.0;
        double ucl2Pct = 520.20; // 2.0% headroom
        Double headroom2Pct = DailyFunnelOrchestrator.computeCircuitHeadroomPct(TradeSide.LONG, ltp, ucl2Pct, 450.0);
        assertNotNull(headroom2Pct);
        assertEquals(2.0, headroom2Pct, 0.01);

        var blocked = guardrails.evaluate(
                false, 4.0, ltp, 500.0, 12.0,
                501.0, 498.0, 512.0, 540.0, 492.0,
                512.0, 498.0, 0.04, TradeSide.LONG, LocalTime.of(10, 15),
                95, 20.0, 4.0, headroom2Pct
        );
        assertFalse(blocked.status().liquidityPassed());
        assertFalse(blocked.status().passed());
        assertEquals("BLOCKED", blocked.status().liquidityTier());
        assertTrue(blocked.status().disqualificationReasons().stream()
                .anyMatch(r -> r.contains("Circuit headroom")));

        double ucl8Pct = 550.80; // 8.0% headroom
        Double headroom8Pct = DailyFunnelOrchestrator.computeCircuitHeadroomPct(TradeSide.LONG, ltp, ucl8Pct, 450.0);
        assertNotNull(headroom8Pct);
        assertEquals(8.0, headroom8Pct, 0.01);

        var passed = guardrails.evaluate(
                false, 4.0, ltp, 500.0, 12.0,
                501.0, 498.0, 512.0, 540.0, 492.0,
                512.0, 498.0, 0.04, TradeSide.LONG, LocalTime.of(10, 15),
                95, 20.0, 4.0, headroom8Pct
        );
        assertTrue(passed.status().liquidityPassed());
        assertTrue(passed.status().passed(), "Reasons: " + passed.status().disqualificationReasons());
        assertEquals("CATALYST_BYPASS", passed.status().liquidityTier());
    }
}

