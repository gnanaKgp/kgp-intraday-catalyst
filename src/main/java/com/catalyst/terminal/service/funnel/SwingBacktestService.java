package com.catalyst.terminal.service.funnel;

import com.catalyst.terminal.config.FunnelProperties;
import com.catalyst.terminal.model.funnel.*;
import com.catalyst.terminal.service.dhan.DhanInstrumentService;
import com.catalyst.terminal.service.dhan.DhanMarketGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

/**
 * Phase 1 Decoupled EOD Swing Backtest Engine:
 * Weekly 20-MA + Daily 60-Day High Breakout & Retest with Zero-Lookahead indicators,
 * Nifty 50 Relative Strength & Regime sizing, Two-Tranche exits, and CNC delivery friction.
 */
@Service
public class SwingBacktestService {

    private static final Logger log = LoggerFactory.getLogger(SwingBacktestService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int WARMUP_CALENDAR_DAYS = 230; // ~150+ trading days
    private static final int DEFAULT_SAMPLE_SIZE = 40;

    private static final List<String> FALLBACK_NIFTY_SAMPLE = List.of(
            "RELIANCE", "TCS", "HDFCBANK", "ICICIBANK", "INFY", "SBIN", "BHARTIARTL", "LT", "AXISBANK", "KOTAKBANK",
            "ITC", "BAJFINANCE", "MARUTI", "SUNPHARMA", "TITAN", "TATAMOTORS", "NTPC", "POWERGRID", "ULTRACEMCO", "ASIANPAINT",
            "HAL", "BEL", "RVNL", "TRENT", "DIXON", "POLYCAB", "PERSISTENT", "COFORGE", "BHEL", "IRCTC"
    );

    private final FunnelProperties funnelProperties;
    private final DhanInstrumentService instrumentService;
    private final DhanMarketGateway marketGateway;

    public SwingBacktestService(
            FunnelProperties funnelProperties,
            DhanInstrumentService instrumentService,
            DhanMarketGateway marketGateway
    ) {
        this.funnelProperties = funnelProperties;
        this.instrumentService = instrumentService;
        this.marketGateway = marketGateway;
    }

    public SwingBacktestSummary runSwingBacktest(SwingBacktestRequest request) {
        LocalDate to = request != null && request.toDate() != null ? request.toDate() : LocalDate.now(IST);
        LocalDate from = request != null && request.fromDate() != null ? request.fromDate() : to.minusDays(90);
        if (from.isAfter(to)) {
            LocalDate tmp = from;
            from = to;
            to = tmp;
        }

        List<String> symbols = resolveSymbols(request != null ? request.symbols() : null);
        LocalDate fetchFrom = from.minusDays(WARMUP_CALENDAR_DAYS);

        List<Candle> niftyDaily = marketGateway.fetchDailyCandles(
                DhanInstrumentService.NIFTY_50_SEC_ID, "IDX_I", "INDEX", fetchFrom, to
        );
        Map<LocalDate, NiftyContext> niftyMap = buildNiftyContextMap(niftyDaily);

        List<SwingTradeResult> allTrades = new ArrayList<>();
        int evaluatedCount = 0;
        int skippedWeakMarketTotal = 0;

        for (String symbol : symbols) {
            Optional<String> secIdOpt = instrumentService.getSecurityId(symbol);
            if (secIdOpt.isEmpty()) continue;

            List<Candle> daily = marketGateway.fetchDailyCandles(secIdOpt.get(), "NSE_EQ", "EQUITY", fetchFrom, to);
            if (daily.size() < 65) continue;

            evaluatedCount++;
            SymbolBacktestOutcome outcome = backtestSymbolWithMetrics(symbol, daily, niftyMap, from, to);
            allTrades.addAll(outcome.trades());
            skippedWeakMarketTotal += outcome.skippedWeakMarketCount();
        }

        allTrades.sort(Comparator.comparing(SwingTradeResult::entryDate).thenComparing(SwingTradeResult::symbol));

        String csvFilename = String.format("nse-swing-backtest-%s-to-%s.csv", from, to);
        SwingBacktestSummary summary = buildSummary(from, to, evaluatedCount, skippedWeakMarketTotal, allTrades, csvFilename);
        writeCsvToDisk(csvFilename, summary);
        return summary;
    }

    List<SwingTradeResult> backtestSymbol(
            String symbol,
            List<Candle> dailyBars,
            Map<LocalDate, NiftyContext> niftyMap,
            LocalDate fromDate,
            LocalDate toDate
    ) {
        return backtestSymbolWithMetrics(symbol, dailyBars, niftyMap, fromDate, toDate).trades();
    }

    SymbolBacktestOutcome backtestSymbolWithMetrics(
            String symbol,
            List<Candle> dailyBars,
            Map<LocalDate, NiftyContext> niftyMap,
            LocalDate fromDate,
            LocalDate toDate
    ) {
        if (dailyBars == null || dailyBars.size() < 65) {
            return new SymbolBacktestOutcome(List.of(), 0);
        }
        double[] ema10 = computeEmaSeries(dailyBars, 10);
        double[] ema20 = computeEmaSeries(dailyBars, 20);
        double capital = funnelProperties.getSwingAccountCapital() > 0
                ? funnelProperties.getSwingAccountCapital()
                : funnelProperties.getCapitalInr();
        double costPct = Math.max(0.0, funnelProperties.getSwingRoundTripCostPct());

        List<SwingTradeResult> trades = new ArrayList<>();
        int skippedWeakMarketCount = 0;
        State state = State.IDLE;
        double breakoutLevel = 0.0;
        int breakoutDayIndex = -1;
        LocalDate breakoutDate = null;

        int i = 60;
        while (i < dailyBars.size()) {
            Candle bar = dailyBars.get(i);
            LocalDate barDate = toIstDate(bar);

            if (barDate.isAfter(toDate)) {
                break;
            }

            if (state == State.BREAKOUT_WATCH) {
                if (bar.close() < breakoutLevel * 0.97 || (i - breakoutDayIndex) > 5) {
                    state = State.IDLE;
                    // Fall through so this bar can still be evaluated as a fresh IDLE bar if applicable
                } else if (!barDate.isBefore(fromDate) && (i - breakoutDayIndex) >= 1) {
                    boolean touchedShelf = bar.low() <= breakoutLevel * 1.015;
                    boolean defendedClose = bar.close() >= breakoutLevel;

                    Candle prevBar = dailyBars.get(i - 1);
                    double stockChgPct = prevBar.close() > 0
                            ? ((bar.close() - prevBar.close()) / prevBar.close()) * 100.0
                            : 0.0;
                    NiftyContext nifty = niftyMap.get(barDate);
                    boolean outperformedNifty = nifty == null || stockChgPct > nifty.dayChgPct();

                    if (touchedShelf && defendedClose && outperformedNifty) {
                        String regime = (nifty == null || nifty.close() > nifty.ema20()) ? "BULL" : "WEAK_MARKET";
                        if ("WEAK_MARKET".equals(regime) && funnelProperties.isSwingBlockWeakMarketEntries()) {
                            skippedWeakMarketCount++;
                            i++;
                            continue;
                        }
                        double entryPrice = bar.close();
                        double sl = Math.min(bar.low(), breakoutLevel * 0.985);
                        double slDist = entryPrice - sl;
                        double slDistPct = entryPrice > 0 ? slDist / entryPrice : 1.0;

                        if (slDist > 0 && slDistPct <= 0.05) {
                            double riskPct = "WEAK_MARKET".equals(regime) ? 0.5 : 1.0;
                            double riskInr = capital * (riskPct / 100.0);
                            int riskQty = (int) Math.floor(riskInr / slDist);
                            int maxNotionalQty = (int) Math.floor((capital * 0.25) / entryPrice);
                            int qty = Math.min(riskQty, maxNotionalQty);

                            if (qty > 0) {
                                TradeSimulation sim = simulateTwoTrancheExit(
                                        symbol, breakoutDate, barDate, entryPrice, sl, qty,
                                        regime, costPct, dailyBars, i, ema10, toDate
                                );
                                trades.add(sim.result());
                                state = State.IDLE;
                                i = sim.exitIndex() + 1;
                                continue;
                            }
                        }
                        state = State.IDLE;
                    }
                    i++;
                    continue;
                } else {
                    i++;
                    continue;
                }
            }

            // State == IDLE: check breakout conditions on day i (allow watch up to 5 bars before fromDate)
            if (!barDate.isBefore(fromDate.minusDays(10))) {
                List<Candle> weekly = resampleWeeklyZeroLookahead(dailyBars, i);
                if (weekly.size() >= 21) {
                    double wClose = weekly.get(weekly.size() - 1).close();
                    double wma20 = computeWeeklySma20(weekly, weekly.size() - 1);
                    double prevWma20 = computeWeeklySma20(weekly, weekly.size() - 2);

                    boolean weeklyOk = wClose > wma20 && wma20 > prevWma20;
                    boolean dailyEmaOk = bar.close() > ema20[i] && ema20[i] > ema20[i - 1];

                    double prior60High = 0.0;
                    for (int k = i - 60; k < i; k++) {
                        prior60High = Math.max(prior60High, dailyBars.get(k).high());
                    }
                    double volSum20 = 0.0;
                    for (int k = i - 20; k < i; k++) {
                        volSum20 += dailyBars.get(k).volume();
                    }
                    double avgVol20 = volSum20 / 20.0;

                    if (weeklyOk && dailyEmaOk && prior60High > 0
                            && bar.close() > prior60High
                            && avgVol20 > 0 && bar.volume() >= 1.5 * avgVol20) {
                        state = State.BREAKOUT_WATCH;
                        breakoutLevel = prior60High;
                        breakoutDayIndex = i;
                        breakoutDate = barDate;
                    }
                }
            }
            i++;
        }

        return new SymbolBacktestOutcome(trades, skippedWeakMarketCount);
    }

    private TradeSimulation simulateTwoTrancheExit(
            String symbol,
            LocalDate breakoutDate,
            LocalDate entryDate,
            double entryPrice,
            double sl,
            int qty,
            String niftyRegime,
            double costPct,
            List<Candle> dailyBars,
            int entryIndex,
            double[] ema10,
            LocalDate toDate
    ) {
        double slDist = entryPrice - sl;
        double t1Target = Math.min(entryPrice * 1.06, entryPrice + 2.0 * slDist);
        int t1Qty = qty >= 2 ? qty / 2 : qty;
        int t2Qty = qty - t1Qty;

        boolean t1Booked = false;
        double activeSl = sl;
        double t1Exit = 0.0;
        double t2Exit = 0.0;
        double bestHigh = entryPrice;
        double worstLow = entryPrice;
        String exitReason = "EOD_EXIT";
        int exitIndex = entryIndex;
        LocalDate exitDate = entryDate;

        for (int j = entryIndex + 1; j < dailyBars.size(); j++) {
            Candle bar = dailyBars.get(j);
            LocalDate d = toIstDate(bar);
            if (d.isAfter(toDate)) {
                break;
            }
            exitIndex = j;
            exitDate = d;
            bestHigh = Math.max(bestHigh, bar.high());
            worstLow = Math.min(worstLow, bar.low());

            if (!t1Booked) {
                if (bar.low() <= activeSl) {
                    t1Exit = activeSl;
                    t2Exit = activeSl;
                    exitReason = "INITIAL_SL_HIT";
                    break;
                }
                if (bar.high() >= t1Target) {
                    t1Exit = t1Target;
                    t1Booked = true;
                    activeSl = entryPrice; // move remaining 50% SL to breakeven
                    if (t2Qty == 0) {
                        t2Exit = t1Target;
                        exitReason = "TRANCHE1_FULL_EXIT";
                        break;
                    }
                }
            } else {
                if (bar.low() <= activeSl) {
                    t2Exit = activeSl;
                    exitReason = "T1_PLUS_BREAKEVEN_SL";
                    break;
                }
                if (bar.close() < ema10[j]) {
                    t2Exit = bar.close();
                    exitReason = "T1_PLUS_EMA10_TRAIL";
                    break;
                }
            }

            if (j == dailyBars.size() - 1 || (j + 1 < dailyBars.size() && toIstDate(dailyBars.get(j + 1)).isAfter(toDate))) {
                if (!t1Booked) {
                    t1Exit = bar.close();
                    t2Exit = bar.close();
                    exitReason = "EOD_EXIT";
                } else {
                    t2Exit = bar.close();
                    exitReason = "T1_PLUS_EOD_EXIT";
                }
                break;
            }
        }

        if (exitIndex == entryIndex) {
            t1Exit = entryPrice;
            t2Exit = entryPrice;
        }

        double avgExit = ((t1Qty * t1Exit) + (t2Qty * t2Exit)) / qty;
        double grossPnl = (avgExit - entryPrice) * qty;
        double frictionCost = ((entryPrice + avgExit) / 2.0) * qty * (costPct / 100.0);
        double netPnl = grossPnl - frictionCost;
        double initialRiskInr = slDist * qty;
        double rMultiple = initialRiskInr > 0 ? netPnl / initialRiskInr : 0.0;
        double mfePct = entryPrice > 0 ? ((bestHigh - entryPrice) / entryPrice) * 100.0 : 0.0;
        double maePct = entryPrice > 0 ? ((worstLow - entryPrice) / entryPrice) * 100.0 : 0.0;

        SwingTradeResult result = new SwingTradeResult(
                symbol,
                breakoutDate,
                entryDate,
                exitDate,
                round2(entryPrice),
                round2(sl),
                round2(t1Target),
                qty,
                round2(t1Exit),
                round2(t2Exit),
                round2(grossPnl),
                round2(frictionCost),
                round2(netPnl),
                round2(rMultiple),
                round2(mfePct),
                round2(maePct),
                niftyRegime,
                exitReason
        );
        return new TradeSimulation(result, exitIndex);
    }

    /**
     * Strictly zero-lookahead weekly resampling from daily bars [0 .. endIndexInclusive].
     * All prior weeks are complete; the current week includes only daily bars up to endIndexInclusive.
     */
    static List<Candle> resampleWeeklyZeroLookahead(List<Candle> dailyBars, int endIndexInclusive) {
        if (dailyBars == null || dailyBars.isEmpty() || endIndexInclusive < 0) {
            return List.of();
        }
        int limit = Math.min(endIndexInclusive, dailyBars.size() - 1);
        List<Candle> weekly = new ArrayList<>();

        LocalDate currentWeekMonday = null;
        long weekTs = 0L;
        double wOpen = 0.0, wHigh = 0.0, wLow = 0.0, wClose = 0.0;
        long wVol = 0L;

        for (int i = 0; i <= limit; i++) {
            Candle c = dailyBars.get(i);
            LocalDate d = toIstDate(c);
            LocalDate monday = d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));

            if (currentWeekMonday == null) {
                currentWeekMonday = monday;
                weekTs = c.timestampEpoch();
                wOpen = c.open();
                wHigh = c.high();
                wLow = c.low();
                wClose = c.close();
                wVol = c.volume();
            } else if (monday.equals(currentWeekMonday)) {
                wHigh = Math.max(wHigh, c.high());
                wLow = Math.min(wLow, c.low());
                wClose = c.close();
                wVol += c.volume();
            } else {
                weekly.add(new Candle(weekTs, wOpen, wHigh, wLow, wClose, wVol));
                currentWeekMonday = monday;
                weekTs = c.timestampEpoch();
                wOpen = c.open();
                wHigh = c.high();
                wLow = c.low();
                wClose = c.close();
                wVol = c.volume();
            }
        }
        if (currentWeekMonday != null) {
            weekly.add(new Candle(weekTs, wOpen, wHigh, wLow, wClose, wVol));
        }
        return weekly;
    }

    static double computeWeeklySma20(List<Candle> weekly, int endIdx) {
        double sum = 0.0;
        for (int i = endIdx - 19; i <= endIdx; i++) {
            sum += weekly.get(i).close();
        }
        return sum / 20.0;
    }

    static double[] computeEmaSeries(List<Candle> bars, int period) {
        double[] ema = new double[bars.size()];
        if (bars.isEmpty()) return ema;
        double k = 2.0 / (period + 1.0);
        double seedSum = 0.0;
        int seedCount = Math.min(period, bars.size());
        for (int i = 0; i < seedCount; i++) {
            seedSum += bars.get(i).close();
            ema[i] = seedSum / (i + 1);
        }
        for (int i = period; i < bars.size(); i++) {
            ema[i] = (bars.get(i).close() - ema[i - 1]) * k + ema[i - 1];
        }
        return ema;
    }

    static Map<LocalDate, NiftyContext> buildNiftyContextMap(List<Candle> niftyDaily) {
        Map<LocalDate, NiftyContext> map = new HashMap<>();
        if (niftyDaily == null || niftyDaily.isEmpty()) return map;
        double[] ema20 = computeEmaSeries(niftyDaily, 20);
        for (int i = 0; i < niftyDaily.size(); i++) {
            Candle c = niftyDaily.get(i);
            double prevClose = i > 0 ? niftyDaily.get(i - 1).close() : c.close();
            double dayChgPct = prevClose > 0 ? ((c.close() - prevClose) / prevClose) * 100.0 : 0.0;
            map.put(toIstDate(c), new NiftyContext(c.close(), ema20[i], dayChgPct));
        }
        return map;
    }

    private SwingBacktestSummary buildSummary(
            LocalDate from,
            LocalDate to,
            int symbolsEvaluated,
            int skippedWeakMarketCount,
            List<SwingTradeResult> trades,
            String csvFilename
    ) {
        int wins = 0, losses = 0;
        double grossProfit = 0.0, grossLoss = 0.0, netPnl = 0.0, sumR = 0.0;
        double equity = 0.0, peak = 0.0, maxDd = 0.0;
        long totalHoldDays = 0L;

        for (SwingTradeResult t : trades) {
            netPnl += t.netPnl();
            sumR += t.rMultiple();
            if (t.netPnl() > 0) {
                wins++;
                grossProfit += t.netPnl();
            } else if (t.netPnl() < 0) {
                losses++;
                grossLoss += Math.abs(t.netPnl());
            }
            equity += t.netPnl();
            peak = Math.max(peak, equity);
            maxDd = Math.max(maxDd, peak - equity);
            totalHoldDays += Math.max(0L, ChronoUnit.DAYS.between(t.entryDate(), t.exitDate()));
        }

        int n = trades.size();
        double capital = funnelProperties.getSwingAccountCapital() > 0
                ? funnelProperties.getSwingAccountCapital()
                : funnelProperties.getCapitalInr();
        double winRate = n > 0 ? round2((wins * 100.0) / n) : 0.0;
        double retPct = capital > 0 ? round2((netPnl / capital) * 100.0) : 0.0;
        double pf = grossLoss > 0 ? round2(grossProfit / grossLoss) : (grossProfit > 0 ? 99.9 : 0.0);
        double avgR = n > 0 ? round2(sumR / n) : 0.0;
        double avgHold = n > 0 ? round2((double) totalHoldDays / n) : 0.0;

        return new SwingBacktestSummary(
                from,
                to,
                symbolsEvaluated,
                n,
                wins,
                losses,
                winRate,
                round2(netPnl),
                retPct,
                pf,
                avgR,
                round2(maxDd),
                avgHold,
                skippedWeakMarketCount,
                csvFilename,
                trades
        );
    }

    static String buildCsvReport(SwingBacktestSummary s) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Swing Backtest Summary,").append(s.fromDate()).append(" to ").append(s.toDate())
                .append(",Symbols=").append(s.symbolsEvaluated())
                .append(",Trades=").append(s.totalTrades())
                .append(",Wins=").append(s.wins())
                .append(",Losses=").append(s.losses())
                .append(",WinRatePct=").append(s.winRatePct())
                .append(",NetPnlInr=").append(s.netPnlInr())
                .append(",ReturnPct=").append(s.returnPct())
                .append(",ProfitFactor=").append(s.profitFactor())
                .append(",AvgR=").append(s.avgRMultiple())
                .append(",MaxDrawdownInr=").append(s.maxDrawdownInr())
                .append(",AvgHoldingDays=").append(s.avgHoldingDays())
                .append(",SkippedWeakMarket=").append(s.skippedWeakMarketCount())
                .append("\n");
        sb.append("Symbol,BreakoutDate,EntryDate,ExitDate,EntryPrice,StopLoss,Tranche1Target,Qty,")
                .append("Tranche1ExitPrice,Tranche2ExitPrice,GrossPnl,FrictionCost,NetPnl,RMultiple,")
                .append("MFE_Pct,MAE_Pct,NiftyRegime,ExitReason\n");
        for (SwingTradeResult t : s.trades()) {
            sb.append(t.symbol()).append(',')
                    .append(t.breakoutDate()).append(',')
                    .append(t.entryDate()).append(',')
                    .append(t.exitDate()).append(',')
                    .append(t.entryPrice()).append(',')
                    .append(t.stopLoss()).append(',')
                    .append(t.tranche1Target()).append(',')
                    .append(t.qty()).append(',')
                    .append(t.tranche1ExitPrice()).append(',')
                    .append(t.tranche2ExitPrice()).append(',')
                    .append(t.grossPnl()).append(',')
                    .append(t.frictionCost()).append(',')
                    .append(t.netPnl()).append(',')
                    .append(t.rMultiple()).append(',')
                    .append(t.maxFavorableExcursionPct()).append(',')
                    .append(t.maxAdverseExcursionPct()).append(',')
                    .append(t.niftyRegime()).append(',')
                    .append(t.exitReason()).append('\n');
        }
        return sb.toString();
    }

    private void writeCsvToDisk(String filename, SwingBacktestSummary summary) {
        try {
            Files.writeString(Path.of(filename), buildCsvReport(summary), StandardCharsets.UTF_8);
            log.info("Wrote swing backtest CSV report: {}", filename);
        } catch (IOException e) {
            log.warn("Failed to write swing backtest CSV {}: {}", filename, e.getMessage());
        }
    }

    private List<String> resolveSymbols(List<String> requested) {
        if (requested != null && !requested.isEmpty()) {
            return requested.stream()
                    .filter(Objects::nonNull)
                    .map(s -> s.trim().toUpperCase(Locale.ROOT))
                    .filter(s -> !s.isBlank())
                    .distinct()
                    .toList();
        }
        Set<String> universe = instrumentService.getLiquidUniverseSymbols();
        if (universe != null && !universe.isEmpty()) {
            return universe.stream().sorted().limit(DEFAULT_SAMPLE_SIZE).toList();
        }
        return FALLBACK_NIFTY_SAMPLE;
    }

    private static LocalDate toIstDate(Candle c) {
        return Instant.ofEpochSecond(c.timestampEpoch()).atZone(IST).toLocalDate();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private enum State {
        IDLE,
        BREAKOUT_WATCH
    }

    record NiftyContext(double close, double ema20, double dayChgPct) {}

    record SymbolBacktestOutcome(List<SwingTradeResult> trades, int skippedWeakMarketCount) {}

    private record TradeSimulation(SwingTradeResult result, int exitIndex) {}
}

