package com.catalyst.terminal.service.funnel;

import com.catalyst.terminal.config.FunnelProperties;
import com.catalyst.terminal.config.TraderDhanProperties;
import com.catalyst.terminal.model.funnel.Candle;
import com.catalyst.terminal.model.funnel.SwingTradeResult;
import com.catalyst.terminal.service.dhan.DhanAuthService;
import com.catalyst.terminal.service.dhan.DhanInstrumentService;
import com.catalyst.terminal.service.dhan.DhanMarketGateway;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class SwingBacktestServiceTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private SwingBacktestService createService() {
        FunnelProperties fp = new FunnelProperties();
        TraderDhanProperties dp = new TraderDhanProperties();
        ObjectMapper om = new ObjectMapper();
        DhanAuthService auth = new DhanAuthService(dp, HttpClient::newHttpClient, om);
        DhanInstrumentService inst = new DhanInstrumentService(dp, HttpClient::newHttpClient);
        DhanMarketGateway gw = new DhanMarketGateway(auth, HttpClient::newHttpClient, om);
        return new SwingBacktestService(fp, inst, gw);
    }

    @Test
    void weeklyResamplingHasZeroLookahead() {
        // 22 weeks of Mon-Fri bars, with a massive spike on Thursday & Friday of week 22
        List<Candle> daily = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 6, 1); // Monday
        for (int w = 0; w < 22; w++) {
            for (int day = 0; day < 5; day++) {
                LocalDate cur = d.plusWeeks(w).plusDays(day);
                double close = 100.0 + w;
                double high = close + 1.0;
                long vol = 100_000L;
                if (w == 21 && day >= 3) { // Thursday & Friday spike
                    close = 250.0;
                    high = 260.0;
                    vol = 9_000_000L;
                }
                daily.add(candle(cur, close - 0.5, high, close - 1.0, close, vol));
            }
        }

        // Evaluate at Wednesday of week 22 (index = 21*5 + 2 = 107)
        int wedIdx = 21 * 5 + 2;
        List<Candle> weeklyWed = SwingBacktestService.resampleWeeklyZeroLookahead(daily, wedIdx);
        assertEquals(22, weeklyWed.size());
        Candle partialWeek = weeklyWed.get(weeklyWed.size() - 1);
        assertEquals(121.0, partialWeek.close(), 0.01);
        assertEquals(122.0, partialWeek.high(), 0.01);
        assertEquals(300_000L, partialWeek.volume());
    }

    @Test
    void breaksOut60DayHighRetestsBooksTranche1TrailsEma10AndDeductsFriction() {
        SwingBacktestService svc = createService();
        List<LocalDate> tradingDays = generateWeekdays(LocalDate.of(2026, 5, 4), 130);
        List<Candle> daily = new ArrayList<>();
        Map<LocalDate, SwingBacktestService.NiftyContext> nifty = new HashMap<>();

        // 115 warm-up trading days (23 weeks): steadily rising from 80 -> 99.5, max high capped at 100.0
        for (int i = 0; i < 115; i++) {
            double c = 80.0 + (19.5 * i / 114.0);
            double h = Math.min(100.0, c + 0.5);
            daily.add(candle(tradingDays.get(i), c - 0.3, h, c - 0.6, c, 100_000L));
            nifty.put(tradingDays.get(i), new SwingBacktestService.NiftyContext(24000.0, 23800.0, 0.1));
        }

        // Day 115: Breakout above 60d high (100.0) on >= 1.5x volume
        daily.add(candle(tradingDays.get(115), 100.0, 104.5, 99.8, 104.0, 200_000L));
        nifty.put(tradingDays.get(115), new SwingBacktestService.NiftyContext(24020.0, 23800.0, 0.1));

        // Day 116: Day +1 pullback stays above 101.5 shelf (no retest yet)
        daily.add(candle(tradingDays.get(116), 103.5, 104.0, 101.8, 102.0, 90_000L));
        nifty.put(tradingDays.get(116), new SwingBacktestService.NiftyContext(24030.0, 23800.0, 0.1));

        // Day 117: Day +2 retest! Low 101.0 <= 101.5, Close 103.0 >= 100.0, +0.98% > Nifty +0.1%
        daily.add(candle(tradingDays.get(117), 102.0, 103.2, 101.0, 103.0, 120_000L));
        nifty.put(tradingDays.get(117), new SwingBacktestService.NiftyContext(24050.0, 23800.0, 0.1));

        // Day 118: Hits Tranche 1 target (entry=103.0, sl=98.5, t1=min(109.18, 112.0)=109.18)
        daily.add(candle(tradingDays.get(118), 103.5, 110.0, 103.2, 109.5, 180_000L));
        nifty.put(tradingDays.get(118), new SwingBacktestService.NiftyContext(24100.0, 23800.0, 0.2));

        // Day 119-120: Consolidates around 110 so 10-EMA rises above 104.5
        daily.add(candle(tradingDays.get(119), 109.5, 111.0, 108.5, 110.5, 110_000L));
        nifty.put(tradingDays.get(119), new SwingBacktestService.NiftyContext(24110.0, 23800.0, 0.1));
        daily.add(candle(tradingDays.get(120), 110.0, 111.5, 109.0, 110.5, 100_000L));
        nifty.put(tradingDays.get(120), new SwingBacktestService.NiftyContext(24120.0, 23800.0, 0.1));

        // Day 121: Closes below 10-EMA (without touching 103.0 breakeven SL) -> trails out Tranche 2
        daily.add(candle(tradingDays.get(121), 108.0, 108.5, 103.1, 103.2, 110_000L));
        nifty.put(tradingDays.get(121), new SwingBacktestService.NiftyContext(24080.0, 23800.0, -0.1));

        LocalDate from = tradingDays.get(115);
        LocalDate to = tradingDays.get(121);
        List<SwingTradeResult> trades = svc.backtestSymbol("TESTSYM", daily, nifty, from, to);

        assertEquals(1, trades.size(), "Expected 1 swing trade");
        SwingTradeResult t = trades.get(0);
        assertEquals(tradingDays.get(115), t.breakoutDate());
        assertEquals(tradingDays.get(117), t.entryDate());
        assertEquals(tradingDays.get(121), t.exitDate());
        assertEquals(103.0, t.entryPrice(), 0.01);
        assertEquals(98.5, t.stopLoss(), 0.01);
        assertEquals(109.18, t.tranche1Target(), 0.01);
        assertEquals(109.18, t.tranche1ExitPrice(), 0.01);
        assertEquals(103.2, t.tranche2ExitPrice(), 0.01);
        assertEquals("BULL", t.niftyRegime());
        assertEquals("T1_PLUS_EMA10_TRAIL", t.exitReason());
        assertTrue(t.frictionCost() > 0);
        assertEquals(t.grossPnl() - t.frictionCost(), t.netPnl(), 0.02);
    }

    @Test
    void rejectsSlDistanceAbove5PctAndFailedRetestBelow97Pct() {
        SwingBacktestService svc = createService();
        List<LocalDate> tradingDays = generateWeekdays(LocalDate.of(2026, 5, 4), 125);

        // Case A: Retest bar has wide intraday wick (Low = 94.0 vs Close = 102.0 => SL dist 7.84% > 5%)
        List<Candle> wideSlBars = new ArrayList<>();
        Map<LocalDate, SwingBacktestService.NiftyContext> nifty = new HashMap<>();
        for (int i = 0; i < 115; i++) {
            double c = 80.0 + (19.5 * i / 114.0);
            wideSlBars.add(candle(tradingDays.get(i), c - 0.3, Math.min(100.0, c + 0.5), c - 0.6, c, 100_000L));
            nifty.put(tradingDays.get(i), new SwingBacktestService.NiftyContext(24000.0, 23800.0, 0.1));
        }
        wideSlBars.add(candle(tradingDays.get(115), 100.0, 104.0, 99.8, 103.5, 200_000L));
        wideSlBars.add(candle(tradingDays.get(116), 102.0, 102.5, 94.0, 102.0, 120_000L)); // SL dist > 5%
        nifty.put(tradingDays.get(115), new SwingBacktestService.NiftyContext(24010.0, 23800.0, 0.1));
        nifty.put(tradingDays.get(116), new SwingBacktestService.NiftyContext(24010.0, 23800.0, 0.0));

        assertTrue(svc.backtestSymbol("WIDESL", wideSlBars, nifty, tradingDays.get(115), tradingDays.get(116)).isEmpty());

        // Case B: Failed retest (Day +1 closes at 96.5 < 97.0 invalidates watch; Day +2 bounce does not trigger)
        List<Candle> failedRetestBars = new ArrayList<>(wideSlBars.subList(0, 116));
        failedRetestBars.add(candle(tradingDays.get(116), 101.0, 101.5, 96.0, 96.5, 110_000L)); // < 97.0 invalidates
        failedRetestBars.add(candle(tradingDays.get(117), 97.0, 102.0, 96.8, 101.5, 120_000L));
        nifty.put(tradingDays.get(117), new SwingBacktestService.NiftyContext(24020.0, 23800.0, 0.1));

        assertTrue(svc.backtestSymbol("FAILEDRETEST", failedRetestBars, nifty, tradingDays.get(115), tradingDays.get(117)).isEmpty());
    }

    @Test
    void blocksRetestEntryInWeakMarketWhenGateEnabledAndAllowsHalfRiskWhenDisabled() {
        List<LocalDate> tradingDays = generateWeekdays(LocalDate.of(2026, 5, 4), 125);
        List<Candle> daily = new ArrayList<>();
        Map<LocalDate, SwingBacktestService.NiftyContext> nifty = new HashMap<>();

        for (int i = 0; i < 115; i++) {
            double c = 80.0 + (19.5 * i / 114.0);
            daily.add(candle(tradingDays.get(i), c - 0.3, Math.min(100.0, c + 0.5), c - 0.6, c, 100_000L));
            nifty.put(tradingDays.get(i), new SwingBacktestService.NiftyContext(24000.0, 23800.0, 0.1));
        }

        // Day 115: Breakout above 60d high (100.0)
        daily.add(candle(tradingDays.get(115), 100.0, 104.5, 99.8, 104.0, 200_000L));
        nifty.put(tradingDays.get(115), new SwingBacktestService.NiftyContext(24020.0, 23800.0, 0.1));

        // Day 116: Day +1 holds above shelf (101.8 low)
        daily.add(candle(tradingDays.get(116), 103.5, 104.0, 101.8, 102.0, 90_000L));
        nifty.put(tradingDays.get(116), new SwingBacktestService.NiftyContext(23750.0, 23800.0, -0.5));

        // Day 117: Day +2 valid retest, but Nifty < 20-EMA (WEAK_MARKET)
        daily.add(candle(tradingDays.get(117), 102.0, 103.2, 101.0, 103.0, 120_000L));
        nifty.put(tradingDays.get(117), new SwingBacktestService.NiftyContext(23650.0, 23800.0, -0.4));

        // Day 118: Follow-through bar
        daily.add(candle(tradingDays.get(118), 103.5, 106.0, 103.0, 105.0, 140_000L));
        nifty.put(tradingDays.get(118), new SwingBacktestService.NiftyContext(23600.0, 23800.0, -0.2));

        LocalDate from = tradingDays.get(115);
        LocalDate to = tradingDays.get(118);

        // 1) Gate enabled (default true): skippedWeakMarketCount == 1, 0 trades
        SwingBacktestService gatedSvc = createService();
        var gatedOut = gatedSvc.backtestSymbolWithMetrics("WEAKGATE", daily, nifty, from, to);
        assertEquals(0, gatedOut.trades().size());
        assertEquals(1, gatedOut.skippedWeakMarketCount());

        // 2) Gate disabled: enters at 0.5% risk (WEAK_MARKET)
        FunnelProperties fpUnblocked = new FunnelProperties();
        fpUnblocked.setSwingBlockWeakMarketEntries(false);
        TraderDhanProperties dp = new TraderDhanProperties();
        ObjectMapper om = new ObjectMapper();
        DhanAuthService auth = new DhanAuthService(dp, HttpClient::newHttpClient, om);
        DhanInstrumentService inst = new DhanInstrumentService(dp, HttpClient::newHttpClient);
        DhanMarketGateway gw = new DhanMarketGateway(auth, HttpClient::newHttpClient, om);
        SwingBacktestService openSvc = new SwingBacktestService(fpUnblocked, inst, gw);

        var openOut = openSvc.backtestSymbolWithMetrics("WEAKGATE", daily, nifty, from, to);
        assertEquals(1, openOut.trades().size());
        assertEquals(0, openOut.skippedWeakMarketCount());
        assertEquals("WEAK_MARKET", openOut.trades().get(0).niftyRegime());
        assertEquals(111, openOut.trades().get(0).qty()); // 0.5% of 100k = 500 / 4.50 SL = 111
    }

    private static List<LocalDate> generateWeekdays(LocalDate start, int count) {
        List<LocalDate> out = new ArrayList<>(count);
        LocalDate d = start;
        while (out.size() < count) {
            if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY) {
                out.add(d);
            }
            d = d.plusDays(1);
        }
        return out;
    }

    private static Candle candle(LocalDate d, double o, double h, double l, double c, long v) {
        long ts = ZonedDateTime.of(d, LocalTime.of(15, 30), IST).toEpochSecond();
        return new Candle(ts, o, h, l, c, v);
    }
}

