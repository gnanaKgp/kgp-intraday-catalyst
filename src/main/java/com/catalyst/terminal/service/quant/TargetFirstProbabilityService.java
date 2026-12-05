package com.catalyst.terminal.service.quant;

import com.catalyst.terminal.model.funnel.BacktestTradeResult;
import com.catalyst.terminal.model.funnel.TradeSide;
import org.springframework.stereotype.Service;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Phase 4: Target-First Probability Model.
 * Uses L2-regularized Logistic Regression on standardized intraday features to
 * estimate
 * P(Target First | X_t) with strict chronological walk-forward validation (no
 * look-ahead bias).
 */
@Service
public class TargetFirstProbabilityService {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final int NUM_FEATURES = 7;
    private static final double L2_LAMBDA = 1.5;
    private static final double LEARNING_RATE = 0.08;
    private static final int EPOCHS = 400;

    public record FeatureVector(
            double rvol,
            double atrPct,
            double atrMultiple,
            double directionalVwapDistPct,
            double directionalOrbDistPct,
            double minutesSinceOpen,
            double isLong) {
        public double[] toArray() {
            return new double[] {
                    rvol, atrPct, atrMultiple, directionalVwapDistPct,
                    directionalOrbDistPct, minutesSinceOpen, isLong
            };
        }
    }

    public record TrainedModel(
            double[] weights,
            double bias,
            double[] means,
            double[] stds,
            int trainingSamples,
            double trainBaseRate) {
        public double predictProbability(FeatureVector fv) {
            double[] x = fv.toArray();
            double z = bias;
            for (int j = 0; j < NUM_FEATURES; j++) {
                double norm = (x[j] - means[j]) / stds[j];
                z += weights[j] * norm;
            }
            return sigmoid(z);
        }
    }

    public record WalkForwardTrade(
            BacktestTradeResult trade,
            double predictedProbability,
            boolean selected) {
    }

    public record WalkForwardSummary(
            int totalInputTrades,
            int initialTrainWindow,
            int outOfSampleEvaluated,
            double probabilityThreshold,
            int selectedTrades,
            int selectedWins,
            int selectedLosses,
            int selectedTargetHits,
            double selectedWinRatePct,
            double baselineOosWinRatePct,
            double selectedNetPnlInr,
            double baselineOosNetPnlInr,
            double selectedProfitFactor,
            double selectedAvgR,
            double brierScore,
            List<WalkForwardTrade> selectedDetails) {
    }

    public FeatureVector extractFeatures(BacktestTradeResult t) {
        double entry = Math.max(1e-6, t.entryPrice());
        double atrPct = (t.atr14() / entry) * 100.0;
        double sign = t.side() == TradeSide.SHORT ? -1.0 : 1.0;
        double vwapDist = t.vwap() > 0 ? sign * ((entry - t.vwap()) / t.vwap()) * 100.0 : 0.0;
        double orbRef = t.side() == TradeSide.SHORT ? t.orl() : t.orh();
        double orbDist = orbRef > 0 ? sign * ((entry - orbRef) / orbRef) * 100.0 : 0.0;
        double mins = parseMinutesSinceOpen(t.signalTimeIst());
        double isLong = t.side() == TradeSide.LONG ? 1.0 : 0.0;
        return new FeatureVector(t.rvol(), atrPct, t.atrMultiple(), vwapDist, orbDist, mins, isLong);
    }

    public TrainedModel train(List<BacktestTradeResult> trainSet) {
        return trainInternal(trainSet, NUM_FEATURES);
    }

    /**
     * Trains a dedicated side-specific model (e.g., LONG-only) using the 6 active
     * features
     * (excluding isLong since it is constant for a single side).
     */
    public TrainedModel trainSideOnly(List<BacktestTradeResult> trainSet, TradeSide requiredSide) {
        List<BacktestTradeResult> sideOnly = trainSet.stream()
                .filter(t -> t.side() == requiredSide)
                .toList();
        return trainInternal(sideOnly, NUM_FEATURES - 1);
    }

