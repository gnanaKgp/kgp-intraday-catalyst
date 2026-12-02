package com.catalyst.terminal.service.funnel;

import com.catalyst.terminal.config.FunnelProperties;
import com.catalyst.terminal.model.funnel.ExecutionPlan;
import com.catalyst.terminal.model.funnel.GuardrailStatus;
import com.catalyst.terminal.model.funnel.TradeSide;
import org.springframework.stereotype.Service;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Enforces all 4 hard-coded institutional disqualifiers and calculates 1% risk-per-trade Execution Math:
 * 1. Liquidity Floor (Nifty 500 universe, >= ₹20 Cr turnover, price >= ₹50)
 * 2. Exhaustion Filter (14-day ATR multiple: >2.0x–2.5x soft -10 score penalty; >2.5x hard block)
 * 3. Midday Chop Mute (11:30–13:30 IST breakout suppression unless valid VWAP pullback)
 * 4. Minimum 1:2 Risk-to-Reward Check against technical stop and next resistance/support.
 */
@Service
public class SetupGuardrailService {

    private static final LocalTime MIDDAY_START = LocalTime.of(11, 30);
    private static final LocalTime MIDDAY_END = LocalTime.of(13, 30);

    private final FunnelProperties properties;

    public SetupGuardrailService(FunnelProperties properties) {
        this.properties = properties;
    }

    public GuardrailEvaluation evaluate(
            boolean inLiquidUniverse,
            double avgTurnover20dCr,
            double ltp,
            double prevClose,
            double atr14,
            double vwap,
            double swingLow,
            double swingHigh,
            double pdh,
            double pdl,
            double dayHigh,
            double dayLow,
            double spreadPct,
            TradeSide side,
            LocalTime timeIst
    ) {
        return evaluate(
                inLiquidUniverse, avgTurnover20dCr, ltp, prevClose, atr14, vwap,
                swingLow, swingHigh, pdh, pdl, dayHigh, dayLow, spreadPct, side, timeIst,
                0, 0.0, 0.0, null
        );
    }

    public GuardrailEvaluation evaluate(
            boolean inLiquidUniverse,
            double avgTurnover20dCr,
            double ltp,
            double prevClose,
            double atr14,
            double vwap,
            double swingLow,
            double swingHigh,
            double pdh,
            double pdl,
            double dayHigh,
            double dayLow,
            double spreadPct,
            TradeSide side,
            LocalTime timeIst,
            int catalystScore,
            double liveIntradayTurnoverCr,
            double rvol,
            Double circuitHeadroomPct
    ) {
        List<String> reasons = new ArrayList<>();

        // 1. Two-Tier Liquidity Floor (Tier A: Nifty 500; Tier B: High-Conviction Small-Cap Catalyst Bypass)
        boolean priceOk = ltp >= properties.getMinPrice();
        boolean tierA = inLiquidUniverse
                && avgTurnover20dCr >= properties.getMinTurnoverCr()
                && priceOk;
        boolean circuitOk = circuitHeadroomPct == null || circuitHeadroomPct >= 5.0;
        boolean tierB = !inLiquidUniverse
                && catalystScore >= 85
                && priceOk
                && liveIntradayTurnoverCr >= 15.0
                && rvol >= 2.5
                && circuitOk;
        boolean liquidityPassed = tierA || tierB;
        String liquidityTier = tierA ? "NIFTY_500" : (tierB ? "CATALYST_BYPASS" : "BLOCKED");

        if (!priceOk) {
            reasons.add(String.format("Price ₹%.2f < ₹%.0f floor", ltp, properties.getMinPrice()));
        } else if (!liquidityPassed) {
            if (!inLiquidUniverse) {
                if (!circuitOk) {
                    reasons.add(String.format("Circuit headroom %.1f%% < 5.0%% limit", circuitHeadroomPct));
                } else {
                    reasons.add(String.format(
                            "Outside Nifty 500 & failed Tier B bypass (Cat=%d, LiveTurn=₹%.1fCr, RVOL=%.1fx)",
                            catalystScore, liveIntradayTurnoverCr, rvol));
                }
            } else {
                reasons.add(String.format("Avg turnover ₹%.1f Cr < ₹%.0f Cr floor",
                        avgTurnover20dCr, properties.getMinTurnoverCr()));
            }
        }

        // 2. Exhaustion Filter (14-day Daily ATR budget)
        double moveFromPrev = Math.abs(ltp - prevClose);
        double atrMultiple = (atr14 > 0) ? round2(moveFromPrev / atr14) : 0.0;
        boolean hardExhausted = atr14 > 0 && atrMultiple > properties.getHardExhaustionAtrMultiple();
        boolean softExhausted = atr14 > 0 && atrMultiple > properties.getMaxAtrMultiple();
        boolean exhaustionPassed = !hardExhausted;
        double atrPenalty = 0.0;
        if (hardExhausted) {
            atrPenalty = 45.0;
            reasons.add(String.format("Exhausted: moved %.2fx 14d ATR (> %.1fx limit)", atrMultiple, properties.getHardExhaustionAtrMultiple()));
        } else if (softExhausted) {
            // Soft penalty is -10 so setups at 2.0-2.5x ATR can still clear the 75-point bar when other factors are strong
            atrPenalty = 10.0;
            reasons.add(String.format("Extended: moved %.2fx 14d ATR (> %.1fx warning, -10 score penalty)", atrMultiple, properties.getMaxAtrMultiple()));
        }

        // 3. Midday Chop Mute (11:30 AM – 1:30 PM IST)
        boolean isMidday = timeIst != null && !timeIst.isBefore(MIDDAY_START) && !timeIst.isAfter(MIDDAY_END);
        boolean vwapPullback = vwap > 0 && (Math.abs(ltp - vwap) / vwap) <= 0.006
                && ((side == TradeSide.LONG && ltp >= vwap * 0.997)
                    || (side == TradeSide.SHORT && ltp <= vwap * 1.003));
        boolean middayChopPassed = !isMidday || vwapPullback;
        if (isMidday && !vwapPullback) {
            reasons.add("Midday Chop Mute (11:30–13:30 IST): non-pullback breakout paused");
        }

        // 4. Execution Math & Minimum 1:2 Risk-to-Reward Check
        ExecutionPlan plan = buildExecutionPlan(side, ltp, atr14, vwap, swingLow, swingHigh, pdh, pdl, dayHigh, dayLow);
        boolean rrPassed = plan != null && plan.rrRatio() >= properties.getMinRiskReward() && plan.quantity() > 0;
        if (side == TradeSide.NONE) {
            reasons.add("No directional bias");
        } else if (plan == null || plan.riskPerShare() <= 0) {
            reasons.add("Invalid technical stop-loss distance");
        } else if (plan.rrRatio() < properties.getMinRiskReward()) {
            reasons.add(String.format("R:R %.2f < %.1f minimum to next level", plan.rrRatio(), properties.getMinRiskReward()));
        }

        boolean allPassed = liquidityPassed && exhaustionPassed && middayChopPassed && rrPassed;
        GuardrailStatus status = new GuardrailStatus(
                allPassed,
                liquidityPassed,
                exhaustionPassed,
                middayChopPassed,
                rrPassed,
                isMidday && vwapPullback,
                round2(atr14),
                atrMultiple,
                round2(avgTurnover20dCr),
                round2(spreadPct),
                List.copyOf(reasons),
                liquidityTier
        );
        return new GuardrailEvaluation(status, plan, atrPenalty);
    }

