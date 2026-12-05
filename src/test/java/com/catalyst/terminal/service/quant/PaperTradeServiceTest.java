package com.catalyst.terminal.service.quant;

import com.catalyst.terminal.config.FunnelProperties;
import com.catalyst.terminal.model.funnel.DhanQuote;
import com.catalyst.terminal.model.funnel.TradeSide;
import com.catalyst.terminal.service.cost.NseChargeCalculator;
import com.catalyst.terminal.service.dhan.DhanMarginService;
import com.catalyst.terminal.service.dhan.DhanMarginService.FundLimitSnapshot;
import com.catalyst.terminal.service.dhan.DhanMarginService.MarginResult;
import com.catalyst.terminal.service.dhan.DhanMarginService.MarginStatus;
import com.catalyst.terminal.service.quant.PaperTradeService.PaperCandidate;
import com.catalyst.terminal.service.quant.PaperTradeService.PaperState;
import com.catalyst.terminal.service.quant.PaperTradeService.PaperTradeRecord;
import com.catalyst.terminal.service.quant.TargetFirstProbabilityService.FeatureVector;
import com.catalyst.terminal.service.quant.TargetFirstProbabilityService.TrainedModel;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PaperTradeServiceTest {

    private PaperTradeService createService(double leverage, int maxQty, double usableMargin) {
        FunnelProperties props = new FunnelProperties();
        props.setCapitalInr(100000);
        props.setRiskPerTradePct(1.0);

        DhanMarginService stubMargin = new DhanMarginService(null) {
            @Override
            public FundLimitSnapshot fetchFundLimit() {
                return new FundLimitSnapshot(usableMargin / 0.9, usableMargin / 0.9, usableMargin / 0.9, usableMargin, Instant.now(), true);
            }

            @Override
            public MarginResult checkIntradayMargin(String symbol, String securityId, double price, String txnType, double availMargin) {
                return new MarginResult(symbol, securityId, "INTRADAY", price * 100, (price * 100) / leverage,
                        leverage, maxQty, Instant.now(), MarginStatus.VERIFIED, null);
            }
        };

        PaperTradeService svc = new PaperTradeService(props, stubMargin, new NseChargeCalculator(), new TargetFirstProbabilityService());
        // High bias model so P(Target First) > 0.45 deterministically
        svc.setActiveModel(new TrainedModel(
                new double[]{0.5, 0.2, 0.0, 0.0, 0.0, 0.0, 0.0},
                0.8,
                new double[]{2.0, 2.0, 1.0, 0.1, 0.1, 30.0, 1.0},
                new double[]{1.0, 1.0, 1.0, 1.0, 1.0, 30.0, 1.0},
                100, 0.65
        ));
        return svc;
    }

    private static DhanQuote quote(String secId, double ltp, double bid, double ask) {
        double spreadPct = ((ask - bid) / ltp) * 100.0;
        return new DhanQuote(secId, "NSE_EQ", ltp, ltp, 100000, ltp, ltp, ltp, ltp,
                5000, 5000, bid, ask, spreadPct, ltp * 1.1, ltp * 0.9, Instant.now());
    }

    @Test
    void enforcesMaxOneTradePerDayAndLiveBidAskFills() {
        PaperTradeService svc = createService(4.0, 1000, 90000.0);
        LocalDate today = LocalDate.of(2026, 12, 4);

        PaperCandidate cand = new PaperCandidate("RVNL", "9552", TradeSide.LONG,
                new FeatureVector(2.8, 2.5, 0.8, 0.2, 0.1, 25.0, 1.0),
                quote("9552", 200.00, 199.95, 200.10));

        // Long enters at bestAsk (200.10), not LTP (200.00)
        PaperTradeRecord opened = svc.evaluateAndOpenBest(List.of(cand), today, LocalTime.of(9, 45));
        assertEquals(PaperState.OPEN, opened.state());
        assertEquals(200.10, opened.entryPrice());
        assertEquals(4.0, opened.actualLeverage());
        assertTrue(opened.predictedProbability() > 0.50);

        // +0.5% move stays OPEN with original SL (no premature trail)
        PaperTradeRecord mid = svc.onLiveQuote(quote("9552", 201.20, 201.15, 201.25), LocalTime.of(10, 15));
        assertEquals(PaperState.OPEN, mid.state());
        assertEquals(opened.stopLoss(), mid.stopLoss());
        assertFalse(svc.isTrailActivated());

        // +1.0% MFE reached -> stays OPEN, SL ratchets to +0.10% (200.30)
        PaperTradeRecord trailed = svc.onLiveQuote(quote("9552", 202.20, 202.15, 202.25), LocalTime.of(10, 30));
        assertEquals(PaperState.OPEN, trailed.state());
        assertTrue(svc.isTrailActivated());
        assertEquals(200.30, trailed.stopLoss());

        // +1.5% target reached at bestBid (203.15 >= 203.10) -> CLOSED with exact MIS net P&L
        PaperTradeRecord closed = svc.onLiveQuote(quote("9552", 203.20, 203.15, 203.25), LocalTime.of(10, 45));
        assertEquals(PaperState.CLOSED, closed.state());
        assertEquals("TARGET_HIT", closed.outcome());
        assertTrue(closed.netPnlInr() > 0);
        assertTrue(closed.totalChargesInr() > 40.0);

        // Second trade on same day is blocked
        PaperTradeRecord second = svc.evaluateAndOpenBest(List.of(cand), today, LocalTime.of(11, 0));
        assertEquals(PaperState.REJECTED, second.state());
        assertTrue(second.rejectionReason().contains("Max 1 trade/day"));
    }

    @Test
    void delayedTrailTriggersAtOnePercentAndExitsWithTrailSlHitOnPullback() {
        PaperTradeService svc = createService(4.0, 1000, 90000.0);
        LocalDate today = LocalDate.of(2026, 12, 5);
        PaperCandidate cand = new PaperCandidate("RVNL", "9552", TradeSide.LONG,
                new FeatureVector(2.8, 2.5, 0.8, 0.2, 0.1, 25.0, 1.0),
                quote("9552", 200.00, 199.95, 200.00));

        PaperTradeRecord opened = svc.evaluateAndOpenBest(List.of(cand), today, LocalTime.of(9, 35));
        assertEquals(199.00, opened.stopLoss());
        assertEquals(203.00, opened.targetPrice());

        // +1.00% hit at bestBid (202.00) -> SL moves to +0.10% (200.20)
        PaperTradeRecord trailed = svc.onLiveQuote(quote("9552", 202.05, 202.00, 202.05), LocalTime.of(10, 0));
        assertEquals(PaperState.OPEN, trailed.state());
        assertEquals(200.20, trailed.stopLoss());
        assertTrue(svc.isTrailActivated());

        // Pulls back to 200.20 -> closes with TRAIL_SL_HIT
        PaperTradeRecord closed = svc.onLiveQuote(quote("9552", 200.20, 200.18, 200.22), LocalTime.of(10, 20));
        assertEquals(PaperState.CLOSED, closed.state());
        assertEquals("TRAIL_SL_HIT", closed.outcome());
        assertFalse(svc.isTrailActivated());
    }

    @Test
    void delayedTrailWorksForShortPosition() {
        PaperTradeService svc = createService(4.0, 1000, 90000.0);
        LocalDate today = LocalDate.of(2026, 12, 6);
        PaperCandidate cand = new PaperCandidate("RVNL", "9552", TradeSide.SHORT,
                new FeatureVector(2.8, 2.5, 0.8, -0.2, -0.1, 25.0, 0.0),
                quote("9552", 200.00, 200.00, 200.05));

        PaperTradeRecord opened = svc.evaluateAndOpenBest(List.of(cand), today, LocalTime.of(9, 35));
        assertEquals(201.00, opened.stopLoss());
        assertEquals(197.00, opened.targetPrice());

        // -0.75% move -> stays OPEN at original SL
        PaperTradeRecord mid = svc.onLiveQuote(quote("9552", 198.50, 198.45, 198.50), LocalTime.of(9, 50));
        assertEquals(201.00, mid.stopLoss());
        assertFalse(svc.isTrailActivated());

        // -1.00% move (bestAsk <= 198.00) -> SL tightens to 199.80 (-0.10% profit lock)
        PaperTradeRecord trailed = svc.onLiveQuote(quote("9552", 197.95, 197.90, 198.00), LocalTime.of(10, 5));
        assertEquals(PaperState.OPEN, trailed.state());
        assertEquals(199.80, trailed.stopLoss());
        assertTrue(svc.isTrailActivated());

        // Pulls back to 199.82 >= 199.80 -> TRAIL_SL_HIT
        PaperTradeRecord closed = svc.onLiveQuote(quote("9552", 199.80, 199.78, 199.82), LocalTime.of(10, 25));
        assertEquals(PaperState.CLOSED, closed.state());
        assertEquals("TRAIL_SL_HIT", closed.outcome());
    }
}

