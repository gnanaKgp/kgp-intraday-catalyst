package com.catalyst.terminal.service.funnel;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertTrue;

class CompositeScorerV2Test {

    private final CompositeScorerService scorer = new CompositeScorerService();

    @Test
    void v2ScoreRewardsInsideOrSweetSpotAndEvaluatesOn200SymDataset() throws Exception {
        double ideal = scorer.calculateV2CompositeScore(true, 200.0, 203.0, 197.0, 1.8, 7.2, 0.8, LocalTime.of(9, 35));
        double extended = scorer.calculateV2CompositeScore(true, 204.0, 203.0, 197.0, 3.5, 4.0, 2.2, LocalTime.of(10, 30));
        assertTrue(ideal >= 95.0);
        assertTrue(extended < 40.0);

        Path csvPath = Path.of("nse-intraday-backtest-6m-200syms-1pct.csv");
        if (!Files.exists(csvPath)) return;

        List<String> lines = Files.readAllLines(csvPath);
        record Row(LocalDate date, double v2Score, double pnl, double r, String outcome) {}
        List<Row> all = new ArrayList<>();

        for (int i = 1; i < lines.size(); i++) {
            String[] c = lines.get(i).split(",", -1);
            if (c.length < 29) continue;
            boolean isLong = "LONG".equals(c[4]);
            LocalTime sigTime = LocalTime.parse(c[5]);
            double rvol = Double.parseDouble(c[9]);
            double orh = Double.parseDouble(c[11]);
            double orl = Double.parseDouble(c[12]);
            double atr14 = Double.parseDouble(c[13]);
            double atrMult = Double.parseDouble(c[14]);
            double entry = Double.parseDouble(c[15]);
            double pnl = Double.parseDouble(c[23]);
            double r = Double.parseDouble(c[24]);
            double v2 = scorer.calculateV2CompositeScore(isLong, entry, orh, orl, rvol, atr14, atrMult, sigTime);
            all.add(new Row(LocalDate.parse(c[1]), v2, pnl, r, c[22]));
        }

        for (double minV2 : new double[]{65.0, 70.0, 75.0, 80.0, 85.0}) {
            Map<LocalDate, Row> bestPerDay = new TreeMap<>();
            for (Row row : all) {
                if (row.v2Score() >= minV2) {
                    bestPerDay.merge(row.date(), row, (a, b) -> b.v2Score() > a.v2Score() ? b : a);
                }
            }
            int n = bestPerDay.size(), wins = 0, targets = 0;
            double netPnl = 0.0, gp = 0.0, gl = 0.0, sumR = 0.0;
            for (Row r : bestPerDay.values()) {
                netPnl += r.pnl();
                sumR += r.r();
                if ("TARGET_HIT".equals(r.outcome())) targets++;
                if (r.pnl() > 0) { wins++; gp += r.pnl(); }
                else if (r.pnl() < 0) { gl += Math.abs(r.pnl()); }
            }
            double wr = n > 0 ? (wins * 100.0) / n : 0.0;
            double pf = gl > 0 ? gp / gl : 0.0;
            double avgR = n > 0 ? sumR / n : 0.0;
            System.out.printf("V2_MAX1_DAY minV2=%.0f | days=%d | wins=%d | targetHits=%d | winRate=%.2f%% | netPnl=%.2f | PF=%.2f | avgR=%.2f%n",
                    minV2, n, wins, targets, wr, netPnl, pf, avgR);
        }
    }
}

