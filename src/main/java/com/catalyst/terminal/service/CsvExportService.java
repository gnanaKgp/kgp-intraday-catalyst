package com.catalyst.terminal.service;

import com.catalyst.terminal.model.CatalystFilingRecord;
import com.catalyst.terminal.model.funnel.BacktestSummary;
import com.catalyst.terminal.model.funnel.BacktestTradeResult;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.List;

@Service
public class CsvExportService {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public byte[] exportFilings(List<CatalystFilingRecord> records) {
        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF');
        sb.append("Evaluated At,Symbol,Company Name,Tier,Score,Direction,Category,Actionable Intraday,Order Value (Cr),Market Cap (Cr),Order/MCap %,LTP,Day Change %,Watchlist,Headline Summary,Institutional Rationale,Key Risk,Attachment URL\n");

        for (CatalystFilingRecord r : records) {
            sb.append(r.evaluatedAt() != null ? r.evaluatedAt().format(TS_FMT) : "").append(',')
                    .append(esc(r.symbol())).append(',')
                    .append(esc(r.companyName())).append(',')
                    .append(r.tier().name()).append(',')
                    .append(r.catalystScore()).append(',')
                    .append(r.direction().name()).append(',')
                    .append(r.category().name()).append(',')
                    .append(r.isActionableIntraday()).append(',')
                    .append(fmt(r.orderValueCr())).append(',')
                    .append(fmt(r.marketCapCr())).append(',')
                    .append(fmt(r.orderToMcapPct())).append(',')
                    .append(fmt(r.ltp())).append(',')
                    .append(fmt(r.dayChangePct())).append(',')
                    .append(r.watchlistHit()).append(',')
                    .append(esc(r.headlineSummary())).append(',')
                    .append(esc(r.institutionalRationale())).append(',')
                    .append(esc(r.keyRisk())).append(',')
                    .append(esc(r.attachmentUrl()))
                    .append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    public byte[] exportBacktestResults(BacktestSummary summary, boolean includeFiltered) {
        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF');
        sb.append("SetupStatus,SessionDate,Symbol,Sector,Side,SignalTimeIST,CompositeScore,CatalystScore,CatalystSource,RVOL,VWAP,ORH,ORL,ATR14,ATRMultiple,EntryPrice,StopLoss,TargetPrice,Quantity,PlannedRR,ExitTimeIST,ExitPrice,Outcome,NetPnlINR,RealizedR,MfePct,MaePct,EodClosePrice,GuardrailsPassed,GuardrailReasons\n");

        if (summary != null) {
            appendTrades(sb, "PASSED", summary.passedTrades());
            if (includeFiltered) {
                appendTrades(sb, "FILTERED", summary.filteredSetups());
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void appendTrades(StringBuilder sb, String status, List<BacktestTradeResult> trades) {
        if (trades == null) return;
        for (BacktestTradeResult t : trades) {
            String reasons = t.guardrailReasons() != null ? String.join(" | ", t.guardrailReasons()) : "";
            sb.append(status).append(',')
                    .append(t.sessionDate() != null ? t.sessionDate() : "").append(',')
                    .append(esc(t.symbol())).append(',')
                    .append(esc(t.sector())).append(',')
                    .append(t.side() != null ? t.side().name() : "").append(',')
                    .append(esc(t.signalTimeIst())).append(',')
                    .append(fmt(t.compositeScore())).append(',')
                    .append(t.catalystScore()).append(',')
                    .append(esc(t.catalystSource())).append(',')
                    .append(fmt(t.rvol())).append(',')
                    .append(fmt(t.vwap())).append(',')
                    .append(fmt(t.orh())).append(',')
                    .append(fmt(t.orl())).append(',')
                    .append(fmt(t.atr14())).append(',')
                    .append(fmt(t.atrMultiple())).append(',')
                    .append(fmt(t.entryPrice())).append(',')
                    .append(fmt(t.stopLoss())).append(',')
                    .append(fmt(t.targetPrice())).append(',')
                    .append(t.quantity()).append(',')
                    .append(fmt(t.rrPlanned())).append(',')
                    .append(esc(t.exitTimeIst())).append(',')
                    .append(fmt(t.exitPrice())).append(',')
                    .append(esc(t.outcome())).append(',')
                    .append(fmt(t.pnlInr())).append(',')
                    .append(fmt(t.rMultipleRealized())).append(',')
                    .append(fmt(t.mfePct())).append(',')
                    .append(fmt(t.maePct())).append(',')
                    .append(fmt(t.eodClosePrice())).append(',')
                    .append(t.guardrailsPassed()).append(',')
                    .append(esc(reasons))
                    .append('\n');
        }
    }

    private static String fmt(Double val) {
        return val == null ? "" : String.format("%.2f", val);
    }

    private static String esc(String val) {
        if (val == null) return "";
        if (val.contains(",") || val.contains("\"") || val.contains("\n") || val.contains("\r")) {
            return "\"" + val.replace("\"", "\"\"") + "\"";
        }
        return val;
    }
}

