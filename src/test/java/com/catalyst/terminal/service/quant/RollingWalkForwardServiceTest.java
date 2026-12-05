package com.catalyst.terminal.service.quant;

import com.catalyst.terminal.config.FunnelProperties;
import com.catalyst.terminal.config.FunnelProperties.EntryOrderType;
import com.catalyst.terminal.config.TraderDhanProperties;
import com.catalyst.terminal.model.funnel.BacktestTradeResult;
import com.catalyst.terminal.model.funnel.Candle;
import com.catalyst.terminal.model.funnel.TradeSide;
import com.catalyst.terminal.service.cost.NseChargeCalculator;
import com.catalyst.terminal.service.dhan.DhanInstrumentService;
import com.catalyst.terminal.service.funnel.CompositeScorerService;
import com.catalyst.terminal.service.quant.RollingWalkForwardService.*;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RollingWalkForwardServiceTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private RollingWalkForwardService createService() {
        FunnelProperties props = new FunnelProperties();
        return new RollingWalkForwardService(
                props,
                new CompositeScorerService(),
                new TargetFirstProbabilityService(),
                new NseChargeCalculator()
        );
    }

    @Test
    void rollingSplitsHaveZeroLookaheadOverlap() {
        RollingWalkForwardService svc = createService();
        List<WfaWindowSplit> splits = svc.buildRollingSplits(
                LocalDate.of(2024, 12, 5), LocalDate.of(2026, 12, 4), 6, 2);

        assertEquals(9, splits.size());
        for (int i = 0; i < splits.size(); i++) {
            WfaWindowSplit w = splits.get(i);
            assertTrue(w.trainEnd().isBefore(w.testStart()), "Train must end strictly before OOS start");
            if (i > 0) {
                assertTrue(splits.get(i - 1).testEnd().isBefore(w.testStart()), "OOS windows must not overlap");
            }
        }
    }

    @Test
    void enforcesShortOnlyV2AndPassiveLimitFillVsExpiration() {
        RollingWalkForwardService svc = createService();
        FunnelProperties props = new FunnelProperties();
        props.getChampion().setAllowedSides(List.of("SHORT"));
        props.getChampion().setMinV2Score(75.0);
        props.getChampion().setMinProbTargetFirst(0.45);

        BacktestTradeResult shortIdeal = new BacktestTradeResult(
                LocalDate.of(2025, 6, 10), "RVNL", "NIFTY PSE", TradeSide.SHORT, "09:35",
                75.0, 0, "NONE", 1.8, 300.5, 302.0, 298.0, 11.0, 0.7,
                300.0, 301.5, 297.0, 300, 2.0, "10:15", 297.0, "TARGET_HIT",
                800.0, 0.8, 1.0, -0.2, 298.0, true, List.of()
        );
        // LONG should be excluded by allowedSides=[SHORT]
        BacktestTradeResult longIgnored = new BacktestTradeResult(
                LocalDate.of(2025, 6, 10), "BEL", "NIFTY DEF", TradeSide.LONG, "09:35",
                75.0, 0, "NONE", 1.8, 200.0, 202.0, 198.0, 8.0, 0.7,
                200.0, 199.0, 202.0, 500, 2.0, "10:15", 202.0, "TARGET_HIT",
                900.0, 0.9, 1.0, -0.2, 201.0, true, List.of()
        );

        // Synthetic 6m training set where high RVOL + SHORT -> TARGET_HIT
        List<BacktestTradeResult> all = new ArrayList<>();
        LocalDate trainBase = LocalDate.of(2024, 12, 10);
        for (int i = 0; i < 60; i++) {
            boolean win = i % 3 != 0;
            all.add(new BacktestTradeResult(
                    trainBase.plusDays(i * 2L), "RVNL", "NIFTY PSE", TradeSide.SHORT, "09:35",
                    75.0, 0, "NONE", win ? 1.8 : 3.2, 300.5, 302.0, 298.0, 11.0, 0.7,
                    300.0, 301.5, 297.0, 300, 2.0, "10:15", win ? 297.0 : 301.5,
                    win ? "TARGET_HIT" : "SL_HIT", win ? 800.0 : -1100.0, win ? 0.8 : -1.1,
                    1.0, -0.5, 299.0, true, List.of()
            ));
        }
        all.add(shortIdeal);
        all.add(longIgnored);

        List<WfaWindowSplit> splits = List.of(new WfaWindowSplit(
                1, LocalDate.of(2024, 12, 5), LocalDate.of(2025, 6, 4),
                LocalDate.of(2025, 6, 5), LocalDate.of(2025, 8, 4)));

        long ts0940 = LocalDate.of(2025, 6, 10).atTime(9, 40).atZone(IST).toEpochSecond();
        long ts0945 = LocalDate.of(2025, 6, 10).atTime(9, 45).atZone(IST).toEpochSecond();

        // Case 1: nextBar.high (300.20) >= limitPrice (300.00) -> FILLED, then hits target (297.00)
        SessionBarsProvider filledBars = (sym, d) -> List.of(
                new Candle(ts0940, 299.8, 300.20, 299.0, 299.2, 10000),
                new Candle(ts0945, 299.2, 299.50, 296.8, 297.1, 12000)
        );
        List<OosTradeRecord> filledRes = svc.evaluateAllWindows(all, splits, props.getChampion(), EntryOrderType.PASSIVE_LIMIT, 5.0, filledBars);
        assertEquals(1, filledRes.size());
        assertEquals("RVNL", filledRes.get(0).symbol());
        assertEquals(TradeSide.SHORT, filledRes.get(0).side());
        assertEquals(FillStatus.FILLED, filledRes.get(0).fillStatus());
        assertEquals("TARGET_HIT", filledRes.get(0).outcome());

        // Case 2: nextBar.high (299.80) < limitPrice (300.00) -> LIMIT_EXPIRED
        SessionBarsProvider expiredBars = (sym, d) -> List.of(
                new Candle(ts0940, 299.5, 299.80, 298.5, 298.7, 10000)
        );
        List<OosTradeRecord> expiredRes = svc.evaluateAllWindows(all, splits, props.getChampion(), EntryOrderType.PASSIVE_LIMIT, 5.0, expiredBars);
        assertEquals(1, expiredRes.size());
        assertEquals(FillStatus.LIMIT_EXPIRED, expiredRes.get(0).fillStatus());
        assertEquals(0.0, expiredRes.get(0).netPnlInr());
    }

    @Test
    void runs24MonthChampionWfaBenchmarkIfDatasetPresent() throws Exception {
        Map<String, Map<LocalDate, List<Candle>>> barCache = loadCached5mBars();
        RollingWalkForwardService svc = createService();

        for (String csvName : List.of("nse-intraday-backtest-24m-200syms-1pct.csv", "nse-intraday-backtest-24m-500syms-1pct.csv")) {
            Path csvPath = Path.of(csvName);
            if (!Files.exists(csvPath)) continue;

            List<BacktestTradeResult> all = loadCsv(csvPath);
            WfaBenchmarkReport report = svc.runChampionWalkForward(
                    all, LocalDate.of(2024, 12, 5), LocalDate.of(2026, 12, 4),
                    (sym, date) -> barCache.getOrDefault(sym, Map.of()).getOrDefault(date, List.of())
            );

            if (csvName.contains("500syms")) {
                Path outCsv = Path.of("nse-intraday-wfa-champion-500syms-oos.csv");
                svc.exportOosCsv(outCsv, report.stitchedOosTrades());
                assertTrue(Files.exists(outCsv));
            }

            System.out.println("\n=== 24M CHAMPION WFA (" + csvName + " | SHORT-only | V2>=75 | P>0.45 | 09:30-09:35 | 1/day) ===");
            System.out.printf("%-14s | %-6s | %-6s | %-6s | %-7s | %-7s | %-7s | %-5s | %-6s | %-11s | %-6s | %-8s%n",
                    "Mode", "Slip/s", "Signal", "Filled", "Fill%", "TgtHit%", "Win%", "PF", "AvgR", "NetPnl(INR)", "MaxDD%", "PosWin");
            for (BenchmarkMetrics m : report.comparisonTable()) {
                System.out.printf("%-14s | %-6.0f | %-6d | %-6d | %-6.2f%% | %-6.2f%% | %-6.2f%% | %-5.2f | %-6.2f | %-11.2f | %-5.2f%% | %d/%d%n",
                        m.orderType(), m.slippageBpsPerSide(), m.attemptedSignals(), m.filledTrades(),
                        m.fillRatePct(), m.targetHitPct(), m.winRatePct(), m.profitFactor(),
                        m.avgR(), m.netPnlInr(), m.maxDrawdownPct(), m.positiveWindows(), m.totalWindows());
            }
        }
    }

    @Test
    void verifiesDedicatedLongTrainingRegimeGateAndDailyConflictResolution() {
        TargetFirstProbabilityService probSvc = new TargetFirstProbabilityService();
        List<BacktestTradeResult> mixed = new ArrayList<>();
        LocalDate base = LocalDate.of(2024, 12, 10);
        for (int i = 0; i < 40; i++) {
            boolean winLong = (i % 2 == 0);
            mixed.add(new BacktestTradeResult(
                    base.plusDays(i), "BEL", "NIFTY DEF", TradeSide.LONG, "09:35",
                    75.0, 0, "NONE", winLong ? 2.5 : 1.1, 200.0, 202.0, 198.0, 7.5, 0.7,
                    200.0, 199.0, 202.0, 500, 2.0, "10:15", winLong ? 202.0 : 199.0,
                    winLong ? "TARGET_HIT" : "SL_HIT", winLong ? 900.0 : -550.0, winLong ? 0.9 : -0.55,
                    1.0, -0.3, 201.0, true, List.of()
            ));
            mixed.add(new BacktestTradeResult(
                    base.plusDays(i), "RVNL", "NIFTY PSE", TradeSide.SHORT, "09:35",
                    75.0, 0, "NONE", 1.8, 300.0, 302.0, 298.0, 10.0, 0.7,
                    300.0, 301.5, 297.0, 300, 2.0, "10:15", 301.5,
                    "SL_HIT", -550.0, -0.55, 0.2, -0.5, 301.0, true, List.of()
            ));
        }
        var longModel = probSvc.trainSideOnly(mixed, TradeSide.LONG);
        assertEquals(40, longModel.trainingSamples());
        assertEquals(0.0, longModel.weights()[6], 1e-9);

        RollingWalkForwardService svc = createService();
        FunnelProperties props = new FunnelProperties();
        List<WfaWindowSplit> splits = List.of(new WfaWindowSplit(
                1, LocalDate.of(2024, 12, 5), LocalDate.of(2025, 6, 4),
                LocalDate.of(2025, 6, 5), LocalDate.of(2025, 8, 4)));
        List<BacktestTradeResult> withOos = new ArrayList<>(mixed);
        withOos.add(new BacktestTradeResult(
                LocalDate.of(2025, 6, 12), "BEL", "NIFTY DEF", TradeSide.LONG, "09:35",
                75.0, 0, "NONE", 2.8, 200.0, 202.0, 198.0, 7.5, 0.7,
                200.0, 199.0, 202.0, 500, 2.0, "10:15", 202.0,
                "TARGET_HIT", 900.0, 0.9, 1.0, -0.2, 201.0, true, List.of()
        ));

        var blocked = svc.evaluateLongOnlyWindows(withOos, splits, props.getChampion(),
                LocalTime.of(9, 30), LocalTime.of(9, 45), 75.0, 0.45, true,
                (d, t) -> false, EntryOrderType.MARKET, 5.0, null);
        assertEquals(0, blocked.size());

        var allowed = svc.evaluateLongOnlyWindows(withOos, splits, props.getChampion(),
                LocalTime.of(9, 30), LocalTime.of(9, 45), 75.0, 0.45, true,
                (d, t) -> true, EntryOrderType.MARKET, 5.0, null);
        assertEquals(1, allowed.size());
        assertEquals(TradeSide.LONG, allowed.get(0).side());

        OosTradeRecord shortRec = new OosTradeRecord(1, LocalDate.of(2025, 6, 12), "RVNL", TradeSide.SHORT, "09:35",
                80.0, 0.52, FillStatus.FILLED, EntryOrderType.MARKET, 300.0, 301.5, 297.0, 300,
                "10:15", 297.0, "TARGET_HIT", 800.0, 0.8, 3.0);
        OosTradeRecord longRec = new OosTradeRecord(1, LocalDate.of(2025, 6, 12), "BEL", TradeSide.LONG, "09:40",
                80.0, 0.61, FillStatus.FILLED, EntryOrderType.MARKET, 200.0, 199.0, 202.0, 500,
                "10:20", 202.0, "TARGET_HIT", 900.0, 0.9, 3.5);
        var combined = svc.combineDailyMaxOne(List.of(shortRec), List.of(longRec));
        assertEquals(1, combined.size());
        assertEquals("BEL", combined.get(0).symbol());
        assertEquals(TradeSide.LONG, combined.get(0).side());
    }

    @Test
    void runs24MonthShortVsLongVsCombinedBenchmarkIfPresent() throws Exception {
        Path csvPath = Path.of("nse-intraday-backtest-24m-200syms-1pct.csv");
        if (!Files.exists(csvPath)) return;

        List<BacktestTradeResult> all = loadCsv(csvPath);
        Map<String, Map<LocalDate, List<Candle>>> barCache = loadCached5mBars();
        SessionBarsProvider bars = (sym, date) -> barCache.getOrDefault(sym, Map.of()).getOrDefault(date, List.of());

        RollingWalkForwardService svc = createService();
        FunnelProperties props = new FunnelProperties();
        var baseCfg = props.getChampion();
        var splits = svc.buildRollingSplits(LocalDate.of(2024, 12, 5), LocalDate.of(2026, 12, 4), 6, 2);

        Set<LocalDate> oosDates = new HashSet<>();
        LocalDate oosStart = splits.get(0).testStart();
        for (BacktestTradeResult r : all) {
            if (!r.sessionDate().isBefore(oosStart)) oosDates.add(r.sessionDate());
        }
        int totalOosDays = Math.max(1, oosDates.size());

        baseCfg.setEntryStartIst("09:30");
        baseCfg.setEntryEndIst("09:35");
        var short5 = svc.evaluateAllWindows(all, splits, baseCfg, EntryOrderType.MARKET, 5.0, bars);
        var short10 = svc.evaluateAllWindows(all, splits, baseCfg, EntryOrderType.MARKET, 10.0, bars);
        var short15 = svc.evaluateAllWindows(all, splits, baseCfg, EntryOrderType.MARKET, 15.0, bars);

        BullishRegimeChecker regime = svc.buildNiftyOrBreadthRegimeChecker(all, 60.0);

        var long35_45_5 = svc.evaluateLongOnlyWindows(all, splits, baseCfg, LocalTime.of(9, 30), LocalTime.of(9, 35), 75.0, 0.45, true, regime, EntryOrderType.MARKET, 5.0, bars);
        var long35_45_10 = svc.evaluateLongOnlyWindows(all, splits, baseCfg, LocalTime.of(9, 30), LocalTime.of(9, 35), 75.0, 0.45, true, regime, EntryOrderType.MARKET, 10.0, bars);
        var long35_45_15 = svc.evaluateLongOnlyWindows(all, splits, baseCfg, LocalTime.of(9, 30), LocalTime.of(9, 35), 75.0, 0.45, true, regime, EntryOrderType.MARKET, 15.0, bars);

        var long45_45_5 = svc.evaluateLongOnlyWindows(all, splits, baseCfg, LocalTime.of(9, 30), LocalTime.of(9, 45), 75.0, 0.45, true, regime, EntryOrderType.MARKET, 5.0, bars);
        var long45_45_10 = svc.evaluateLongOnlyWindows(all, splits, baseCfg, LocalTime.of(9, 30), LocalTime.of(9, 45), 75.0, 0.45, true, regime, EntryOrderType.MARKET, 10.0, bars);
        var long45_45_15 = svc.evaluateLongOnlyWindows(all, splits, baseCfg, LocalTime.of(9, 30), LocalTime.of(9, 45), 75.0, 0.45, true, regime, EntryOrderType.MARKET, 15.0, bars);

        var long45_48_5 = svc.evaluateLongOnlyWindows(all, splits, baseCfg, LocalTime.of(9, 30), LocalTime.of(9, 45), 75.0, 0.48, true, regime, EntryOrderType.MARKET, 5.0, bars);
        var long45_48_10 = svc.evaluateLongOnlyWindows(all, splits, baseCfg, LocalTime.of(9, 30), LocalTime.of(9, 45), 75.0, 0.48, true, regime, EntryOrderType.MARKET, 10.0, bars);
        var long45_48_15 = svc.evaluateLongOnlyWindows(all, splits, baseCfg, LocalTime.of(9, 30), LocalTime.of(9, 45), 75.0, 0.48, true, regime, EntryOrderType.MARKET, 15.0, bars);

        var comb5 = svc.combineDailyMaxOne(short5, long45_45_5);
        var comb10 = svc.combineDailyMaxOne(short10, long45_45_10);
        var comb15 = svc.combineDailyMaxOne(short15, long45_45_15);

        svc.exportOosCsv(Path.of("nse-intraday-wfa-long-oos.csv"), long45_45_5);
        svc.exportOosCsv(Path.of("nse-intraday-wfa-combined-oos.csv"), comb5);

        List<PortfolioBenchmarkRow> rows = List.of(
                svc.computePortfolioRow("SHORT Champion (09:30-09:35, P>0.45)", short5, short10, short15, totalOosDays, splits.size()),
                svc.computePortfolioRow("LONG Regime (09:30-09:35, P>0.45)", long35_45_5, long35_45_10, long35_45_15, totalOosDays, splits.size()),
                svc.computePortfolioRow("LONG Regime (09:30-09:45, P>0.45)", long45_45_5, long45_45_10, long45_45_15, totalOosDays, splits.size()),
                svc.computePortfolioRow("LONG Regime (09:30-09:45, P>0.48)", long45_48_5, long45_48_10, long45_48_15, totalOosDays, splits.size()),
                svc.computePortfolioRow("COMBINED (SHORT + LONG, max 1/day)", comb5, comb10, comb15, totalOosDays, splits.size())
        );

        System.out.println("\n=== 24M SHORT vs LONG REGIME vs COMBINED PORTFOLIO (200-SYM CACHE, MARKET) ===");
        System.out.printf("%-36s | %-6s | %-7s | %-7s | %-5s | %-5s | %-5s | %-10s | %-10s | %-6s | %-6s%n",
                "Portfolio", "Trades", "Days%", "Win%", "PF5", "PF10", "PF15", "Net5bps", "Net10bps", "MaxDD%", "PosWin");
        for (PortfolioBenchmarkRow r : rows) {
            System.out.printf("%-36s | %-6d | %-6.1f%% | %-6.2f%% | %-5.2f | %-5.2f | %-5.2f | %-10.2f | %-10.2f | %-5.2f%% | %d/%d%n",
                    r.label(), r.trades(), r.pctDaysTraded(), r.winRatePct(),
                    r.pf5bps(), r.pf10bps(), r.pf15bps(), r.netPnl5bps(), r.netPnl10bps(),
                    r.maxDdPct(), r.positiveWindows(), r.totalWindows());
        }
        assertTrue(Files.exists(Path.of("nse-intraday-wfa-long-oos.csv")));
        assertTrue(Files.exists(Path.of("nse-intraday-wfa-combined-oos.csv")));
    }

    private static Map<String, Map<LocalDate, List<Candle>>> loadCached5mBars() {
        Map<String, Map<LocalDate, List<Candle>>> result = new HashMap<>();
        Path dir = Path.of("data", "candles");
        if (!Files.exists(dir)) return result;

        TraderDhanProperties dhanProps = new TraderDhanProperties();
        DhanInstrumentService instSvc = new DhanInstrumentService(dhanProps, HttpClient::newHttpClient);
        instSvc.ensureLoadedLazily();

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "NSE_EQ_*_5_2024-12-05_*.csv")) {
            for (Path file : stream) {
                String name = file.getFileName().toString();
                String[] parts = name.split("_");
                if (parts.length < 4) continue;
                String secId = parts[2];
                Optional<String> symOpt = instSvc.getSymbolBySecurityId(secId);
                if (symOpt.isEmpty()) continue;

                Map<LocalDate, List<Candle>> byDate = new HashMap<>();
                try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.isBlank() || line.startsWith("ts,")) continue;
                        String[] p = line.split(",");
                        if (p.length < 6) continue;
                        long ts = Long.parseLong(p[0]);
                        LocalDate d = Instant.ofEpochSecond(ts).atZone(IST).toLocalDate();
                        byDate.computeIfAbsent(d, k -> new ArrayList<>()).add(new Candle(
                                ts, Double.parseDouble(p[1]), Double.parseDouble(p[2]),
                                Double.parseDouble(p[3]), Double.parseDouble(p[4]), Long.parseLong(p[5])
                        ));
                    }
                }
                result.put(symOpt.get(), byDate);
            }
        } catch (Exception ignored) {}
        return result;
    }

    private static List<BacktestTradeResult> loadCsv(Path csvPath) throws Exception {
        List<String> lines = Files.readAllLines(csvPath);
        List<BacktestTradeResult> out = new ArrayList<>(lines.size());
        for (int i = 1; i < lines.size(); i++) {
            String[] c = lines.get(i).split(",", -1);
            if (c.length < 29) continue;
            out.add(new BacktestTradeResult(
                    LocalDate.parse(c[1]), c[2], c[3], TradeSide.valueOf(c[4]), c[5],
                    Double.parseDouble(c[6]), Integer.parseInt(c[7]), c[8],
                    Double.parseDouble(c[9]), Double.parseDouble(c[10]),
                    Double.parseDouble(c[11]), Double.parseDouble(c[12]),
                    Double.parseDouble(c[13]), Double.parseDouble(c[14]),
                    Double.parseDouble(c[15]), Double.parseDouble(c[16]),
                    Double.parseDouble(c[17]), Integer.parseInt(c[18]),
                    Double.parseDouble(c[19]), c[20], Double.parseDouble(c[21]),
                    c[22], Double.parseDouble(c[23]), Double.parseDouble(c[24]),
                    Double.parseDouble(c[25]), Double.parseDouble(c[26]),
                    Double.parseDouble(c[27]), Boolean.parseBoolean(c[28]), List.of()
            ));
        }
        return out;
    }
}

