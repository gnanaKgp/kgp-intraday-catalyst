package com.catalyst.terminal.service.quant;

import com.catalyst.terminal.config.FunnelProperties;
import com.catalyst.terminal.model.funnel.DhanQuote;
import com.catalyst.terminal.model.funnel.TradeSide;
import com.catalyst.terminal.service.cost.NseChargeCalculator;
import com.catalyst.terminal.service.cost.NseChargeCalculator.ChargeBreakdown;
import com.catalyst.terminal.service.cost.NseChargeCalculator.ChargeRequest;
import com.catalyst.terminal.service.cost.NseChargeCalculator.Exchange;
import com.catalyst.terminal.service.cost.NseChargeCalculator.ProductType;
import com.catalyst.terminal.service.dhan.DhanMarginService;
import com.catalyst.terminal.service.dhan.DhanMarginService.FundLimitSnapshot;
import com.catalyst.terminal.service.dhan.DhanMarginService.MarginResult;
import com.catalyst.terminal.service.quant.TargetFirstProbabilityService.FeatureVector;
import com.catalyst.terminal.service.quant.TargetFirstProbabilityService.TrainedModel;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Phase 5: Live Shadow / Paper Execution Engine.
 * Enforces max 1 trade per day with P(Target First) > 0.45, verifies live MIS margin
 * via DhanMarginService, simulates realistic bid/ask fills (never optimistic LTP touch),
 * and closes open positions by 15:05 IST using exact NseChargeCalculator MIS costs.
 */
@Service
public class PaperTradeService {

    public enum PaperState {
        DISCOVERED,
        ELIGIBLE,
        SIGNAL_READY,
        OPEN,
        BREAKEVEN_LOCKED,
        CLOSED,
        REJECTED
    }

    public record PaperCandidate(
            String symbol,
            String securityId,
            TradeSide side,
            FeatureVector features,
            DhanQuote liveQuote
    ) {}

    public record PaperTradeRecord(
            String tradeId,
            LocalDate sessionDate,
            String symbol,
            String securityId,
            TradeSide side,
            PaperState state,
            double predictedProbability,
            double actualLeverage,
            int quantity,
            double entryPrice,
            double stopLoss,
            double targetPrice,
            double exitPrice,
            String outcome,
            double grossPnlInr,
            double totalChargesInr,
            double netPnlInr,
            String rejectionReason,
            Instant openedAt,
            Instant closedAt
    ) {}

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final double MIN_PROBABILITY = 0.50;
    private static final LocalTime ENTRY_START = LocalTime.of(9, 30);
    private static final LocalTime ENTRY_END = LocalTime.of(11, 30);
    private static final LocalTime HARD_CUTOFF = LocalTime.of(15, 5);
    private static final double MAX_SPREAD_PCT = 0.25;

    private final FunnelProperties properties;
    private final DhanMarginService marginService;
    private final NseChargeCalculator chargeCalculator;
    private final TargetFirstProbabilityService probabilityService;

    private final AtomicReference<TrainedModel> activeModel = new AtomicReference<>();
    private final AtomicReference<PaperTradeRecord> openTrade = new AtomicReference<>();
    private final AtomicReference<LocalDate> lastTradedDate = new AtomicReference<>();
    private final List<PaperTradeRecord> tradeHistory = new CopyOnWriteArrayList<>();
    private boolean trailActivated = false;

    public PaperTradeService(
            FunnelProperties properties,
            DhanMarginService marginService,
            NseChargeCalculator chargeCalculator,
            TargetFirstProbabilityService probabilityService
    ) {
        this.properties = properties;
        this.marginService = marginService;
        this.chargeCalculator = chargeCalculator;
        this.probabilityService = probabilityService;
    }

    public void setActiveModel(TrainedModel model) {
        activeModel.set(model);
    }

    public TrainedModel getActiveModel() {
        return activeModel.get();
    }

