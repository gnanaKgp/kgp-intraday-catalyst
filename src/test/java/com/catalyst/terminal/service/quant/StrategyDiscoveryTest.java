package com.catalyst.terminal.service.quant;

import com.catalyst.terminal.model.funnel.Candle;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Multi-strategy discovery scanner across all cached 2-year 5m NSE_EQ CSVs in ./data/candles/:
 * - Strategy A/B: MORNING_VWAP (09:30-09:35, Fixed -0.5%, Trail +0.65%->-0.10%, Struct SL, StrictCandle)
 * - Strategy C: GAP_FADE (|Gap| >= 2.5%, fails 1st 5m H/L at 09:25-09:35, RVOL >= 2.5)
 * - Strategy D: MIDDAY_BREAKOUT (10:30-13:00 tight <=0.60% box, breakout 13:15-14:15, RVOL >= 2.0)
 */
class StrategyDiscoveryTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final double TARGET_PCT = 0.0100;
    private static final double FIXED_SL_PCT = 0.0050;
    private static final double MAX_STRUCT_SL = 0.0065;
    private static final double TRAIL_TRIGGER = 0.0065;
    private static final double TRAIL_SL_PCT = 0.0010;
    private static final double SLIPPAGE_SIDE = 0.0005;
    private static final double CHARGES_RT = 0.00055;
    private static final double RISK_INR = 1000.0;

    record SimResult(String outcome, double netPnl, double realizedR, String exitTime) {}

    record DiscoveryRow(
            String setup, String sessionDate, String symbol, String side, String signalTimeIst,
            double avg20TurnoverCr, double atrPct, double rvol, double gapPct,
            double clv, double bodyPct, int strictCandle,
            String outcomeFixed, double netFixed, double rFixed,
            String outcomeTrail, double netTrail, double rTrail,
            String outcomeStruct, double netStruct, double rStruct
    ) {}

    @Test
    void runDiscoveryAcrossCached500Stocks() throws Exception {
        Path candlesDir = Path.of("data", "candles");
        if (!Files.exists(candlesDir)) return;

        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(candlesDir, "NSE_EQ_*_5_2024-12-05_*.csv")) {
            for (Path p : ds) files.add(p);
        }
        files.sort(Comparator.comparing(p -> p.getFileName().toString()));
        if (files.isEmpty()) return;

        List<DiscoveryRow> allRows = new ArrayList<>();
        for (Path fp : files) {
            allRows.addAll(processFile(fp));
        }

        Path outCsv = Path.of("nse_500_discovery_signals.csv");
        writeCsv(outCsv, allRows);
        assertTrue(Files.exists(outCsv));

        System.out.printf("%nScanned %d cached 5m files -> %,d total discovery signals -> %s%n%n",
                files.size(), allRows.size(), outCsv.getFileName());

        for (String setup : List.of("MORNING_VWAP", "GAP_FADE", "MIDDAY_BREAKOUT")) {
            List<DiscoveryRow> sub = allRows.stream().filter(r -> setup.equals(r.setup())).toList();
            if (sub.isEmpty()) continue;
            System.out.println("=== " + setup + " ===");
            List<Map.Entry<String, List<DiscoveryRow>>> variants = new ArrayList<>();
            variants.add(Map.entry("All", sub));
            if ("MORNING_VWAP".equals(setup)) {
                variants.add(Map.entry("StrictCandle (CLV>=0.75, Body>=0.5)",
                        sub.stream().filter(r -> r.strictCandle() == 1).toList()));
                variants.add(Map.entry("SHORT + StrictCandle",
                        sub.stream().filter(r -> "SHORT".equals(r.side()) && r.strictCandle() == 1).toList()));
            }
            for (var v : variants) {
                if (v.getValue().isEmpty()) continue;
                // Pick 1 trade/day ranked by highest AtrPct
                Map<String, DiscoveryRow> byDay = new TreeMap<>();
                for (DiscoveryRow r : v.getValue()) {
                    byDay.merge(r.sessionDate(), r, (a, b) -> b.atrPct() > a.atrPct() ? b : a);
                }
                List<DiscoveryRow> picked = new ArrayList<>(byDay.values());
                printMode(v.getKey(), "Fixed -0.5%", picked, 0);
                printMode(v.getKey(), "Trail +0.65%", picked, 1);
                if ("MORNING_VWAP".equals(setup)) {
                    printMode(v.getKey(), "Struct SL", picked, 2);
                }
            }
        }
    }

    private static void printMode(String vname, String mode, List<DiscoveryRow> picked, int which) {
        int n = picked.size(), tgts = 0, sls = 0;
        double net = 0.0, gp = 0.0, gl = 0.0;
        for (DiscoveryRow r : picked) {
            String out = which == 0 ? r.outcomeFixed() : (which == 1 ? r.outcomeTrail() : r.outcomeStruct());
            double pnl = which == 0 ? r.netFixed() : (which == 1 ? r.netTrail() : r.netStruct());
            if ("TARGET_HIT".equals(out)) tgts++;
            if (out.contains("SL_HIT")) sls++;
            net += pnl;
            if (pnl > 0) gp += pnl;
            else gl += Math.abs(pnl);
        }
        double tgtPct = n > 0 ? (tgts * 100.0) / n : 0.0;
        double slPct = n > 0 ? (sls * 100.0) / n : 0.0;
        double pf = gl > 0 ? gp / gl : 99.9;
        System.out.printf("  %-36s | %-12s | n=%3d | Tgt=%5.1f%% | SL=%5.1f%% | PF=%4.2f | Net=Rs %,.0f%n",
                vname, mode, n, tgtPct, slPct, pf, net);
    }

    private List<DiscoveryRow> processFile(Path fp) {
        String name = fp.getFileName().toString();
        String[] parts = name.split("_");
        String sym = parts.length >= 3 ? parts[2] : name;

        List<Candle> all = new ArrayList<>();
        try (BufferedReader br = Files.newBufferedReader(fp, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank() || line.startsWith("ts,")) continue;
                String[] p = line.split(",");
                if (p.length < 6) continue;
                all.add(new Candle(Long.parseLong(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2]),
                        Double.parseDouble(p[3]), Double.parseDouble(p[4]), Long.parseLong(p[5])));
            }
        } catch (Exception e) {
            return List.of();
        }
        if (all.size() < 500) return List.of();

        Map<LocalDate, List<Candle>> byDate = new TreeMap<>();
        for (Candle c : all) {
            LocalDate d = Instant.ofEpochSecond(c.timestampEpoch()).atZone(IST).toLocalDate();
            byDate.computeIfAbsent(d, k -> new ArrayList<>()).add(c);
        }

        List<LocalDate> dates = new ArrayList<>(byDate.keySet());
        List<Double> dailyTr = new ArrayList<>(dates.size());
        List<Double> dailyTurnover = new ArrayList<>(dates.size());
        List<Long> dailyVol = new ArrayList<>(dates.size());
        List<Double> dailyClose = new ArrayList<>(dates.size());
        List<Double> dailyOpen = new ArrayList<>(dates.size());

        for (int idx = 0; idx < dates.size(); idx++) {
            List<Candle> bars = byDate.get(dates.get(idx));
            double o = bars.get(0).open(), h = Double.MIN_VALUE, l = Double.MAX_VALUE, c = bars.get(bars.size() - 1).close();
            long v = 0;
            for (Candle b : bars) {
                h = Math.max(h, b.high());
                l = Math.min(l, b.low());
                v += b.volume();
            }
            double prevClose = idx > 0 ? dailyClose.get(idx - 1) : o;
            double tr = Math.max(h - l, Math.max(Math.abs(h - prevClose), Math.abs(l - prevClose)));
            dailyTr.add(tr);
            dailyTurnover.add((c * v) / 1e7);
            dailyVol.add(v);
            dailyClose.add(c);
            dailyOpen.add(o);
        }

        List<DiscoveryRow> out = new ArrayList<>();
        for (int idx = 20; idx < dates.size(); idx++) {
            double prevClose = dailyClose.get(idx - 1);
            if (prevClose <= 0) continue;

            double sumTr = 0.0;
            for (int k = idx - 14; k < idx; k++) sumTr += dailyTr.get(k);
            double atrPct = ((sumTr / 14.0) / prevClose) * 100.0;

            double sumTo = 0.0;
            long sumVol = 0L;
            for (int k = idx - 20; k < idx; k++) {
                sumTo += dailyTurnover.get(k);
                sumVol += dailyVol.get(k);
            }
            double avg20ToCr = sumTo / 20.0;
            if (avg20ToCr < 25.0) continue;
            double avgBarVol = Math.max(1.0, (sumVol / 20.0) / 75.0);
            double gapPct = ((dailyOpen.get(idx) - prevClose) / prevClose) * 100.0;

            List<Candle> day = byDate.get(dates.get(idx));
            if (day.size() < 15) continue;

            int n = day.size();
            double[] vwaps = new double[n];
            int[] minsArr = new int[n];
            double cumPv = 0.0;
            long cumV = 0L;
            double orh = Double.MIN_VALUE, orl = Double.MAX_VALUE;
            boolean hasOr = false;
            for (int i = 0; i < n; i++) {
                Candle b = day.get(i);
                LocalTime t = Instant.ofEpochSecond(b.timestampEpoch()).atZone(IST).toLocalTime();
                int mins = t.getHour() * 60 + t.getMinute();
                minsArr[i] = mins;
                double tp = (b.high() + b.low() + b.close()) / 3.0;
                cumPv += tp * b.volume();
                cumV += b.volume();
                vwaps[i] = cumV > 0 ? (cumPv / cumV) : b.close();
                if (mins <= 565) {
                    orh = Math.max(orh, b.high());
                    orl = Math.min(orl, b.low());
                    hasOr = true;
                }
            }
            if (!hasOr) continue;
            String sdate = dates.get(idx).toString();

            // Strategy A & B: MORNING_VWAP (09:30-09:35)
            for (int i = 0; i < n; i++) {
                int m = minsArr[i];
                if (m < 570 || m > 575) continue;
                Candle b = day.get(i);
                double rvol = b.volume() / avgBarVol;
                double rng = b.high() - b.low();
                if (rng <= 0 || rvol < 1.5 || atrPct < 2.5) continue;

                double bodyPct = Math.abs(b.close() - b.open()) / rng;
                String side = null;
                double clv = 0.0, structSl = FIXED_SL_PCT;
                if (b.close() < vwaps[i] && b.close() < b.open() && b.close() > orl) {
                    side = "SHORT";
                    clv = (b.high() - b.close()) / rng;
                    structSl = Math.min(Math.max((b.high() - b.close()) / b.close(), 0.0025), MAX_STRUCT_SL);
                } else if (b.close() > vwaps[i] && b.close() > b.open() && b.close() < orh) {
                    side = "LONG";
                    clv = (b.close() - b.low()) / rng;
                    structSl = Math.min(Math.max((b.close() - b.low()) / b.close(), 0.0025), MAX_STRUCT_SL);
                }
                if (side != null) {
                    SimResult rf = simulateTrade(day, minsArr, i, side, FIXED_SL_PCT, false);
                    SimResult rt = simulateTrade(day, minsArr, i, side, FIXED_SL_PCT, true);
                    SimResult rs = simulateTrade(day, minsArr, i, side, structSl, false);
                    int strict = (clv >= 0.75 && bodyPct >= 0.50) ? 1 : 0;
                    String sigTime = String.format("%02d:%02d", m / 60, m % 60);
                    out.add(new DiscoveryRow("MORNING_VWAP", sdate, sym, side, sigTime,
                            round1(avg20ToCr), round2(atrPct), round2(rvol), round2(gapPct),
                            round3(clv), round3(bodyPct), strict,
                            rf.outcome(), rf.netPnl(), rf.realizedR(),
                            rt.outcome(), rt.netPnl(), rt.realizedR(),
                            rs.outcome(), rs.netPnl(), rs.realizedR()));
                    break;
                }
            }

            // Strategy C: GAP_FADE (|Gap| >= 2.5%, 09:25-09:35)
            if (Math.abs(gapPct) >= 2.5) {
                Candle firstBar = day.get(0);
                for (int i = 1; i < n; i++) {
                    int m = minsArr[i];
                    if (m < 565 || m > 575) continue;
                    Candle b = day.get(i);
                    double rvol = b.volume() / avgBarVol;
                    if (rvol < 2.5) continue;
                    String side = null;
                    if (gapPct >= 2.5 && b.close() < firstBar.low()) side = "SHORT";
                    else if (gapPct <= -2.5 && b.close() > firstBar.high()) side = "LONG";
                    if (side != null) {
                        SimResult rf = simulateTrade(day, minsArr, i, side, FIXED_SL_PCT, false);
                        SimResult rt = simulateTrade(day, minsArr, i, side, FIXED_SL_PCT, true);
                        String sigTime = String.format("%02d:%02d", m / 60, m % 60);
                        out.add(new DiscoveryRow("GAP_FADE", sdate, sym, side, sigTime,
                                round1(avg20ToCr), round2(atrPct), round2(rvol), round2(gapPct),
                                0, 0, 1,
                                rf.outcome(), rf.netPnl(), rf.realizedR(),
                                rt.outcome(), rt.netPnl(), rt.realizedR(),
                                rf.outcome(), rf.netPnl(), rf.realizedR()));
                        break;
                    }
                }
            }

            // Strategy D: MIDDAY_BREAKOUT (10:30-13:00 tight <= 0.60% box, breakout 13:15-14:15)
            double boxHi = Double.MIN_VALUE, boxLo = Double.MAX_VALUE;
            int boxCount = 0;
            for (int i = 0; i < n; i++) {
                if (minsArr[i] >= 630 && minsArr[i] <= 780) {
                    boxHi = Math.max(boxHi, day.get(i).high());
                    boxLo = Math.min(boxLo, day.get(i).low());
                    boxCount++;
                }
            }
            if (boxCount >= 20 && boxLo > 0 && ((boxHi - boxLo) / boxLo) <= 0.0060) {
                for (int i = 0; i < n; i++) {
                    int m = minsArr[i];
                    if (m < 795 || m > 855) continue;
                    Candle b = day.get(i);
                    double rvol = b.volume() / avgBarVol;
                    if (rvol < 2.0) continue;
                    String side = null;
                    if (b.close() > boxHi && b.close() > vwaps[i]) side = "LONG";
                    else if (b.close() < boxLo && b.close() < vwaps[i]) side = "SHORT";
                    if (side != null) {
                        SimResult rf = simulateTrade(day, minsArr, i, side, FIXED_SL_PCT, false);
                        SimResult rt = simulateTrade(day, minsArr, i, side, FIXED_SL_PCT, true);
                        String sigTime = String.format("%02d:%02d", m / 60, m % 60);
                        out.add(new DiscoveryRow("MIDDAY_BREAKOUT", sdate, sym, side, sigTime,
                                round1(avg20ToCr), round2(atrPct), round2(rvol), round2(gapPct),
                                0, 0, 1,
                                rf.outcome(), rf.netPnl(), rf.realizedR(),
                                rt.outcome(), rt.netPnl(), rt.realizedR(),
                                rf.outcome(), rf.netPnl(), rf.realizedR()));
                        break;
                    }
                }
            }
        }
        return out;
    }

    private static SimResult simulateTrade(List<Candle> day, int[] minsArr, int entryIdx, String side, double slPct, boolean useTrail) {
        double entry = day.get(entryIdx).close();
        double slDist = entry * slPct;
        int qty = Math.max(1, (int) (RISK_INR / slDist));
        double notional = entry * qty;
        boolean isLong = "LONG".equals(side);

        double targetPx = isLong ? entry * (1.0 + TARGET_PCT) : entry * (1.0 - TARGET_PCT);
        double stopPx = isLong ? entry * (1.0 - slPct) : entry * (1.0 + slPct);
        double trailTrigPx = isLong ? entry * (1.0 + TRAIL_TRIGGER) : entry * (1.0 - TRAIL_TRIGGER);
        double trailStopPx = isLong ? entry * (1.0 - TRAIL_SL_PCT) : entry * (1.0 + TRAIL_SL_PCT);

        String outcome = "TIME_EXIT";
        double exitPx = day.get(day.size() - 1).close();
        String exitTime = "15:05";
        boolean trailed = false;

        for (int j = entryIdx + 1; j < day.size(); j++) {
            Candle c = day.get(j);
            int m = minsArr[j];
            if (m >= 905) {
                exitPx = c.open();
                exitTime = String.format("%02d:%02d", m / 60, m % 60);
                break;
            }
            if (isLong) {
                if (c.low() <= stopPx) {
                    outcome = trailed ? "TRAIL_SL_HIT" : "SL_HIT";
                    exitPx = stopPx;
                    exitTime = String.format("%02d:%02d", m / 60, m % 60);
                    break;
                }
                if (c.high() >= targetPx) {
                    outcome = "TARGET_HIT";
                    exitPx = targetPx;
                    exitTime = String.format("%02d:%02d", m / 60, m % 60);
                    break;
                }
                if (useTrail && !trailed && c.high() >= trailTrigPx) {
                    stopPx = Math.max(stopPx, trailStopPx);
                    trailed = true;
                }
            } else {
                if (c.high() >= stopPx) {
                    outcome = trailed ? "TRAIL_SL_HIT" : "SL_HIT";
                    exitPx = stopPx;
                    exitTime = String.format("%02d:%02d", m / 60, m % 60);
                    break;
                }
                if (c.low() <= targetPx) {
                    outcome = "TARGET_HIT";
                    exitPx = targetPx;
                    exitTime = String.format("%02d:%02d", m / 60, m % 60);
                    break;
                }
                if (useTrail && !trailed && c.low() <= trailTrigPx) {
                    stopPx = Math.min(stopPx, trailStopPx);
                    trailed = true;
                }
            }
        }

        double gross = isLong ? (exitPx - entry) * qty : (entry - exitPx) * qty;
        double friction = notional * (SLIPPAGE_SIDE * 2.0 + CHARGES_RT);
        double netPnl = gross - friction;
        double realizedR = netPnl / RISK_INR;
        if ("TIME_EXIT".equals(outcome)) {
            outcome = netPnl > 0 ? "TIME_EXIT_WIN" : "TIME_EXIT_LOSS";
        }
        return new SimResult(outcome, round2(netPnl), round3(realizedR), exitTime);
    }

    private static void writeCsv(Path out, List<DiscoveryRow> rows) throws Exception {
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            w.write("Setup,SessionDate,Symbol,Side,SignalTimeIST,Avg20TurnoverCr,AtrPct,RVOL,GapPct,CLV,BodyPct,StrictCandle,Outcome_Fixed,Net_Fixed,R_Fixed,Outcome_Trail,Net_Trail,R_Trail,Outcome_Struct,Net_Struct,R_Struct\n");
            for (DiscoveryRow r : rows) {
                w.write(r.setup() + "," + r.sessionDate() + "," + r.symbol() + "," + r.side() + ","
                        + r.signalTimeIst() + "," + r.avg20TurnoverCr() + "," + r.atrPct() + "," + r.rvol() + ","
                        + r.gapPct() + "," + r.clv() + "," + r.bodyPct() + "," + r.strictCandle() + ","
                        + r.outcomeFixed() + "," + r.netFixed() + "," + r.rFixed() + ","
                        + r.outcomeTrail() + "," + r.netTrail() + "," + r.rTrail() + ","
                        + r.outcomeStruct() + "," + r.netStruct() + "," + r.rStruct() + "\n");
            }
        }
    }

    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }
    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static double round3(double v) { return Math.round(v * 1000.0) / 1000.0; }
}

