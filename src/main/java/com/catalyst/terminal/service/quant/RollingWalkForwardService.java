package com.catalyst.terminal.service.quant;

import com.catalyst.terminal.config.FunnelProperties;
import com.catalyst.terminal.config.FunnelProperties.ChampionConfig;
import com.catalyst.terminal.config.FunnelProperties.EntryOrderType;
import com.catalyst.terminal.config.FunnelProperties.LongChampionConfig;
import com.catalyst.terminal.model.funnel.BacktestTradeResult;
import com.catalyst.terminal.model.funnel.Candle;
import com.catalyst.terminal.model.funnel.TradeSide;
import com.catalyst.terminal.service.cost.NseChargeCalculator;
import com.catalyst.terminal.service.cost.NseChargeCalculator.ChargeBreakdown;
import com.catalyst.terminal.service.cost.NseChargeCalculator.ChargeRequest;
import com.catalyst.terminal.service.cost.NseChargeCalculator.Exchange;
import com.catalyst.terminal.service.cost.NseChargeCalculator.ProductType;
import com.catalyst.terminal.service.funnel.CompositeScorerService;
import com.catalyst.terminal.service.funnel.TechnicalIndicatorService;
import com.catalyst.terminal.service.quant.TargetFirstProbabilityService.TrainedModel;
import org.springframework.stereotype.Service;

import java.io.BufferedWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Rolling 6-Month Train / 2-Month OOS Walk-Forward Validator with Champion Strategy Defaults
 * and Passive Limit-Order vs Market Entry Simulation.
 */
