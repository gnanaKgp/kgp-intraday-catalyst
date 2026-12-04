package com.catalyst.terminal.service.quant;

import com.catalyst.terminal.model.funnel.BacktestTradeResult;
import com.catalyst.terminal.model.funnel.TradeSide;
import com.catalyst.terminal.service.quant.TargetFirstProbabilityService.WalkForwardSummary;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TargetFirstProbabilityServiceTest {

    private final TargetFirstProbabilityService service = new TargetFirstProbabilityService();

    @Test
    void walkForwardSeparatesHighProbabilityTargetFirstSetups() {
        List<BacktestTradeResult> trades = new ArrayList<>();
        LocalDate base = LocalDate.of(2026, 6, 1);
        for (int i = 0; i < 80; i++) {
            boolean highRvol = (i % 2 == 0);
            String outcome = highRvol ? "TARGET_HIT" : "SL_HIT";
            double pnl = highRvol ? 1800.0 : -1050.0;
            double r = highRvol ? 1.8 : -1.05;
            trades.add(new BacktestTradeResult(
                    base.plusDays(i), "RVNL", "NIFTY PSE", TradeSide.LONG, "09:45",
                    70.0, 0, "NONE", highRvol ? 3.2 : 1.1, 295.0, 296.0, 293.0,
                    highRvol ? 8.5 : 4.0, 0.8, 295.5, 294.0, 298.5, 300, 2.0,
                    "11:00", highRvol ? 298.5 : 294.0, outcome, pnl, r,
                    1.0, -0.5, 296.0, true, List.of()
            ));
        }

        WalkForwardSummary wf = service.evaluateWalkForward(trades, 40, 0.45);
        assertEquals(40, wf.outOfSampleEvaluated());
        assertTrue(wf.selectedTrades() >= 15);
        assertTrue(wf.selectedWinRatePct() > 80.0);
        assertTrue(wf.selectedNetPnlInr() > 0);
        assertTrue(wf.brierScore() < 0.15);
    }

    @Test
    void evaluatesSixMonthCsvDatasetsIfPresent() throws Exception {
        for (String fileName : List.of("nse-intraday-backtest-6m-single-1pct.csv", "nse-intraday-backtest-6m-50syms-1pct.csv")) {
            Path csvPath = Path.of(fileName);
            if (!Files.exists(csvPath)) continue;
            List<BacktestTradeResult> passed = loadCsvTrades(csvPath, true);
            System.out.println("=== Dataset: " + fileName + " (" + passed.size() + " PASSED trades) ===");
            printThresholds(passed, 50, new double[]{0.30, 0.35, 0.40, 0.45});
        }

        for (String fullName : List.of("nse-intraday-backtest-6m-200syms-1pct.csv", "nse-intraday-backtest-6m-200syms-belock.csv")) {
            Path fullCsv = Path.of(fullName);
            if (!Files.exists(fullCsv)) continue;
            List<BacktestTradeResult> allRows = loadCsvTrades(fullCsv, false);
            System.out.println("=== FULL 200-SYM DATASET (" + fullName + "): " + allRows.size() + " rows ===");
            printThresholds(allRows, 2000, new double[]{0.35, 0.40, 0.45, 0.50});
            for (double t : new double[]{0.45, 0.50}) {
                WalkForwardSummary max1 = service.evaluateWalkForwardMaxOnePerDay(allRows, 2000, t);
                System.out.printf("MAX_1_PER_DAY (%s) P>%.2f | daysTraded=%d | wins=%d | targetHits=%d | winRate=%.2f%% | netPnl=%.2f | PF=%.2f | avgR=%.2f%n",
                        fullName, t, max1.selectedTrades(), max1.selectedWins(),
                        max1.selectedTargetHits(), max1.selectedWinRatePct(), max1.selectedNetPnlInr(),
                        max1.selectedProfitFactor(), max1.selectedAvgR());
            }
        }
    }

    private void printThresholds(List<BacktestTradeResult> trades, int minTrain, double[] thresholds) {
        for (double thresh : thresholds) {
            WalkForwardSummary wf = service.evaluateWalkForward(trades, minTrain, thresh);
            System.out.printf("OOS_WALKFORWARD thresh=%.2f | oos=%d | selected=%d | wins=%d | targetHits=%d | winRate=%.2f%% (base=%.2f%%) | netPnl=%.2f (base=%.2f) | PF=%.2f | avgR=%.2f | brier=%.4f%n",
                    thresh, wf.outOfSampleEvaluated(), wf.selectedTrades(), wf.selectedWins(),
                    wf.selectedTargetHits(), wf.selectedWinRatePct(), wf.baselineOosWinRatePct(),
                    wf.selectedNetPnlInr(), wf.baselineOosNetPnlInr(), wf.selectedProfitFactor(),
                    wf.selectedAvgR(), wf.brierScore());
        }
    }

    private static List<BacktestTradeResult> loadCsvTrades(Path csvPath, boolean passedOnly) throws Exception {
        List<String> lines = Files.readAllLines(csvPath);
        List<BacktestTradeResult> out = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String[] c = lines.get(i).split(",", -1);
            if (c.length < 29) continue;
            if (passedOnly && !"PASSED".equals(c[0])) continue;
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
