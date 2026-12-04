package com.catalyst.terminal.controller;

import com.catalyst.terminal.model.funnel.BacktestRequest;
import com.catalyst.terminal.model.funnel.BacktestSummary;
import com.catalyst.terminal.model.funnel.SwingBacktestRequest;
import com.catalyst.terminal.model.funnel.SwingBacktestSummary;
import com.catalyst.terminal.service.funnel.BacktestService;
import com.catalyst.terminal.service.funnel.SwingBacktestService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/backtest")
public class BacktestController {

    private final BacktestService backtestService;
    private final SwingBacktestService swingBacktestService;

    public BacktestController(BacktestService backtestService, SwingBacktestService swingBacktestService) {
        this.backtestService = backtestService;
        this.swingBacktestService = swingBacktestService;
    }

    @PostMapping("/run")
    public ResponseEntity<BacktestSummary> runBacktest(@RequestBody(required = false) BacktestRequest request) {
        BacktestRequest safeReq = request != null
                ? request
                : new BacktestRequest(null, null, null, null, null, null, null);
        return ResponseEntity.ok(backtestService.runBacktest(safeReq));
    }

    @PostMapping("/swing")
    public ResponseEntity<SwingBacktestSummary> runSwingBacktest(@RequestBody(required = false) SwingBacktestRequest request) {
        SwingBacktestRequest safeReq = request != null
                ? request
                : new SwingBacktestRequest(null, null, null);
        return ResponseEntity.ok(swingBacktestService.runSwingBacktest(safeReq));
    }
}

