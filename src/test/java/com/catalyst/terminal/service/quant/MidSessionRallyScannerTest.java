package com.catalyst.terminal.service.quant;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.PrintWriter;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MidSessionRallyScannerTest {

    static final double MIN_TURNOVER_CR = 25.0;
    static final double TARGET_PCT = 0.0100;   // +1.00%
    static final double SL_PCT = 0.0050;       // -0.50%
    static final int START_MIN = 10 * 60;      // 10:00 IST
    static final int END_MIN = 14 * 60 + 30;   // 14:30 IST
    static final int EXIT_MIN = 15 * 60 + 5;   // 15:05 IST
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final Pattern SYM_PATTERN = Pattern.compile("NSE_EQ_(.+?)_5_");

    record Bar(String date, String time, int mins, double o, double h, double l, double c, double v) {}
    record DayStats(double atrPct, double avg20TurnoverCr, double avgBarVol) {}
    record PatternRow(
            String date, String symbol, String time, double atrPct, double turnoverCr,
            double rvol, double pre3VolRatio, double volAccel, double pre3RangePct,
            int vwapReclaim, double distVwapPct, double distDayHighPct,
            double clv, double bodyPct, String outcome, int barsToOutcome
    ) {
        String toCsv() {
            return String.format(Locale.US,
                    "%s,%s,%s,%.2f,%.1f,%.2f,%.2f,%.2f,%.3f,%d,%.3f,%.3f,%.3f,%.3f,%s,%d",
                    date, symbol, time, atrPct, turnoverCr, rvol, pre3VolRatio, volAccel,
                    pre3RangePct, vwapReclaim, distVwapPct, distDayHighPct, clv, bodyPct,
                    outcome, barsToOutcome);
        }
    }

    @Test
    void scanMidSessionRallyPatterns() throws Exception {
        Path candlesDir = Paths.get("data", "candles");
        if (!Files.exists(candlesDir)) return;

        List<Path> files;
        try (Stream<Path> s = Files.list(candlesDir)) {
            files = s.filter(p -> {
                String fn = p.getFileName().toString();
                return fn.startsWith("NSE_EQ_") && fn.contains("_5_2024-12-05_") && fn.endsWith(".csv");
            }).sorted().toList();
        }
        if (files.isEmpty()) return;

        System.out.printf("Scanning %d cached 5m CSV files in %s (parallel)...%n", files.size(), candlesDir);
        Queue<PatternRow> results = new ConcurrentLinkedQueue<>();
        files.parallelStream().forEach(path -> results.addAll(processFile(path)));

        List<PatternRow> all = new ArrayList<>(results);
        all.sort(Comparator.comparing(PatternRow::date).thenComparing(PatternRow::time).thenComparing(PatternRow::symbol));

        String outCsv = "nse_500_midsession_rally_patterns.csv";
        try (PrintWriter pw = new PrintWriter(Files.newBufferedWriter(Paths.get(outCsv)))) {
            pw.println("SessionDate,Symbol,SignalTimeIST,AtrPct,Avg20TurnoverCr,RVOL,Pre3VolRatio,VolAccel,Pre3RangePct,VwapReclaim,DistVwapPct,DistDayHighPct,CLV,BodyPct,Outcome,BarsToOutcome");
            for (PatternRow r : all) pw.println(r.toCsv());
        }

        printSummary(all, outCsv);
        assertTrue(Files.exists(Paths.get(outCsv)));
    }

    static List<PatternRow> processFile(Path path) {
        String fileName = path.getFileName().toString();
        Matcher m = SYM_PATTERN.matcher(fileName);
        String symbol = m.find() ? m.group(1) : fileName.replace(".csv", "");

        List<Bar> bars = loadBars(path);
        if (bars.size() < 500) return List.of();

        LinkedHashMap<String, List<Bar>> byDay = new LinkedHashMap<>();
        for (Bar b : bars) byDay.computeIfAbsent(b.date(), k -> new ArrayList<>()).add(b);

        Map<String, DayStats> statsMap = computeDailyStats(byDay);
        List<PatternRow> out = new ArrayList<>();

        for (var entry : byDay.entrySet()) {
            String date = entry.getKey();
            DayStats st = statsMap.get(date);
            if (st == null || st.avg20TurnoverCr() < MIN_TURNOVER_CR || st.atrPct() < 2.0) continue;

            List<Bar> day = entry.getValue();
            if (day.size() < 20) continue;

            double[] vwap = new double[day.size()];
            double[] runHigh = new double[day.size()];
            double cumPV = 0, cumV = 0, maxH = 0;
            for (int i = 0; i < day.size(); i++) {
                Bar b = day.get(i);
                double tp = (b.h() + b.l() + b.c()) / 3.0;
                cumPV += tp * b.v();
                cumV += b.v();
                vwap[i] = cumV > 0 ? cumPV / cumV : b.c();
                maxH = Math.max(maxH, b.h());
                runHigh[i] = maxH;
            }

            int lastTriggeredIdx = -10;
            for (int i = 3; i < day.size() - 2; i++) {
                Bar b = day.get(i);
                if (b.mins() < START_MIN || b.mins() > END_MIN) continue;
                if (i - lastTriggeredIdx < 6) continue;

                double rvol = b.v() / Math.max(st.avgBarVol(), 1.0);
                double rng = b.h() - b.l();
                if (rvol < 1.5 || b.c() <= b.o() || rng <= 0) continue;

                double pre3VolSum = 0, pre3MaxH = Double.MIN_VALUE, pre3MinL = Double.MAX_VALUE;
                for (int k = i - 3; k < i; k++) {
                    Bar pb = day.get(k);
                    pre3VolSum += pb.v();
                    pre3MaxH = Math.max(pre3MaxH, pb.h());
                    pre3MinL = Math.min(pre3MinL, pb.l());
                }
                double pre3AvgVol = pre3VolSum / 3.0;
                double pre3VolRatio = pre3AvgVol / Math.max(st.avgBarVol(), 1.0);
                double volAccel = b.v() / Math.max(pre3AvgVol, 1.0);
                double pre3RangePct = ((pre3MaxH - pre3MinL) / b.c()) * 100.0;

                int vwapReclaim = (day.get(i - 1).c() < vwap[i - 1] && b.c() > vwap[i]) ? 1 : 0;
                double distVwapPct = ((b.c() - vwap[i]) / vwap[i]) * 100.0;
                double distDayHighPct = ((runHigh[i] - b.c()) / runHigh[i]) * 100.0;
                double clv = (b.c() - b.l()) / rng;
                double bodyPct = Math.abs(b.c() - b.o()) / rng;

                double tgtPx = b.c() * (1.0 + TARGET_PCT);
                double slPx = b.c() * (1.0 - SL_PCT);
                String outcome = "TIME_EXIT";
                int barsTo = 0;

                for (int j = i + 1; j < day.size(); j++) {
                    Bar fb = day.get(j);
                    if (fb.mins() >= EXIT_MIN) {
                        barsTo = j - i;
                        break;
                    }
                    if (fb.l() <= slPx) {
                        outcome = "SL_FIRST";
                        barsTo = j - i;
                        break;
                    }
                    if (fb.h() >= tgtPx) {
                        outcome = "CLEAN_1PCT";
                        barsTo = j - i;
                        break;
                    }
                }

                lastTriggeredIdx = i;
                out.add(new PatternRow(
                        date, symbol, b.time(), st.atrPct(), st.avg20TurnoverCr(),
                        rvol, pre3VolRatio, volAccel, pre3RangePct,
                        vwapReclaim, distVwapPct, distDayHighPct, clv, bodyPct, outcome, barsTo
                ));
            }
        }
        return out;
    }

    static Map<String, DayStats> computeDailyStats(LinkedHashMap<String, List<Bar>> byDay) {
        List<String> dates = new ArrayList<>(byDay.keySet());
        int n = dates.size();
        double[] dHigh = new double[n], dLow = new double[n], dClose = new double[n], dVol = new double[n], dToCr = new double[n];

        for (int i = 0; i < n; i++) {
            List<Bar> day = byDay.get(dates.get(i));
            double hi = Double.MIN_VALUE, lo = Double.MAX_VALUE, vol = 0;
            for (Bar b : day) {
                hi = Math.max(hi, b.h());
                lo = Math.min(lo, b.l());
                vol += b.v();
            }
            dHigh[i] = hi;
            dLow[i] = lo;
            dClose[i] = day.get(day.size() - 1).c();
            dVol[i] = vol;
            dToCr[i] = (dClose[i] * vol) / 1e7;
        }

        double[] tr = new double[n];
        for (int i = 1; i < n; i++) {
            tr[i] = Math.max(dHigh[i] - dLow[i],
                    Math.max(Math.abs(dHigh[i] - dClose[i - 1]), Math.abs(dLow[i] - dClose[i - 1])));
        }

        Map<String, DayStats> map = new HashMap<>();
        for (int i = 20; i < n; i++) {
            double atrSum = 0, toSum = 0, volSum = 0;
            for (int k = i - 14; k < i; k++) atrSum += tr[k];
            for (int k = i - 20; k < i; k++) {
                toSum += dToCr[k];
                volSum += dVol[k];
            }
            double atrPct = ((atrSum / 14.0) / dClose[i - 1]) * 100.0;
            map.put(dates.get(i), new DayStats(atrPct, toSum / 20.0, (volSum / 20.0) / 75.0));
        }
        return map;
    }

    static List<Bar> loadBars(Path path) {
        List<Bar> list = new ArrayList<>(40000);
        try (BufferedReader br = Files.newBufferedReader(path)) {
            String header = br.readLine();
            if (header == null) return list;
            String[] cols = header.toLowerCase().split(",");
            int iTs = findCol(cols, "ts", "timestamp", "datetime", "date", "time");
            int iO = findCol(cols, "open"), iH = findCol(cols, "high"), iL = findCol(cols, "low"),
                iC = findCol(cols, "close"), iV = findCol(cols, "volume");
            if (iTs < 0 || iO < 0 || iC < 0) return list;

            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                String[] p = line.split(",");
                if (p.length <= Math.max(iC, iV)) continue;
                ZonedDateTime zdt = parseTs(p[iTs].trim());
                if (zdt == null) continue;
                String date = zdt.toLocalDate().toString();
                String time = String.format("%02d:%02d", zdt.getHour(), zdt.getMinute());
                int mins = zdt.getHour() * 60 + zdt.getMinute();
                list.add(new Bar(date, time, mins,
                        Double.parseDouble(p[iO]), Double.parseDouble(p[iH]),
                        Double.parseDouble(p[iL]), Double.parseDouble(p[iC]),
                        Double.parseDouble(p[iV])));
            }
        } catch (Exception ignored) {}
        return list;
    }

    static int findCol(String[] cols, String... names) {
        for (int i = 0; i < cols.length; i++) {
            String c = cols[i].trim();
            for (String n : names) if (c.equals(n)) return i;
        }
        return -1;
    }

    static ZonedDateTime parseTs(String s) {
        try {
            if (s.matches("^\\d+(\\.\\d+)?$")) {
                long v = (long) Double.parseDouble(s);
                return (v > 1_000_000_000_000L ? Instant.ofEpochMilli(v) : Instant.ofEpochSecond(v)).atZone(IST);
            }
            if (s.contains("T")) return OffsetDateTime.parse(s).atZoneSameInstant(IST);
            return LocalDateTime.parse(s.replace(" ", "T"), DateTimeFormatter.ISO_LOCAL_DATE_TIME).atZone(IST);
        } catch (Exception e) {
            return null;
        }
    }

    static void printSummary(List<PatternRow> all, String outCsv) {
        long clean = all.stream().filter(r -> r.outcome().equals("CLEAN_1PCT")).count();
        long sl = all.stream().filter(r -> r.outcome().equals("SL_FIRST")).count();
        System.out.printf("%nSaved %,d mid-session triggers to %s%n", all.size(), outCsv);
        System.out.printf("CLEAN_1PCT: %,d (%.1f%%) | SL_FIRST: %,d (%.1f%%) | TIME_EXIT: %,d%n%n",
                clean, clean * 100.0 / Math.max(all.size(), 1),
                sl, sl * 100.0 / Math.max(all.size(), 1),
                all.size() - clean - sl);

        List<PatternRow> wins = all.stream().filter(r -> r.outcome().equals("CLEAN_1PCT")).toList();
        List<PatternRow> losses = all.stream().filter(r -> r.outcome().equals("SL_FIRST")).toList();

        System.out.println("=== PRE-MOVE SIGNATURE: CLEAN_1PCT vs SL_FIRST (Averages) ===");
        System.out.printf("%-18s | %10s | %10s%n", "Feature", "CLEAN_1PCT", "SL_FIRST");
        System.out.println("-------------------+------------+-----------");
        printFeat("RVOL", wins, losses, PatternRow::rvol);
        printFeat("Pre3VolRatio", wins, losses, PatternRow::pre3VolRatio);
        printFeat("VolAccel", wins, losses, PatternRow::volAccel);
        printFeat("Pre3RangePct", wins, losses, PatternRow::pre3RangePct);
        printFeat("VwapReclaim %", wins, losses, r -> r.vwapReclaim() * 100.0);
        printFeat("DistVwapPct", wins, losses, PatternRow::distVwapPct);
        printFeat("DistDayHighPct", wins, losses, PatternRow::distDayHighPct);
        printFeat("CLV", wins, losses, PatternRow::clv);
        printFeat("BodyPct", wins, losses, PatternRow::bodyPct);
        printFeat("AtrPct", wins, losses, PatternRow::atrPct);
    }

    static void printFeat(String name, List<PatternRow> w, List<PatternRow> l, java.util.function.ToDoubleFunction<PatternRow> fn) {
        double wm = w.stream().mapToDouble(fn).average().orElse(0);
        double lm = l.stream().mapToDouble(fn).average().orElse(0);
        System.out.printf("%-18s | %10.3f | %10.3f%n", name, wm, lm);
    }
}