@Service
public class RollingWalkForwardService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    public enum FillStatus { FILLED, LIMIT_EXPIRED }

    @FunctionalInterface
    public interface SessionBarsProvider {
        List<Candle> getSessionBars(String symbol, LocalDate sessionDate);
    }

    @FunctionalInterface
    public interface BullishRegimeChecker {
        boolean isBullish(LocalDate sessionDate, LocalTime signalTime);
    }

    public record PortfolioBenchmarkRow(
            String label,
            int trades,
            double pctDaysTraded,
            double winRatePct,
            double pf5bps,
            double pf10bps,
            double pf15bps,
            double netPnl5bps,
            double netPnl10bps,
            double maxDdPct,
            int positiveWindows,
            int totalWindows
    ) {}

    public record ExitStrategy(
            String label,
            double targetPct,
            double slPct,
            double trailTriggerPct,
            double trailNewSlPct,
            double trailTrigger2Pct,
            double trailNewSl2Pct,
            double scaleOutPct,
            double scaleOutTriggerPct,
            double scaleOutNewSlPct
    ) {
        public ExitStrategy(String label, double targetPct, double slPct, double trailTriggerPct, double trailNewSlPct) {
            this(label, targetPct, slPct, trailTriggerPct, trailNewSlPct, 0.0, 0.0, 0.0, 0.0, 0.0);
        }
    }

    public record WfaWindowSplit(int windowId, LocalDate trainStart, LocalDate trainEnd, LocalDate testStart, LocalDate testEnd) {}

    public record OosTradeRecord(
            int windowId,
            LocalDate sessionDate,
            String symbol,
            TradeSide side,
            String signalTimeIst,
            double v2Score,
            double probTargetFirst,
            FillStatus fillStatus,
            EntryOrderType entryOrderType,
            double entryPrice,
            double stopLoss,
            double targetPrice,
            int quantity,
            String exitTimeIst,
            double exitPrice,
            String outcome,
            double netPnlInr,
            double realizedR,
            double atrPct
    ) {}

    public record BenchmarkMetrics(
            EntryOrderType orderType,
            double slippageBpsPerSide,
            int attemptedSignals,
            int filledTrades,
            double fillRatePct,
            int targetHits,
            double targetHitPct,
            int wins,
            int losses,
            double winRatePct,
            double profitFactor,
            double avgR,
            double netPnlInr,
            double maxDrawdownPct,
            int positiveWindows,
            int totalWindows
    ) {}

    public record WfaBenchmarkReport(
            List<WfaWindowSplit> splits,
            List<OosTradeRecord> stitchedOosTrades,
            List<BenchmarkMetrics> comparisonTable
    ) {}

    private final FunnelProperties properties;
    private final CompositeScorerService scorerService;
    private final TargetFirstProbabilityService probabilityService;
    private final NseChargeCalculator chargeCalculator;

    public RollingWalkForwardService(
            FunnelProperties properties,
            CompositeScorerService scorerService,
            TargetFirstProbabilityService probabilityService,
            NseChargeCalculator chargeCalculator
    ) {
        this.properties = properties;
        this.scorerService = scorerService;
        this.probabilityService = probabilityService;
        this.chargeCalculator = chargeCalculator;
    }

    /**
     * Generates strictly non-overlapping 2-month OOS windows preceded by 6-month training windows.
     */
    public List<WfaWindowSplit> buildRollingSplits(LocalDate start, LocalDate end, int trainMonths, int testMonths) {
        List<WfaWindowSplit> splits = new ArrayList<>();
        LocalDate cursor = start;
        int id = 1;
        while (true) {
            LocalDate trainStart = cursor;
            LocalDate trainEnd = trainStart.plusMonths(trainMonths).minusDays(1);
            LocalDate testStart = trainEnd.plusDays(1);
            if (testStart.isAfter(end)) break;
            LocalDate testEnd = testStart.plusMonths(testMonths).minusDays(1);
            if (testEnd.isAfter(end)) testEnd = end;
            splits.add(new WfaWindowSplit(id++, trainStart, trainEnd, testStart, testEnd));
            cursor = cursor.plusMonths(testMonths);
        }
        return splits;
    }

    public WfaBenchmarkReport runChampionWalkForward(
            List<BacktestTradeResult> allCandidates,
            LocalDate startDate,
            LocalDate endDate,
            SessionBarsProvider barsProvider
    ) {
        ChampionConfig cfg = properties.getChampion();
        List<WfaWindowSplit> splits = buildRollingSplits(startDate, endDate, cfg.getTrainMonths(), cfg.getTestMonths());

        List<OosTradeRecord> stitchedDefault = evaluateAllWindows(
                allCandidates, splits, cfg, cfg.getEntryOrderType(), cfg.getSlippageBpsPerSide(), barsProvider);

        List<BenchmarkMetrics> table = new ArrayList<>();
        for (EntryOrderType mode : List.of(EntryOrderType.MARKET, EntryOrderType.PASSIVE_LIMIT)) {
            for (double bps : new double[]{5.0, 10.0, 15.0}) {
                List<OosTradeRecord> trades = evaluateAllWindows(allCandidates, splits, cfg, mode, bps, barsProvider);
                table.add(computeMetrics(mode, bps, splits.size(), trades, properties.getCapitalInr()));
            }
        }

        return new WfaBenchmarkReport(splits, stitchedDefault, table);
    }

    /**
     * Evaluates the dedicated 6-feature LONG-only model across rolling 6m/2m windows,
     * gated by BullishRegimeChecker.
     */
    public List<OosTradeRecord> evaluateLongOnlyWindows(
            List<BacktestTradeResult> allCandidates,
            List<WfaWindowSplit> splits,
            ChampionConfig baseCfg,
            LocalTime entryStart,
            LocalTime entryEnd,
            double minV2Score,
            double minProbTargetFirst,
            boolean applyRegimeFilter,
            BullishRegimeChecker regimeChecker,
            EntryOrderType orderType,
            double slippageBpsPerSide,
            SessionBarsProvider barsProvider
    ) {
        LocalTime cutoff = LocalTime.parse(baseCfg.getCutoffIst(), TIME_FMT);
        List<OosTradeRecord> stitched = new ArrayList<>();

        for (WfaWindowSplit split : splits) {
            List<BacktestTradeResult> trainSlice = allCandidates.stream()
                    .filter(t -> !t.sessionDate().isBefore(split.trainStart()) && !t.sessionDate().isAfter(split.trainEnd()))
                    .toList();
            // Train strictly on Side == LONG (6 active features)
            TrainedModel longModel = probabilityService.trainSideOnly(trainSlice, TradeSide.LONG);
            if (longModel.trainingSamples() < 20) continue;

            Map<LocalDate, List<OosCandidate>> byDate = new TreeMap<>();
            for (BacktestTradeResult c : allCandidates) {
                if (c.side() != TradeSide.LONG) continue;
                LocalDate d = c.sessionDate();
                if (d.isBefore(split.testStart()) || d.isAfter(split.testEnd())) continue;

                LocalTime sigTime = parseTime(c.signalTimeIst());
                if (sigTime == null || sigTime.isBefore(entryStart) || sigTime.isAfter(entryEnd)) continue;

                if (applyRegimeFilter && regimeChecker != null && !regimeChecker.isBullish(d, sigTime)) {
                    continue;
                }

                double v2 = scorerService.calculateV2CompositeScore(
                        true, c.entryPrice(), c.orh(), c.orl(),
                        c.rvol(), c.atr14(), c.atrMultiple(), sigTime);
                if (v2 < minV2Score) continue;

                double prob = longModel.predictProbability(probabilityService.extractFeatures(c));
                if (prob <= minProbTargetFirst) continue;

                double atrPct = c.entryPrice() > 0 ? (c.atr14() / c.entryPrice()) * 100.0 : 0.0;
                byDate.computeIfAbsent(d, k -> new ArrayList<>()).add(new OosCandidate(c, v2, prob, atrPct));
            }

            for (Map.Entry<LocalDate, List<OosCandidate>> e : byDate.entrySet()) {
                e.getValue().sort(Comparator.comparingDouble(OosCandidate::v2Score).reversed()
                        .thenComparing(Comparator.comparingDouble(OosCandidate::atrPct).reversed()));
                OosCandidate best = e.getValue().get(0);
                stitched.add(simulateTrade(split.windowId(), best, baseCfg, orderType, slippageBpsPerSide, cutoff, barsProvider));
            }
        }
        return stitched;
    }

    /**
     * Combines SHORT Champion + LONG Regime trades enforcing max 1 trade/day
     * (when both qualify on the same day, picks the higher ProbTargetFirst).
     */
    public List<OosTradeRecord> combineDailyMaxOne(List<OosTradeRecord> shortTrades, List<OosTradeRecord> longTrades) {
        Map<LocalDate, OosTradeRecord> daily = new TreeMap<>();
        for (OosTradeRecord s : shortTrades) {
            if (s.fillStatus() != FillStatus.FILLED) continue;
            daily.put(s.sessionDate(), s);
        }
        for (OosTradeRecord l : longTrades) {
            if (l.fillStatus() != FillStatus.FILLED) continue;
            daily.merge(l.sessionDate(), l, (existing, candidate) ->
                    candidate.probTargetFirst() > existing.probTargetFirst() ? candidate : existing);
        }
        return new ArrayList<>(daily.values());
    }

    /**
     * Builds a BullishRegimeChecker preferring Nifty 50 (IDX_I 13) 5m VWAP + 20-DMA if cached,
     * falling back to cross-sectional 09:30-09:35 morning breadth from candidates.
     */
    public BullishRegimeChecker buildNiftyOrBreadthRegimeChecker(
            List<BacktestTradeResult> allCandidates,
            double minBreadthPct
    ) {
        Map<LocalDate, Boolean> niftyDailyAbove20Dma = loadNiftyDailyBullish(Path.of("data", "candles"));
        Map<LocalDate, List<Candle>> nifty5mByDate = loadNifty5mByDate(Path.of("data", "candles"));

        // Precompute cross-sectional morning breadth per date as fallback
        Map<LocalDate, Boolean> breadthBullish = new HashMap<>();
        Map<LocalDate, List<BacktestTradeResult>> morningByDate = new HashMap<>();
        for (BacktestTradeResult r : allCandidates) {
            LocalTime t = parseTime(r.signalTimeIst());
            if (t != null && !t.isBefore(LocalTime.of(9, 30)) && !t.isAfter(LocalTime.of(9, 35))) {
                morningByDate.computeIfAbsent(r.sessionDate(), k -> new ArrayList<>()).add(r);
            }
        }
        for (Map.Entry<LocalDate, List<BacktestTradeResult>> e : morningByDate.entrySet()) {
            long total = e.getValue().size();
            long longs = e.getValue().stream().filter(r -> r.side() == TradeSide.LONG).count();
            double longPct = total > 0 ? (longs * 100.0) / total : 0.0;
            double avgSignedVwap = e.getValue().stream()
                    .filter(r -> r.vwap() > 0)
                    .mapToDouble(r -> ((r.entryPrice() - r.vwap()) / r.vwap()) * 100.0)
                    .average().orElse(0.0);
            breadthBullish.put(e.getKey(), longPct >= minBreadthPct || avgSignedVwap > 0.0);
        }

        return (date, sigTime) -> {
            List<Candle> niftyBars = nifty5mByDate.get(date);
            Boolean dailyOk = niftyDailyAbove20Dma.get(date);
            if (niftyBars != null && !niftyBars.isEmpty() && dailyOk != null) {
                if (!dailyOk) return false;
                double cumPv = 0.0;
                long cumV = 0L;
                double lastClose = 0.0;
                for (Candle c : niftyBars) {
                    LocalTime t = Instant.ofEpochSecond(c.timestampEpoch()).atZone(IST).toLocalTime();
                    if (t.isAfter(sigTime)) break;
                    double tp = (c.high() + c.low() + c.close()) / 3.0;
                    long vol = Math.max(1L, c.volume());
                    cumPv += tp * vol;
                    cumV += vol;
                    lastClose = c.close();
                }
                double niftyVwap = cumV > 0 ? (cumPv / cumV) : lastClose;
                return lastClose > 0 && lastClose > niftyVwap;
            }
            return breadthBullish.getOrDefault(date, false);
        };
    }

    public record CompoundedResult(
            String label,
            double riskPctPerTrade,
            int trades,
            double startCapital,
            double endEquity,
            double netProfitInr,
            double totalReturnPct,
            double maxDdPct
    ) {}

    public CompoundedResult simulateCompounded(String label, List<OosTradeRecord> trades, double startCapital, double riskPctPerTrade) {
        double equity = startCapital;
        double peak = startCapital;
        double maxDdPct = 0.0;
        int filled = 0;
        for (OosTradeRecord t : trades) {
            if (t.fillStatus() != FillStatus.FILLED) continue;
            filled++;
            double pnl = equity * (riskPctPerTrade / 100.0) * t.realizedR();
            equity += pnl;
            if (equity > peak) peak = equity;
            double ddPct = peak > 0 ? ((peak - equity) * 100.0) / peak : 0.0;
            if (ddPct > maxDdPct) maxDdPct = ddPct;
        }
        return new CompoundedResult(
                label, riskPctPerTrade, filled,
                TechnicalIndicatorService.round2(startCapital),
                TechnicalIndicatorService.round2(equity),
                TechnicalIndicatorService.round2(equity - startCapital),
                TechnicalIndicatorService.round2(((equity - startCapital) * 100.0) / startCapital),
                TechnicalIndicatorService.round2(maxDdPct)
        );
    }

    public void exportCompoundedCsv(Path outPath, List<OosTradeRecord> trades, double startCapital, double riskPctPerTrade) throws IOException {
        double equity = startCapital;
        double peak = startCapital;
        int tradeNo = 0;
        try (BufferedWriter w = Files.newBufferedWriter(outPath, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write("TradeNo,WindowId,SessionDate,Symbol,Side,SignalTimeIST,V2Score,ProbTargetFirst,EntryPrice,StopLoss,TargetPrice,CompoundedQty,CompoundedNotionalINR,ExitTimeIST,ExitPrice,Outcome,RealizedR,CompoundedNetPnlINR,EquityAfterTradeINR,DrawdownPct\n");
            for (OosTradeRecord t : trades) {
                if (t.fillStatus() != FillStatus.FILLED) continue;
                tradeNo++;
                double riskBudget = equity * (riskPctPerTrade / 100.0);
                double riskPerShare = Math.abs(t.entryPrice() - t.stopLoss());
                int compQty = riskPerShare > 0 ? Math.max(1, (int) Math.floor(riskBudget / riskPerShare)) : t.quantity();
                int max5x = t.entryPrice() > 0 ? Math.max(1, (int) Math.floor((equity * 5.0) / t.entryPrice())) : compQty;
                compQty = Math.min(compQty, max5x);
                double notional = TechnicalIndicatorService.round2(compQty * t.entryPrice());
                double compPnl = TechnicalIndicatorService.round2(riskBudget * t.realizedR());
                equity += compPnl;
                if (equity > peak) peak = equity;
                double ddPct = peak > 0 ? TechnicalIndicatorService.round2(((peak - equity) * 100.0) / peak) : 0.0;

                w.write(tradeNo + "," + t.windowId() + "," + t.sessionDate() + "," + t.symbol() + ","
                        + t.side() + "," + t.signalTimeIst() + "," + t.v2Score() + "," + t.probTargetFirst() + ","
                        + t.entryPrice() + "," + t.stopLoss() + "," + t.targetPrice() + ","
                        + compQty + "," + notional + "," + t.exitTimeIst() + "," + t.exitPrice() + ","
                        + t.outcome() + "," + t.realizedR() + "," + compPnl + ","
                        + TechnicalIndicatorService.round2(equity) + "," + ddPct + "\n");
            }
        }
    }

    /**
     * Evaluates COMBINED (SHORT + LONG Regime) allowing up to maxPerDay trades in distinct NSE sectors,
     * ranked by highest ProbTargetFirst.
     */
    public List<OosTradeRecord> evaluateCombinedTopKPerDay(
            List<BacktestTradeResult> allCandidates,
            List<WfaWindowSplit> splits,
            ChampionConfig baseCfg,
            BullishRegimeChecker regimeChecker,
            int maxPerDay,
            boolean distinctSectors,
            double slippageBpsPerSide,
            SessionBarsProvider barsProvider
    ) {
        LocalTime entryStart = LocalTime.of(9, 30);
        LocalTime entryEnd = LocalTime.of(9, 35);
        LocalTime cutoff = LocalTime.parse(baseCfg.getCutoffIst(), TIME_FMT);
        List<OosTradeRecord> stitched = new ArrayList<>();

        for (WfaWindowSplit split : splits) {
            List<BacktestTradeResult> trainSlice = allCandidates.stream()
                    .filter(t -> !t.sessionDate().isBefore(split.trainStart()) && !t.sessionDate().isAfter(split.trainEnd()))
                    .toList();
            if (trainSlice.size() < 20) continue;

            TrainedModel shortModel = probabilityService.train(trainSlice);
            TrainedModel longModel = probabilityService.trainSideOnly(trainSlice, TradeSide.LONG);

            Map<LocalDate, List<OosCandidate>> byDate = new TreeMap<>();
            for (BacktestTradeResult c : allCandidates) {
                LocalDate d = c.sessionDate();
                if (d.isBefore(split.testStart()) || d.isAfter(split.testEnd())) continue;
                LocalTime sigTime = parseTime(c.signalTimeIst());
                if (sigTime == null || sigTime.isBefore(entryStart) || sigTime.isAfter(entryEnd)) continue;

                boolean isLong = c.side() == TradeSide.LONG;
                if (isLong && regimeChecker != null && !regimeChecker.isBullish(d, sigTime)) continue;

                double v2 = scorerService.calculateV2CompositeScore(
                        isLong, c.entryPrice(), c.orh(), c.orl(),
                        c.rvol(), c.atr14(), c.atrMultiple(), sigTime);
                if (v2 < baseCfg.getMinV2Score()) continue;

                TrainedModel model = isLong ? longModel : shortModel;
                if (model.trainingSamples() < 20) continue;
                double prob = model.predictProbability(probabilityService.extractFeatures(c));
                if (prob <= baseCfg.getMinProbTargetFirst()) continue;

                double atrPct = c.entryPrice() > 0 ? (c.atr14() / c.entryPrice()) * 100.0 : 0.0;
                byDate.computeIfAbsent(d, k -> new ArrayList<>()).add(new OosCandidate(c, v2, prob, atrPct));
            }

            for (List<OosCandidate> dayList : byDate.values()) {
                dayList.sort(Comparator.comparingDouble(OosCandidate::prob).reversed()
                        .thenComparing(Comparator.comparingDouble(OosCandidate::v2Score).reversed()));
                Set<String> usedSectors = new HashSet<>();
                int taken = 0;
                for (OosCandidate cand : dayList) {
                    if (taken >= maxPerDay) break;
                    String sec = cand.trade().sector() != null ? cand.trade().sector() : cand.trade().symbol();
                    if (distinctSectors && !usedSectors.add(sec)) continue;
                    stitched.add(simulateTrade(split.windowId(), cand, baseCfg, EntryOrderType.MARKET,
                            slippageBpsPerSide, cutoff, barsProvider));
                    taken++;
                }
            }
        }
        return stitched;
    }

    public PortfolioBenchmarkRow computePortfolioRow(
            String label,
            List<OosTradeRecord> trades5bps,
            List<OosTradeRecord> trades10bps,
            List<OosTradeRecord> trades15bps,
            int totalOosTradingDays,
            int totalWindows
    ) {
        double capital = properties.getCapitalInr();
        BenchmarkMetrics m5 = computeMetrics(EntryOrderType.MARKET, 5.0, totalWindows, trades5bps, capital);
        BenchmarkMetrics m10 = computeMetrics(EntryOrderType.MARKET, 10.0, totalWindows, trades10bps, capital);
        BenchmarkMetrics m15 = computeMetrics(EntryOrderType.MARKET, 15.0, totalWindows, trades15bps, capital);
        double pctDays = totalOosTradingDays > 0
                ? TechnicalIndicatorService.round2((m5.filledTrades() * 100.0) / totalOosTradingDays)
                : 0.0;
        return new PortfolioBenchmarkRow(
                label, m5.filledTrades(), pctDays, m5.winRatePct(),
                m5.profitFactor(), m10.profitFactor(), m15.profitFactor(),
                m5.netPnlInr(), m10.netPnlInr(), m5.maxDrawdownPct(),
                m5.positiveWindows(), totalWindows
        );
    }

    private static Map<LocalDate, Boolean> loadNiftyDailyBullish(Path dir) {
        Map<LocalDate, Boolean> out = new HashMap<>();
        if (!Files.exists(dir)) return out;
        try (var stream = Files.newDirectoryStream(dir, "IDX_I_13_D_*.csv")) {
            for (Path p : stream) {
                List<Candle> daily = readCandleCsv(p);
                for (int i = 20; i < daily.size(); i++) {
                    double sum = 0.0;
                    for (int k = i - 20; k < i; k++) sum += daily.get(k).close();
                    double dma20 = sum / 20.0;
                    LocalDate d = Instant.ofEpochSecond(daily.get(i).timestampEpoch()).atZone(IST).toLocalDate();
                    out.put(d, daily.get(i - 1).close() > dma20);
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static Map<LocalDate, List<Candle>> loadNifty5mByDate(Path dir) {
        Map<LocalDate, List<Candle>> out = new HashMap<>();
        if (!Files.exists(dir)) return out;
        try (var stream = Files.newDirectoryStream(dir, "IDX_I_13_5_*.csv")) {
            for (Path p : stream) {
                for (Candle c : readCandleCsv(p)) {
                    LocalDate d = Instant.ofEpochSecond(c.timestampEpoch()).atZone(IST).toLocalDate();
                    out.computeIfAbsent(d, k -> new ArrayList<>()).add(c);
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static List<Candle> readCandleCsv(Path file) {
        List<Candle> list = new ArrayList<>();
        try (var br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank() || line.startsWith("ts,")) continue;
                String[] p = line.split(",");
                if (p.length < 6) continue;
                list.add(new Candle(Long.parseLong(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2]),
                        Double.parseDouble(p[3]), Double.parseDouble(p[4]), Long.parseLong(p[5])));
            }
        } catch (Exception ignored) {}
        return list;
    }

    public List<OosTradeRecord> evaluateAllWindows(
            List<BacktestTradeResult> allCandidates,
            List<WfaWindowSplit> splits,
            ChampionConfig cfg,
            EntryOrderType orderType,
            double slippageBpsPerSide,
            SessionBarsProvider barsProvider
    ) {
        LocalTime entryStart = LocalTime.parse(cfg.getEntryStartIst(), TIME_FMT);
        LocalTime entryEnd = LocalTime.parse(cfg.getEntryEndIst(), TIME_FMT);
        LocalTime cutoff = LocalTime.parse(cfg.getCutoffIst(), TIME_FMT);
        Set<String> allowedSides = new HashSet<>();
        if (cfg.getAllowedSides() != null) {
            for (String s : cfg.getAllowedSides()) {
                if (s != null && !s.isBlank()) allowedSides.add(s.trim().toUpperCase(Locale.ROOT));
            }
        }

        List<OosTradeRecord> stitched = new ArrayList<>();
        for (WfaWindowSplit split : splits) {
            // Strictly prior training slice [trainStart, trainEnd]
            List<BacktestTradeResult> trainSlice = allCandidates.stream()
                    .filter(t -> !t.sessionDate().isBefore(split.trainStart()) && !t.sessionDate().isAfter(split.trainEnd()))
                    .toList();
            if (trainSlice.size() < 20) continue;

            TrainedModel frozenModel = probabilityService.train(trainSlice);

            // Group OOS candidates by sessionDate inside [testStart, testEnd]
            Map<LocalDate, List<OosCandidate>> byDate = new TreeMap<>();
            for (BacktestTradeResult c : allCandidates) {
                LocalDate d = c.sessionDate();
                if (d.isBefore(split.testStart()) || d.isAfter(split.testEnd())) continue;
                if (c.side() == null || !allowedSides.contains(c.side().name())) continue;

                LocalTime sigTime = parseTime(c.signalTimeIst());
                if (sigTime == null || sigTime.isBefore(entryStart) || sigTime.isAfter(entryEnd)) continue;

                double v2 = scorerService.calculateV2CompositeScore(
                        c.side() == TradeSide.LONG, c.entryPrice(), c.orh(), c.orl(),
                        c.rvol(), c.atr14(), c.atrMultiple(), sigTime);
                if (v2 < cfg.getMinV2Score()) continue;

                double prob = frozenModel.predictProbability(probabilityService.extractFeatures(c));
                if (prob <= cfg.getMinProbTargetFirst()) continue;

                double atrPct = c.entryPrice() > 0 ? (c.atr14() / c.entryPrice()) * 100.0 : 0.0;
                byDate.computeIfAbsent(d, k -> new ArrayList<>()).add(new OosCandidate(c, v2, prob, atrPct));
            }

            // Pick max 1 trade/day: highest V2Score, tie-break by highest ATR%
            for (Map.Entry<LocalDate, List<OosCandidate>> e : byDate.entrySet()) {
                e.getValue().sort(Comparator.comparingDouble(OosCandidate::v2Score).reversed()
                        .thenComparing(Comparator.comparingDouble(OosCandidate::atrPct).reversed()));
                OosCandidate best = e.getValue().get(0);
                stitched.add(simulateTrade(split.windowId(), best, cfg, orderType, slippageBpsPerSide, cutoff, barsProvider));
            }
        }
        return stitched;
    }

    OosTradeRecord simulateTrade(
            int windowId,
            OosCandidate cand,
            ChampionConfig cfg,
            EntryOrderType orderType,
            double slippageBpsPerSide,
            LocalTime cutoff,
            SessionBarsProvider barsProvider
    ) {
        BacktestTradeResult base = cand.trade();
        double entry = TechnicalIndicatorService.round2(base.entryPrice());
        double slPct = cfg.getStopLossPct() / 100.0;
        double tpPct = cfg.getTargetPct() / 100.0;
        double sl = TechnicalIndicatorService.round2(base.side() == TradeSide.LONG ? entry * (1.0 - slPct) : entry * (1.0 + slPct));
        double tp = TechnicalIndicatorService.round2(base.side() == TradeSide.LONG ? entry * (1.0 + tpPct) : entry * (1.0 - tpPct));

        double riskPerShare = Math.abs(entry - sl);
        double capital = properties.getCapitalInr();
        double riskBudget = capital * (properties.getRiskPerTradePct() / 100.0);
        int qty = riskPerShare > 0 ? Math.max(1, (int) Math.floor(riskBudget / riskPerShare)) : Math.max(1, base.quantity());
        int max5x = entry > 0 ? Math.max(1, (int) Math.floor((capital * 5.0) / entry)) : qty;
        qty = Math.min(qty, max5x);

        List<Candle> bars = barsProvider != null ? barsProvider.getSessionBars(base.symbol(), base.sessionDate()) : List.of();
        LocalTime sigTime = parseTime(base.signalTimeIst());

        if (orderType == EntryOrderType.PASSIVE_LIMIT) {
            if (bars == null || bars.isEmpty() || sigTime == null) {
                return expiredRecord(windowId, cand, orderType, entry, sl, tp, qty);
            }
            int nextIdx = findNextBarIndex(bars, sigTime);
            if (nextIdx < 0 || nextIdx >= bars.size()) {
                return expiredRecord(windowId, cand, orderType, entry, sl, tp, qty);
            }
            Candle nextBar = bars.get(nextIdx);
            boolean filled = base.side() == TradeSide.SHORT
                    ? nextBar.high() >= entry
                    : nextBar.low() <= entry;
            if (!filled) {
                return expiredRecord(windowId, cand, orderType, entry, sl, tp, qty);
            }
            // Filled at limitPrice (0 entry slippage); simulate exit from bars after nextBar
            return simulateExitFromBars(windowId, cand, orderType, entry, sl, tp, qty,
                    bars, nextIdx + 1, cutoff, slippageBpsPerSide, true);
        }

        // MARKET mode: simulate from signal bar + 1 (or fallback to recorded outcome if bars unavailable)
        if (bars != null && !bars.isEmpty() && sigTime != null) {
            int nextIdx = findNextBarIndex(bars, sigTime);
            if (nextIdx >= 0) {
                return simulateExitFromBars(windowId, cand, orderType, entry, sl, tp, qty,
                        bars, nextIdx, cutoff, slippageBpsPerSide, false);
            }
        }
        double netPnl = computeNetPnl(base.symbol(), base.side(), entry, base.exitPrice(), qty, slippageBpsPerSide * 2.0, capital);
        double realR = riskBudget > 0 ? TechnicalIndicatorService.round2(netPnl / riskBudget) : 0.0;
        return new OosTradeRecord(windowId, base.sessionDate(), base.symbol(), base.side(), base.signalTimeIst(),
                TechnicalIndicatorService.round2(cand.v2Score()), round4(cand.prob()), FillStatus.FILLED, orderType,
                entry, sl, tp, qty, base.exitTimeIst(), base.exitPrice(), base.outcome(),
                TechnicalIndicatorService.round2(netPnl), realR, TechnicalIndicatorService.round2(cand.atrPct()));
    }

    private OosTradeRecord simulateExitFromBars(
            int windowId,
            OosCandidate cand,
            EntryOrderType orderType,
            double entry,
            double sl,
            double tp,
            int qty,
            List<Candle> bars,
            int startIdx,
            LocalTime cutoff,
            double slippageBpsPerSide,
            boolean passiveEntry
    ) {
        BacktestTradeResult base = cand.trade();
        double exitPrice = entry;
        String exitTime = base.signalTimeIst();
        String outcome = "TIME_EXIT";

        for (int i = Math.max(0, startIdx); i < bars.size(); i++) {
            Candle c = bars.get(i);
            LocalTime t = Instant.ofEpochSecond(c.timestampEpoch()).atZone(IST).toLocalTime();
            if (t.isAfter(cutoff)) break;

            if (base.side() == TradeSide.LONG) {
                // Worst-case same-bar tie-breaker: SL checked before Target
                if (c.low() <= sl) {
                    exitPrice = sl; exitTime = t.format(TIME_FMT); outcome = "SL_HIT"; break;
                }
                if (c.high() >= tp) {
                    exitPrice = tp; exitTime = t.format(TIME_FMT); outcome = "TARGET_HIT"; break;
                }
            } else {
                if (c.high() >= sl) {
                    exitPrice = sl; exitTime = t.format(TIME_FMT); outcome = "SL_HIT"; break;
                }
                if (c.low() <= tp) {
                    exitPrice = tp; exitTime = t.format(TIME_FMT); outcome = "TARGET_HIT"; break;
                }
            }
            exitPrice = c.close();
            exitTime = t.format(TIME_FMT);
        }

        double totalSlippageBps = passiveEntry ? slippageBpsPerSide : (slippageBpsPerSide * 2.0);
        double capital = properties.getCapitalInr();
        double riskBudget = capital * (properties.getRiskPerTradePct() / 100.0);
        double netPnl = computeNetPnl(base.symbol(), base.side(), entry, exitPrice, qty, totalSlippageBps, capital);
        if ("TIME_EXIT".equals(outcome)) {
            outcome = netPnl > 0 ? "TIME_EXIT_WIN" : (netPnl < 0 ? "TIME_EXIT_LOSS" : "TIME_EXIT_FLAT");
        }
        double realR = riskBudget > 0 ? TechnicalIndicatorService.round2(netPnl / riskBudget) : 0.0;
        return new OosTradeRecord(
                windowId, base.sessionDate(), base.symbol(), base.side(), base.signalTimeIst(),
                TechnicalIndicatorService.round2(cand.v2Score()), round4(cand.prob()),
                FillStatus.FILLED, orderType, entry, sl, tp, qty,
                exitTime, TechnicalIndicatorService.round2(exitPrice), outcome,
                TechnicalIndicatorService.round2(netPnl), realR, TechnicalIndicatorService.round2(cand.atrPct())
        );
    }

    private double computeNetPnl(String symbol, TradeSide side, double entry, double exit, int qty, double slippageBpsOnNotional, double capital) {
        double buyPrice = side == TradeSide.LONG ? entry : exit;
        double sellPrice = side == TradeSide.LONG ? exit : entry;
        // NseChargeCalculator applies bps to turnover (buy+sell ~= 2x notional), so pass half to match notional bps
        ChargeBreakdown cb = chargeCalculator.calculate(
                new ChargeRequest(symbol, qty, BigDecimal.valueOf(buyPrice), qty, BigDecimal.valueOf(sellPrice),
                        ProductType.MIS, Exchange.NSE, 1, 1, BigDecimal.valueOf(slippageBpsOnNotional / 2.0)),
                BigDecimal.valueOf(capital), BigDecimal.ZERO
        );
        return cb.netRealisedPnl().doubleValue();
    }

    private static OosTradeRecord expiredRecord(int windowId, OosCandidate cand, EntryOrderType orderType, double entry, double sl, double tp, int qty) {
        BacktestTradeResult base = cand.trade();
        return new OosTradeRecord(
                windowId, base.sessionDate(), base.symbol(), base.side(), base.signalTimeIst(),
                TechnicalIndicatorService.round2(cand.v2Score()), round4(cand.prob()),
                FillStatus.LIMIT_EXPIRED, orderType, entry, sl, tp, qty,
                base.signalTimeIst(), 0.0, "LIMIT_EXPIRED", 0.0, 0.0,
                TechnicalIndicatorService.round2(cand.atrPct())
        );
    }

    public static BenchmarkMetrics computeMetrics(EntryOrderType mode, double bpsPerSide, int totalWindows, List<OosTradeRecord> trades, double capital) {
        int attempted = trades.size();
        int filled = 0, targets = 0, wins = 0, losses = 0;
        double netPnl = 0.0, gp = 0.0, gl = 0.0, sumR = 0.0;
        double equity = capital, peak = capital, maxDd = 0.0;
        Map<Integer, Double> windowPnl = new HashMap<>();

        for (OosTradeRecord t : trades) {
            if (t.fillStatus() != FillStatus.FILLED) continue;
            filled++;
            netPnl += t.netPnlInr();
            sumR += t.realizedR();
            windowPnl.merge(t.windowId(), t.netPnlInr(), Double::sum);
            if ("TARGET_HIT".equals(t.outcome())) targets++;
            if (t.netPnlInr() > 0) { wins++; gp += t.netPnlInr(); }
            else if (t.netPnlInr() < 0) { losses++; gl += Math.abs(t.netPnlInr()); }
            equity += t.netPnlInr();
            peak = Math.max(peak, equity);
            maxDd = Math.max(maxDd, peak - equity);
        }

        double fillRate = attempted > 0 ? TechnicalIndicatorService.round2((filled * 100.0) / attempted) : 0.0;
        double targetPct = filled > 0 ? TechnicalIndicatorService.round2((targets * 100.0) / filled) : 0.0;
        double winRate = filled > 0 ? TechnicalIndicatorService.round2((wins * 100.0) / filled) : 0.0;
        double pf = gl > 0 ? TechnicalIndicatorService.round2(gp / gl) : (gp > 0 ? 99.9 : 0.0);
        double avgR = filled > 0 ? TechnicalIndicatorService.round2(sumR / filled) : 0.0;
        double maxDdPct = capital > 0 ? TechnicalIndicatorService.round2((maxDd * 100.0) / capital) : 0.0;
        int posWin = (int) windowPnl.values().stream().filter(v -> v > 0).count();

        return new BenchmarkMetrics(mode, bpsPerSide, attempted, filled, fillRate, targets, targetPct,
                wins, losses, winRate, pf, avgR, TechnicalIndicatorService.round2(netPnl), maxDdPct, posWin, totalWindows);
    }

    public void exportOosCsv(Path outPath, List<OosTradeRecord> trades) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(outPath, StandardCharsets.UTF_8)) {
            w.write('\uFEFF');
            w.write("WindowId,SessionDate,Symbol,Side,SignalTimeIST,V2Score,ProbTargetFirst,FillStatus,EntryOrderType,EntryPrice,StopLoss,TargetPrice,Quantity,ExitTimeIST,ExitPrice,Outcome,NetPnlINR,RealizedR,AtrPct\n");
            for (OosTradeRecord t : trades) {
                w.write(t.windowId() + "," + t.sessionDate() + "," + t.symbol() + "," + t.side() + ","
                        + t.signalTimeIst() + "," + t.v2Score() + "," + t.probTargetFirst() + ","
                        + t.fillStatus() + "," + t.entryOrderType() + "," + t.entryPrice() + ","
                        + t.stopLoss() + "," + t.targetPrice() + "," + t.quantity() + ","
                        + t.exitTimeIst() + "," + t.exitPrice() + "," + t.outcome() + ","
                        + t.netPnlInr() + "," + t.realizedR() + "," + t.atrPct() + "\n");
            }
        }
    }

    public List<OosTradeRecord> resimulateExitStrategy(
            List<OosTradeRecord> baselineTrades,
            ExitStrategy strategy,
            double slippageBpsPerSide,
            SessionBarsProvider barsProvider,
            LocalTime cutoff
    ) {
        List<OosTradeRecord> out = new ArrayList<>(baselineTrades.size());
        double capital = properties.getCapitalInr();
        double riskBudget = capital * (properties.getRiskPerTradePct() / 100.0);

        for (OosTradeRecord t : baselineTrades) {
            if (t.fillStatus() != FillStatus.FILLED) {
                out.add(t);
                continue;
            }
            List<Candle> bars = barsProvider != null ? barsProvider.getSessionBars(t.symbol(), t.sessionDate()) : List.of();
            LocalTime sigTime = parseTime(t.signalTimeIst());
            int startIdx = (sigTime != null && !bars.isEmpty()) ? findNextBarIndex(bars, sigTime) : -1;
            if (startIdx < 0) {
                out.add(t);
                continue;
            }
            double entry = t.entryPrice();
            boolean isLong = t.side() == TradeSide.LONG;
            double sl = isLong
                    ? TechnicalIndicatorService.round2(entry * (1.0 - strategy.slPct() / 100.0))
                    : TechnicalIndicatorService.round2(entry * (1.0 + strategy.slPct() / 100.0));
            double tp = isLong
                    ? TechnicalIndicatorService.round2(entry * (1.0 + strategy.targetPct() / 100.0))
                    : TechnicalIndicatorService.round2(entry * (1.0 - strategy.targetPct() / 100.0));
            double trailTriggerPx = isLong
                    ? entry * (1.0 + strategy.trailTriggerPct() / 100.0)
                    : entry * (1.0 - strategy.trailTriggerPct() / 100.0);
            double trailStopPx = isLong
                    ? TechnicalIndicatorService.round2(entry * (1.0 + strategy.trailNewSlPct() / 100.0))
                    : TechnicalIndicatorService.round2(entry * (1.0 - strategy.trailNewSlPct() / 100.0));
            double trailTrigger2Px = isLong
                    ? entry * (1.0 + strategy.trailTrigger2Pct() / 100.0)
                    : entry * (1.0 - strategy.trailTrigger2Pct() / 100.0);
            double trailStop2Px = isLong
                    ? TechnicalIndicatorService.round2(entry * (1.0 + strategy.trailNewSl2Pct() / 100.0))
                    : TechnicalIndicatorService.round2(entry * (1.0 - strategy.trailNewSl2Pct() / 100.0));
            double scaleTriggerPx = isLong
                    ? TechnicalIndicatorService.round2(entry * (1.0 + strategy.scaleOutTriggerPct() / 100.0))
                    : TechnicalIndicatorService.round2(entry * (1.0 - strategy.scaleOutTriggerPct() / 100.0));
            double scaleNewSlPx = isLong
                    ? TechnicalIndicatorService.round2(entry * (1.0 + strategy.scaleOutNewSlPct() / 100.0))
                    : TechnicalIndicatorService.round2(entry * (1.0 - strategy.scaleOutNewSlPct() / 100.0));

            double activeSl = sl;
            int trailStep = 0;
            boolean scaledOut = false;
            int totalQty = t.quantity();
            int qty1 = strategy.scaleOutPct() > 0 ? Math.max(1, (int) Math.round(totalQty * strategy.scaleOutPct())) : 0;
            int qty2 = totalQty - qty1;
            double exitPrice = entry;
            String exitTime = t.signalTimeIst();
            String outcome = "TIME_EXIT";

            for (int i = startIdx; i < bars.size(); i++) {
                Candle c = bars.get(i);
                LocalTime bt = Instant.ofEpochSecond(c.timestampEpoch()).atZone(IST).toLocalTime();
                if (bt.isAfter(cutoff)) break;

                if (isLong) {
                    if (c.low() <= activeSl) {
                        exitPrice = activeSl;
                        exitTime = bt.format(TIME_FMT);
                        outcome = scaledOut ? "SCALEOUT_BE" : (trailStep > 0 ? "TRAIL_SL_HIT" : "SL_HIT");
                        break;
                    }
                    if (strategy.scaleOutPct() > 0 && !scaledOut) {
                        if (c.high() >= scaleTriggerPx) {
                            scaledOut = true;
                            activeSl = scaleNewSlPx;
                            exitPrice = c.close();
                            exitTime = bt.format(TIME_FMT);
                            continue;
                        }
                    } else if (c.high() >= tp) {
                        exitPrice = tp;
                        exitTime = bt.format(TIME_FMT);
                        outcome = "TARGET_HIT";
                        break;
                    }
                    if (strategy.scaleOutPct() <= 0) {
                        if (strategy.trailTrigger2Pct() > 0 && trailStep < 2 && c.high() >= trailTrigger2Px) {
                            trailStep = 2;
                            activeSl = trailStop2Px;
                        } else if (strategy.trailTriggerPct() > 0 && trailStep < 1 && c.high() >= trailTriggerPx) {
                            trailStep = 1;
                            activeSl = trailStopPx;
                        }
                    }
                } else {
                    if (c.high() >= activeSl) {
                        exitPrice = activeSl;
                        exitTime = bt.format(TIME_FMT);
                        outcome = scaledOut ? "SCALEOUT_BE" : (trailStep > 0 ? "TRAIL_SL_HIT" : "SL_HIT");
                        break;
                    }
                    if (strategy.scaleOutPct() > 0 && !scaledOut) {
                        if (c.low() <= scaleTriggerPx) {
                            scaledOut = true;
                            activeSl = scaleNewSlPx;
                            exitPrice = c.close();
                            exitTime = bt.format(TIME_FMT);
                            continue;
                        }
                    } else if (c.low() <= tp) {
                        exitPrice = tp;
                        exitTime = bt.format(TIME_FMT);
                        outcome = "TARGET_HIT";
                        break;
                    }
                    if (strategy.scaleOutPct() <= 0) {
                        if (strategy.trailTrigger2Pct() > 0 && trailStep < 2 && c.low() <= trailTrigger2Px) {
                            trailStep = 2;
                            activeSl = trailStop2Px;
                        } else if (strategy.trailTriggerPct() > 0 && trailStep < 1 && c.low() <= trailTriggerPx) {
                            trailStep = 1;
                            activeSl = trailStopPx;
                        }
                    }
                }
                exitPrice = c.close();
                exitTime = bt.format(TIME_FMT);
            }

            double netPnl;
            if (scaledOut && qty1 > 0 && qty2 > 0) {
                double pnl1 = computeNetPnl(t.symbol(), t.side(), entry, scaleTriggerPx, qty1, slippageBpsPerSide * 2.0, capital);
                double pnl2 = computeNetPnl(t.symbol(), t.side(), entry, exitPrice, qty2, slippageBpsPerSide * 2.0, capital);
                netPnl = pnl1 + pnl2;
            } else {
                netPnl = computeNetPnl(t.symbol(), t.side(), entry, exitPrice, totalQty, slippageBpsPerSide * 2.0, capital);
            }
            if ("TIME_EXIT".equals(outcome)) {
                outcome = netPnl > 0 ? "TIME_EXIT_WIN" : (netPnl < 0 ? "TIME_EXIT_LOSS" : "TIME_EXIT_FLAT");
            }
            double realR = riskBudget > 0 ? TechnicalIndicatorService.round2(netPnl / riskBudget) : 0.0;
            out.add(new OosTradeRecord(
                    t.windowId(), t.sessionDate(), t.symbol(), t.side(), t.signalTimeIst(),
                    t.v2Score(), t.probTargetFirst(), FillStatus.FILLED, t.entryOrderType(),
                    entry, sl, tp, totalQty, exitTime, TechnicalIndicatorService.round2(exitPrice),
                    outcome, TechnicalIndicatorService.round2(netPnl), realR, t.atrPct()
            ));
        }
        return out;
    }

    private static int findNextBarIndex(List<Candle> bars, LocalTime signalTime) {
        for (int i = 0; i < bars.size(); i++) {
            LocalTime t = Instant.ofEpochSecond(bars.get(i).timestampEpoch()).atZone(IST).toLocalTime();
            if (t.isAfter(signalTime)) return i;
        }
        return -1;
    }

    private static LocalTime parseTime(String s) {
        if (s == null || s.isBlank()) return null;
        try { return LocalTime.parse(s.trim(), TIME_FMT); } catch (Exception e) { return null; }
    }

    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }

    record OosCandidate(BacktestTradeResult trade, double v2Score, double prob, double atrPct) {}
}

