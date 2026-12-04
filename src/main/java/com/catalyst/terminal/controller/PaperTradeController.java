package com.catalyst.terminal.controller;

import com.catalyst.terminal.model.funnel.DhanQuote;
import com.catalyst.terminal.service.quant.PaperTradeService;
import com.catalyst.terminal.service.quant.PaperTradeService.PaperCandidate;
import com.catalyst.terminal.service.quant.PaperTradeService.PaperTradeRecord;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/paper")
public class PaperTradeController {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private final PaperTradeService paperTradeService;

    public PaperTradeController(PaperTradeService paperTradeService) {
        this.paperTradeService = paperTradeService;
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        return ResponseEntity.ok(Map.of(
                "modelLoaded", paperTradeService.getActiveModel() != null,
                "openTrade", paperTradeService.getOpenTrade() != null ? paperTradeService.getOpenTrade() : Map.of(),
                "historyCount", paperTradeService.getTradeHistory().size(),
                "history", paperTradeService.getTradeHistory()
        ));
    }

    @PostMapping("/evaluate")
    public ResponseEntity<PaperTradeRecord> evaluate(@RequestBody List<PaperCandidate> candidates) {
        return ResponseEntity.ok(paperTradeService.evaluateAndOpenBest(
                candidates, LocalDate.now(IST), LocalTime.now(IST)));
    }

    @PostMapping("/tick")
    public ResponseEntity<PaperTradeRecord> onTick(@RequestBody DhanQuote quote) {
        PaperTradeRecord updated = paperTradeService.onLiveQuote(quote, LocalTime.now(IST));
        return ResponseEntity.ok(updated);
    }

    @PostMapping("/square-off")
    public ResponseEntity<PaperTradeRecord> squareOff(@RequestParam(defaultValue = "0") double exitPrice) {
        return ResponseEntity.ok(paperTradeService.forceSquareOff(exitPrice, "MANUAL_SQUAREOFF"));
    }
}