    private TrainedModel trainInternal(List<BacktestTradeResult> trainSet, int activeFeatures) {
        int n = trainSet.size();
        double[][] rawX = new double[n][NUM_FEATURES];
        double[] y = new double[n];
        int positives = 0;

        for (int i = 0; i < n; i++) {
            BacktestTradeResult t = trainSet.get(i);
            rawX[i] = extractFeatures(t).toArray();
            boolean targetFirst = "TARGET_HIT".equals(t.outcome());
            y[i] = targetFirst ? 1.0 : 0.0;
            if (targetFirst)
                positives++;
        }

        double[] means = new double[NUM_FEATURES];
        double[] stds = new double[NUM_FEATURES];
        for (int j = 0; j < NUM_FEATURES; j++) {
            double sum = 0.0;
            for (int i = 0; i < n; i++)
                sum += rawX[i][j];
            means[j] = n > 0 ? sum / n : 0.0;

            double sq = 0.0;
            for (int i = 0; i < n; i++) {
                double d = rawX[i][j] - means[j];
                sq += d * d;
            }
            double std = n > 1 ? Math.sqrt(sq / n) : 1.0;
            stds[j] = std > 1e-6 ? std : 1.0;
        }

        double[][] normX = new double[n][NUM_FEATURES];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < activeFeatures; j++) {
                normX[i][j] = (rawX[i][j] - means[j]) / stds[j];
            }
        }

        double[] weights = new double[NUM_FEATURES];
        double baseRate = n > 0 ? Math.max(0.01, Math.min(0.99, (double) positives / n)) : 0.3;
        double bias = Math.log(baseRate / (1.0 - baseRate));

        for (int epoch = 0; epoch < EPOCHS; epoch++) {
            double[] gradW = new double[NUM_FEATURES];
            double gradB = 0.0;
            for (int i = 0; i < n; i++) {
                double z = bias;
                for (int j = 0; j < activeFeatures; j++) {
                    z += weights[j] * normX[i][j];
                }
                double pred = sigmoid(z);
                double err = pred - y[i];
                gradB += err;
                for (int j = 0; j < activeFeatures; j++) {
                    gradW[j] += err * normX[i][j];
                }
            }
            bias -= LEARNING_RATE * (gradB / Math.max(1, n));
            for (int j = 0; j < activeFeatures; j++) {
                double reg = (L2_LAMBDA / Math.max(1, n)) * weights[j];
                weights[j] -= LEARNING_RATE * ((gradW[j] / Math.max(1, n)) + reg);
            }
        }

        return new TrainedModel(weights, bias, means, stds, n, baseRate);
    }

    /**
     * Expanding-window chronological walk-forward validation.
     * Retrains on all strictly prior dates before predicting each new session date.
     */
    public WalkForwardSummary evaluateWalkForward(
            List<BacktestTradeResult> allTrades,
            int minTrainSamples,
            double probabilityThreshold) {
        if (allTrades == null || allTrades.size() <= minTrainSamples) {
            return new WalkForwardSummary(
                    allTrades != null ? allTrades.size() : 0, minTrainSamples, 0,
                    probabilityThreshold, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, List.of());
        }

        List<BacktestTradeResult> sorted = new ArrayList<>(allTrades);
        sorted.sort(Comparator.comparing(BacktestTradeResult::sessionDate)
                .thenComparing(t -> t.signalTimeIst() != null ? t.signalTimeIst() : ""));

        int oosCount = 0;
        int baselineWins = 0;
        double baselineNetPnl = 0.0;
        double brierSum = 0.0;

        int selCount = 0;
        int selWins = 0;
        int selLosses = 0;
        int selTargets = 0;
        double selNetPnl = 0.0;
        double selGrossProfit = 0.0;
        double selGrossLoss = 0.0;
        double selSumR = 0.0;
        List<WalkForwardTrade> selectedDetails = new ArrayList<>();

        int idx = minTrainSamples;
        while (idx < sorted.size()) {
            var currentDate = sorted.get(idx).sessionDate();
            List<BacktestTradeResult> trainSlice = sorted.subList(0, idx);
            TrainedModel model = train(trainSlice);

            // Predict all trades on currentDate using only strictly prior data
            while (idx < sorted.size() && sorted.get(idx).sessionDate().equals(currentDate)) {
                BacktestTradeResult t = sorted.get(idx);
                double prob = model.predictProbability(extractFeatures(t));
                double actualTarget = "TARGET_HIT".equals(t.outcome()) ? 1.0 : 0.0;
                brierSum += (prob - actualTarget) * (prob - actualTarget);

                oosCount++;
                if (t.pnlInr() > 0)
                    baselineWins++;
                baselineNetPnl += t.pnlInr();

                if (prob > probabilityThreshold) {
                    selCount++;
                    selNetPnl += t.pnlInr();
                    selSumR += t.rMultipleRealized();
                    if ("TARGET_HIT".equals(t.outcome()))
                        selTargets++;
                    if (t.pnlInr() > 0) {
                        selWins++;
                        selGrossProfit += t.pnlInr();
                    } else if (t.pnlInr() < 0) {
                        selLosses++;
                        selGrossLoss += Math.abs(t.pnlInr());
                    }
                    selectedDetails.add(new WalkForwardTrade(t, round4(prob), true));
                }
                idx++;
            }
        }

        double selWinRate = selCount > 0 ? round2((selWins * 100.0) / selCount) : 0.0;
        double baseWinRate = oosCount > 0 ? round2((baselineWins * 100.0) / oosCount) : 0.0;
        double pf = selGrossLoss > 0 ? round2(selGrossProfit / selGrossLoss) : (selGrossProfit > 0 ? 99.9 : 0.0);
        double avgR = selCount > 0 ? round2(selSumR / selCount) : 0.0;
        double brier = oosCount > 0 ? round4(brierSum / oosCount) : 0.0;

        return new WalkForwardSummary(
                sorted.size(), minTrainSamples, oosCount, probabilityThreshold,
                selCount, selWins, selLosses, selTargets,
                selWinRate, baseWinRate, round2(selNetPnl), round2(baselineNetPnl),
                pf, avgR, brier, selectedDetails);
    }

    /**
     * Same expanding walk-forward, but enforces at most 1 trade per sessionDate
     * (selecting the highest predicted P(Target First) > probabilityThreshold).
     */
    public WalkForwardSummary evaluateWalkForwardMaxOnePerDay(
            List<BacktestTradeResult> allTrades,
            int minTrainSamples,
            double probabilityThreshold) {
        WalkForwardSummary raw = evaluateWalkForward(allTrades, minTrainSamples, probabilityThreshold);
        Map<java.time.LocalDate, WalkForwardTrade> bestPerDay = new TreeMap<>();
        for (WalkForwardTrade wft : raw.selectedDetails()) {
            bestPerDay.merge(wft.trade().sessionDate(), wft,
                    (a, b) -> b.predictedProbability() > a.predictedProbability() ? b : a);
        }
        List<WalkForwardTrade> daily = new ArrayList<>(bestPerDay.values());
        int wins = 0, losses = 0, targets = 0;
        double netPnl = 0.0, grossProfit = 0.0, grossLoss = 0.0, sumR = 0.0;
        for (WalkForwardTrade wft : daily) {
            BacktestTradeResult t = wft.trade();
            netPnl += t.pnlInr();
            sumR += t.rMultipleRealized();
            if ("TARGET_HIT".equals(t.outcome()))
                targets++;
            if (t.pnlInr() > 0) {
                wins++;
                grossProfit += t.pnlInr();
            } else if (t.pnlInr() < 0) {
                losses++;
                grossLoss += Math.abs(t.pnlInr());
            }
        }
        int n = daily.size();
        double winRate = n > 0 ? round2((wins * 100.0) / n) : 0.0;
        double pf = grossLoss > 0 ? round2(grossProfit / grossLoss) : (grossProfit > 0 ? 99.9 : 0.0);
        double avgR = n > 0 ? round2(sumR / n) : 0.0;
        return new WalkForwardSummary(
                raw.totalInputTrades(), raw.initialTrainWindow(), raw.outOfSampleEvaluated(),
                probabilityThreshold, n, wins, losses, targets, winRate, raw.baselineOosWinRatePct(),
                round2(netPnl), raw.baselineOosNetPnlInr(), pf, avgR, raw.brierScore(), daily);
    }

    private static double parseMinutesSinceOpen(String timeIst) {
        if (timeIst == null || timeIst.isBlank())
            return 60.0;
        try {
            LocalTime t = LocalTime.parse(timeIst.trim(), TIME_FMT);
            return Math.max(0.0, java.time.Duration.between(LocalTime.of(9, 15), t).toMinutes());
        } catch (Exception e) {
            return 60.0;
        }
    }

    private static double sigmoid(double z) {
        if (z > 35.0)
            return 1.0 - 1e-15;
        if (z < -35.0)
            return 1e-15;
        return 1.0 / (1.0 + Math.exp(-z));
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