    /**
     * Evaluates candidate setups for the current session and opens at most 1 paper trade/day
     * for the highest-probability candidate with P(Target First) > 0.45.
     */
    public synchronized PaperTradeRecord evaluateAndOpenBest(List<PaperCandidate> candidates, LocalDate today, LocalTime nowIst) {
        if (openTrade.get() != null) {
            return rejectedRecord(today, "NONE", "Position already open for session");
        }
        if (today.equals(lastTradedDate.get())) {
            return rejectedRecord(today, "NONE", "Max 1 trade/day already executed for " + today);
        }
        if (nowIst.isBefore(ENTRY_START) || !nowIst.isBefore(ENTRY_END)) {
            return rejectedRecord(today, "NONE", "Outside morning entry window (09:30-11:30 IST)");
        }
        TrainedModel model = activeModel.get();
        if (model == null) {
            return rejectedRecord(today, "NONE", "Probability model not trained/loaded");
        }
        if (candidates == null || candidates.isEmpty()) {
            return rejectedRecord(today, "NONE", "No candidates supplied");
        }

        PaperCandidate bestCandidate = null;
        double bestProb = -1.0;
        for (PaperCandidate c : candidates) {
            if (c.side() == TradeSide.NONE || c.liveQuote() == null) continue;
            double prob = model.predictProbability(c.features());
            if (prob > MIN_PROBABILITY && prob > bestProb) {
                bestProb = prob;
                bestCandidate = c;
            }
        }
        if (bestCandidate == null) {
            return rejectedRecord(today, "NONE", "No candidate exceeded P(Target First) > 0.50");
        }

        DhanQuote q = bestCandidate.liveQuote();
        if (q.spreadPct() > MAX_SPREAD_PCT) {
            return rejectedRecord(today, bestCandidate.symbol(),
                    String.format("Spread %.2f%% > %.2f%% limit", q.spreadPct(), MAX_SPREAD_PCT));
        }

        // Realistic fill: Long buys at bestAsk, Short sells at bestBid
        double execEntry = bestCandidate.side() == TradeSide.LONG
                ? (q.bestAsk() > 0 ? q.bestAsk() : q.ltp())
                : (q.bestBid() > 0 ? q.bestBid() : q.ltp());
        if (execEntry <= 0) {
            return rejectedRecord(today, bestCandidate.symbol(), "Invalid executable bid/ask price");
        }

        // Verify live DhanHQ MIS margin & available balance
        FundLimitSnapshot funds = marginService.fetchFundLimit();
        double usableMargin = funds.valid() ? funds.safeUsableMargin() : 0.0;
        if (usableMargin <= 0) {
            return rejectedRecord(today, bestCandidate.symbol(), "Dhan fundlimit unavailable or <= 0");
        }

        String txnType = bestCandidate.side() == TradeSide.LONG ? "BUY" : "SELL";
        MarginResult margin = marginService.checkIntradayMargin(
                bestCandidate.symbol(), bestCandidate.securityId(), execEntry, txnType, usableMargin);
        if (!margin.isEligible() || margin.maxPermittedQty() <= 0) {
            return rejectedRecord(today, bestCandidate.symbol(),
                    "Margin ineligible (" + margin.status() + "): " + margin.errorMessage());
        }

        // Risk-based position sizing capped by live MIS margin
        var cfg = properties.getChampion();
        double slFrac = cfg.getStopLossPct() / 100.0;
        double tpFrac = cfg.getTargetPct() / 100.0;
        double stopLoss = round2(bestCandidate.side() == TradeSide.LONG ? execEntry * (1.0 - slFrac) : execEntry * (1.0 + slFrac));
        double targetPrice = round2(bestCandidate.side() == TradeSide.LONG ? execEntry * (1.0 + tpFrac) : execEntry * (1.0 - tpFrac));
        double riskPerShare = Math.abs(execEntry - stopLoss);
        double riskBudget = properties.getCapitalInr() * (properties.getRiskPerTradePct() / 100.0);
        int riskQty = riskPerShare > 0 ? (int) Math.floor(riskBudget / riskPerShare) : 0;
        int finalQty = Math.min(riskQty, margin.maxPermittedQty());
        if (finalQty <= 0) {
            return rejectedRecord(today, bestCandidate.symbol(), "Computed quantity <= 0 after margin/risk cap");
        }

        PaperTradeRecord opened = new PaperTradeRecord(
                "PAPER-" + today + "-" + bestCandidate.symbol(),
                today,
                bestCandidate.symbol(),
                bestCandidate.securityId(),
                bestCandidate.side(),
                PaperState.OPEN,
                round4(bestProb),
                margin.actualLeverage(),
                finalQty,
                round2(execEntry),
                stopLoss,
                targetPrice,
                0.0,
                "OPEN",
                0.0,
                0.0,
                0.0,
                null,
                Instant.now(),
                null
        );
        openTrade.set(opened);
        lastTradedDate.set(today);
        trailActivated = false;
        return opened;
    }

