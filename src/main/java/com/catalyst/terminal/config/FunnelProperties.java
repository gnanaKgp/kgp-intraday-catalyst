package com.catalyst.terminal.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "catalyst.funnel")
public class FunnelProperties {

    public enum EntryOrderType { MARKET, PASSIVE_LIMIT }

    public static class ChampionConfig {
        private double targetPct = 1.50;
        private double stopLossPct = 0.50;
        private boolean trailEnabled = true;
        private double trailTriggerPct = 1.00;
        private double trailNewSlPct = 0.10;
        private String entryStartIst = "09:30";
        private String entryEndIst = "09:45";
        private String cutoffIst = "15:05";
        private double minV2Score = 75.0;
        private double minProbTargetFirst = 0.45;
        private List<String> allowedSides = List.of("SHORT");
        private EntryOrderType entryOrderType = EntryOrderType.MARKET;
        private double slippageBpsPerSide = 5.0;
        private int trainMonths = 6;
        private int testMonths = 2;

        public double getTargetPct() { return targetPct; }
        public void setTargetPct(double targetPct) { this.targetPct = targetPct; }
        public double getStopLossPct() { return stopLossPct; }
        public void setStopLossPct(double stopLossPct) { this.stopLossPct = stopLossPct; }
        public boolean isTrailEnabled() { return trailEnabled; }
        public void setTrailEnabled(boolean trailEnabled) { this.trailEnabled = trailEnabled; }
        public double getTrailTriggerPct() { return trailTriggerPct; }
        public void setTrailTriggerPct(double trailTriggerPct) { this.trailTriggerPct = trailTriggerPct; }
        public double getTrailNewSlPct() { return trailNewSlPct; }
        public void setTrailNewSlPct(double trailNewSlPct) { this.trailNewSlPct = trailNewSlPct; }
        public String getEntryStartIst() { return entryStartIst; }
        public void setEntryStartIst(String entryStartIst) { this.entryStartIst = entryStartIst; }
        public String getEntryEndIst() { return entryEndIst; }
        public void setEntryEndIst(String entryEndIst) { this.entryEndIst = entryEndIst; }
        public String getCutoffIst() { return cutoffIst; }
        public void setCutoffIst(String cutoffIst) { this.cutoffIst = cutoffIst; }
        public double getMinV2Score() { return minV2Score; }
        public void setMinV2Score(double minV2Score) { this.minV2Score = minV2Score; }
        public double getMinProbTargetFirst() { return minProbTargetFirst; }
        public void setMinProbTargetFirst(double minProbTargetFirst) { this.minProbTargetFirst = minProbTargetFirst; }
        public List<String> getAllowedSides() { return allowedSides; }
        public void setAllowedSides(List<String> allowedSides) { this.allowedSides = allowedSides; }
        public EntryOrderType getEntryOrderType() { return entryOrderType; }
        public void setEntryOrderType(EntryOrderType entryOrderType) { this.entryOrderType = entryOrderType; }
        public double getSlippageBpsPerSide() { return slippageBpsPerSide; }
        public void setSlippageBpsPerSide(double slippageBpsPerSide) { this.slippageBpsPerSide = slippageBpsPerSide; }
        public int getTrainMonths() { return trainMonths; }
        public void setTrainMonths(int trainMonths) { this.trainMonths = trainMonths; }
        public int getTestMonths() { return testMonths; }
        public void setTestMonths(int testMonths) { this.testMonths = testMonths; }
    }

    private final ChampionConfig champion = new ChampionConfig();
    public ChampionConfig getChampion() { return champion; }

    public static class LongChampionConfig {
        private boolean enabled = true;
        private String entryStartIst = "09:30";
        private String entryEndIst = "09:45";
        private double minV2Score = 75.0;
        private double minProbTargetFirst = 0.45;
        private boolean longRegimeFilter = true;
        private double minBullishBreadthPct = 60.0;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getEntryStartIst() { return entryStartIst; }
        public void setEntryStartIst(String entryStartIst) { this.entryStartIst = entryStartIst; }
        public String getEntryEndIst() { return entryEndIst; }
        public void setEntryEndIst(String entryEndIst) { this.entryEndIst = entryEndIst; }
        public double getMinV2Score() { return minV2Score; }
        public void setMinV2Score(double minV2Score) { this.minV2Score = minV2Score; }
        public double getMinProbTargetFirst() { return minProbTargetFirst; }
        public void setMinProbTargetFirst(double minProbTargetFirst) { this.minProbTargetFirst = minProbTargetFirst; }
        public boolean isLongRegimeFilter() { return longRegimeFilter; }
        public void setLongRegimeFilter(boolean longRegimeFilter) { this.longRegimeFilter = longRegimeFilter; }
        public double getMinBullishBreadthPct() { return minBullishBreadthPct; }
        public void setMinBullishBreadthPct(double minBullishBreadthPct) { this.minBullishBreadthPct = minBullishBreadthPct; }
    }

    private final LongChampionConfig longChampion = new LongChampionConfig();
    public LongChampionConfig getLongChampion() { return longChampion; }

    private boolean enabled = true;
    private long rankIntervalMs = 60000;
    private double minCompositeScore = 75.0;
    private int maxRankedSetups = 10;
    private double minTurnoverCr = 20.0;
    private double minPrice = 50.0;
    private double maxAtrMultiple = 2.0;
    private double hardExhaustionAtrMultiple = 2.5;
    private double minRiskReward = 2.0;
    private double capitalInr = 100000.0;
    private double riskPerTradePct = 1.0;
    private double backtestRoundTripCostPct = 0.18;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public long getRankIntervalMs() { return rankIntervalMs; }
    public void setRankIntervalMs(long rankIntervalMs) { this.rankIntervalMs = rankIntervalMs; }
    public double getMinCompositeScore() { return minCompositeScore; }
    public void setMinCompositeScore(double minCompositeScore) { this.minCompositeScore = minCompositeScore; }
    public int getMaxRankedSetups() { return maxRankedSetups; }
    public void setMaxRankedSetups(int maxRankedSetups) { this.maxRankedSetups = maxRankedSetups; }
    public double getMinTurnoverCr() { return minTurnoverCr; }
    public void setMinTurnoverCr(double minTurnoverCr) { this.minTurnoverCr = minTurnoverCr; }
    public double getMinPrice() { return minPrice; }
    public void setMinPrice(double minPrice) { this.minPrice = minPrice; }
    public double getMaxAtrMultiple() { return maxAtrMultiple; }
    public void setMaxAtrMultiple(double maxAtrMultiple) { this.maxAtrMultiple = maxAtrMultiple; }
    public double getHardExhaustionAtrMultiple() { return hardExhaustionAtrMultiple; }
    public void setHardExhaustionAtrMultiple(double hardExhaustionAtrMultiple) { this.hardExhaustionAtrMultiple = hardExhaustionAtrMultiple; }
    public double getMinRiskReward() { return minRiskReward; }
    public void setMinRiskReward(double minRiskReward) { this.minRiskReward = minRiskReward; }
    public double getCapitalInr() { return capitalInr; }
    public void setCapitalInr(double capitalInr) { this.capitalInr = capitalInr; }
    public double getRiskPerTradePct() { return riskPerTradePct; }
    public void setRiskPerTradePct(double riskPerTradePct) { this.riskPerTradePct = riskPerTradePct; }
    public double getBacktestRoundTripCostPct() { return backtestRoundTripCostPct; }
    public void setBacktestRoundTripCostPct(double backtestRoundTripCostPct) { this.backtestRoundTripCostPct = backtestRoundTripCostPct; }
}