    ExecutionPlan buildExecutionPlan(
            TradeSide side,
            double ltp,
            double atr14,
            double vwap,
            double swingLow,
            double swingHigh,
            double pdh,
            double pdl,
            double dayHigh,
            double dayLow
    ) {
        if (side == TradeSide.NONE || ltp <= 0) {
            return null;
        }
        double entry = round2(ltp);
        double riskInr = properties.getCapitalInr() * (properties.getRiskPerTradePct() / 100.0);
        double minSlDist = Math.max(0.05, round2(Math.max(entry * 0.005, Math.max(0.0, atr14) * 0.35)));
        int maxNotionalQty = (int) Math.floor((properties.getCapitalInr() * 4.0) / entry);

        if (side == TradeSide.LONG) {
            double candidateStop = Math.max(
                    vwap > 0 && vwap < entry ? vwap * 0.998 : 0.0,
                    swingLow > 0 && swingLow < entry ? swingLow : 0.0
            );
            if (candidateStop <= 0 || candidateStop >= entry) {
                candidateStop = dayLow > 0 && dayLow < entry ? dayLow : round2(entry * 0.99);
            }
            double stopLoss = round2(candidateStop);
            if ((entry - stopLoss) < minSlDist) {
                stopLoss = round2(Math.max(0.05, entry - minSlDist));
            }
            double risk = round2(entry - stopLoss);
            if (risk <= 0) return null;

            double minTarget = round2(entry + properties.getMinRiskReward() * risk);
            // Major overhead resistance is Previous Day High (PDH) when above entry; ignore current candle's own intrabar wick
            double overhead = pdh > entry * 1.001 ? pdh : Double.MAX_VALUE;

            double effectiveTarget = (overhead < Double.MAX_VALUE && overhead >= minTarget)
                    ? round2(overhead)
                    : (overhead < Double.MAX_VALUE ? round2(overhead) : minTarget);
            double reward = round2(effectiveTarget - entry);
            double rr = round2(reward / risk);
            int riskBasedQty = (int) Math.floor(riskInr / risk);
            int finalQty = Math.max(1, Math.min(riskBasedQty, maxNotionalQty));
            return new ExecutionPlan(TradeSide.LONG, entry, stopLoss, effectiveTarget, finalQty, round2(riskInr), risk, reward, rr);
        } else {
            double candidateStop = Double.MAX_VALUE;
            if (vwap > entry) candidateStop = Math.min(candidateStop, vwap * 1.002);
            if (swingHigh > entry) candidateStop = Math.min(candidateStop, swingHigh);
            if (candidateStop == Double.MAX_VALUE || candidateStop <= entry) {
                candidateStop = dayHigh > entry ? dayHigh : round2(entry * 1.01);
            }
            double stopLoss = round2(candidateStop);
            if ((stopLoss - entry) < minSlDist) {
                stopLoss = round2(entry + minSlDist);
            }
            double risk = round2(stopLoss - entry);
            if (risk <= 0) return null;

            double minTarget = round2(entry - properties.getMinRiskReward() * risk);
            double supportFloor = (pdl > 0 && pdl < entry * 0.999) ? pdl : 0.0;

            double effectiveTarget = (supportFloor > 0 && supportFloor <= minTarget)
                    ? round2(supportFloor)
                    : (supportFloor > 0 ? round2(supportFloor) : Math.max(0.05, minTarget));
            double reward = round2(entry - effectiveTarget);
            double rr = round2(reward / risk);
            int riskBasedQty = (int) Math.floor(riskInr / risk);
            int finalQty = Math.max(1, Math.min(riskBasedQty, maxNotionalQty));
            return new ExecutionPlan(TradeSide.SHORT, entry, stopLoss, effectiveTarget, finalQty, round2(riskInr), risk, reward, rr);
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    public record GuardrailEvaluation(GuardrailStatus status, ExecutionPlan executionPlan, double atrPenalty) {}
}