    /**
     * Updates the open paper trade against live bid/ask quotes:
     * - Long exits at bestBid; Short exits at bestAsk.
     * - Enforces configured TP/SL barriers (default +1.5% / -0.5%), optional delayed trail
     *   (default: move SL to +0.10% once +1.00% MFE is hit), and 15:05 IST hard square-off.
     */
    public synchronized PaperTradeRecord onLiveQuote(DhanQuote quote, LocalTime nowIst) {
        PaperTradeRecord current = openTrade.get();
        if (current == null || quote == null || !current.securityId().equals(quote.securityId())) {
            return current;
        }

        double exitQuote = current.side() == TradeSide.LONG
                ? (quote.bestBid() > 0 ? quote.bestBid() : quote.ltp())
                : (quote.bestAsk() > 0 ? quote.bestAsk() : quote.ltp());
        if (exitQuote <= 0) return current;

        double stopLoss = current.stopLoss();
        boolean slHit = current.side() == TradeSide.LONG ? exitQuote <= stopLoss : exitQuote >= stopLoss;
        boolean targetHit = current.side() == TradeSide.LONG ? exitQuote >= current.targetPrice() : exitQuote <= current.targetPrice();
        boolean cutoffHit = !nowIst.isBefore(HARD_CUTOFF);

        if (slHit || targetHit || cutoffHit) {
            String outcome = slHit ? (trailActivated ? "TRAIL_SL_HIT" : "SL_HIT")
                    : (targetHit ? "TARGET_HIT" : "TIME_EXIT_1505");
            return closePosition(current, exitQuote, outcome);
        }

        var cfg = properties.getChampion();
        if (cfg.isTrailEnabled() && !trailActivated && cfg.getTrailTriggerPct() > 0) {
            boolean isLong = current.side() == TradeSide.LONG;
            double trailTriggerPx = isLong
                    ? current.entryPrice() * (1.0 + cfg.getTrailTriggerPct() / 100.0)
                    : current.entryPrice() * (1.0 - cfg.getTrailTriggerPct() / 100.0);
            if (isLong ? exitQuote >= trailTriggerPx : exitQuote <= trailTriggerPx) {
                double newSl = round2(isLong
                        ? current.entryPrice() * (1.0 + cfg.getTrailNewSlPct() / 100.0)
                        : current.entryPrice() * (1.0 - cfg.getTrailNewSlPct() / 100.0));
                boolean tightens = isLong ? newSl > current.stopLoss() : newSl < current.stopLoss();
                if (tightens) {
                    trailActivated = true;
                    PaperTradeRecord trailed = new PaperTradeRecord(
                            current.tradeId(), current.sessionDate(), current.symbol(), current.securityId(),
                            current.side(), current.state(), current.predictedProbability(), current.actualLeverage(),
                            current.quantity(), current.entryPrice(), newSl, current.targetPrice(),
                            current.exitPrice(), current.outcome(), current.grossPnlInr(),
                            current.totalChargesInr(), current.netPnlInr(), current.rejectionReason(),
                            current.openedAt(), current.closedAt()
                    );
                    openTrade.set(trailed);
                    return trailed;
                }
            }
        }
        return current;
    }

    public synchronized PaperTradeRecord forceSquareOff(double exitPrice, String reason) {
        PaperTradeRecord current = openTrade.get();
        if (current == null) return null;
        return closePosition(current, exitPrice > 0 ? exitPrice : current.entryPrice(), reason != null ? reason : "MANUAL_SQUAREOFF");
    }

    private PaperTradeRecord closePosition(PaperTradeRecord current, double exitPrice, String outcome) {
        double buyPrice = current.side() == TradeSide.LONG ? current.entryPrice() : exitPrice;
        double sellPrice = current.side() == TradeSide.LONG ? exitPrice : current.entryPrice();
        double capital = properties.getCapitalInr();
        double marginUsed = current.actualLeverage() > 0
                ? (current.entryPrice() * current.quantity()) / current.actualLeverage()
                : capital;

        ChargeBreakdown costs = chargeCalculator.calculate(
                new ChargeRequest(
                        current.symbol(), current.quantity(), BigDecimal.valueOf(buyPrice),
                        current.quantity(), BigDecimal.valueOf(sellPrice),
                        ProductType.MIS, Exchange.NSE, 1, 1, BigDecimal.ZERO
                ),
                BigDecimal.valueOf(capital),
                BigDecimal.valueOf(marginUsed)
        );

        PaperTradeRecord closed = new PaperTradeRecord(
                current.tradeId(), current.sessionDate(), current.symbol(), current.securityId(),
                current.side(), PaperState.CLOSED, current.predictedProbability(), current.actualLeverage(),
                current.quantity(), current.entryPrice(), current.stopLoss(), current.targetPrice(),
                round2(exitPrice), outcome,
                costs.grossPnl().doubleValue(),
                costs.totalTransactionCosts().doubleValue(),
                costs.netRealisedPnl().doubleValue(),
                null, current.openedAt(), Instant.now()
        );
        openTrade.set(null);
        trailActivated = false;
        tradeHistory.add(closed);
        return closed;
    }

    public synchronized boolean isTrailActivated() {
        return trailActivated;
    }

    public PaperTradeRecord getOpenTrade() {
        return openTrade.get();
    }

    public List<PaperTradeRecord> getTradeHistory() {
        return Collections.unmodifiableList(new ArrayList<>(tradeHistory));
    }

    private static PaperTradeRecord rejectedRecord(LocalDate date, String symbol, String reason) {
        return new PaperTradeRecord(
                "REJECTED-" + date + "-" + symbol, date, symbol, "", TradeSide.NONE,
                PaperState.REJECTED, 0.0, 0.0, 0, 0.0, 0.0, 0.0, 0.0,
                "REJECTED", 0.0, 0.0, 0.0, reason, Instant.now(), Instant.now()
        );
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }
}

