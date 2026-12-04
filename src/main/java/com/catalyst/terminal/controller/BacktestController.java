package com.catalyst.terminal.controller;

import com.catalyst.terminal.model.funnel.BacktestRequest;
import com.catalyst.terminal.model.funnel.BacktestSummary;
import com.catalyst.terminal.service.CsvExportService;
import com.catalyst.terminal.service.funnel.BacktestService;
import com.catalyst.terminal.service.quant.TargetFirstProbabilityService;
import com.catalyst.terminal.service.quant.TargetFirstProbabilityService.WalkForwardSummary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/backtest")
public class BacktestController {

    private final BacktestService backtestService;
    private final CsvExportService csvExportService;
    private final TargetFirstProbabilityService probabilityService;

    public BacktestController(
            BacktestService backtestService,
            CsvExportService csvExportService,
            TargetFirstProbabilityService probabilityService
    ) {
        this.backtestService = backtestService;
        this.csvExportService = csvExportService;
        this.probabilityService = probabilityService;
    }

    @PostMapping("/run")
    public ResponseEntity<BacktestSummary> runBacktest(@RequestBody(required = false) BacktestRequest request) {
        BacktestRequest safeReq = request != null
                ? request
                : new BacktestRequest(null, null, null, null, null, null, null);
        return ResponseEntity.ok(backtestService.runBacktest(safeReq));
    }

    @PostMapping(value = "/export", produces = "text/csv")
    public ResponseEntity<byte[]> exportBacktestCsv(
            @RequestBody(required = false) BacktestRequest request,
            @RequestParam(defaultValue = "true") boolean includeFiltered
    ) {
        BacktestRequest safeReq = request != null
                ? request
                : new BacktestRequest(null, null, null, null, null, null, null);
        BacktestSummary summary = backtestService.runBacktest(safeReq);
        byte[] csv = csvExportService.exportBacktestResults(summary, includeFiltered);
        String filename = String.format("nse-intraday-backtest-%s-to-%s.csv",
                summary.fromDate(), summary.toDate());
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .body(csv);
    }

    @PostMapping("/probability-walkforward")
    public ResponseEntity<WalkForwardSummary> runProbabilityWalkForward(
            @RequestBody(required = false) BacktestRequest request,
            @RequestParam(defaultValue = "50") int minTrainSamples,
            @RequestParam(defaultValue = "0.45") double threshold
    ) {
        BacktestRequest safeReq = request != null
                ? request
                : new BacktestRequest(null, null, null, null, null, null, null);
        BacktestSummary summary = backtestService.runBacktest(safeReq);
        return ResponseEntity.ok(probabilityService.evaluateWalkForward(
                summary.passedTrades(), minTrainSamples, threshold));
    }
}

