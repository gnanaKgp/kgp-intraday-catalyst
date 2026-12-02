package com.catalyst.terminal.service;

import com.catalyst.terminal.config.AppProperties;
import com.catalyst.terminal.gateway.TelegramGateway;
import com.catalyst.terminal.model.*;
import com.catalyst.terminal.model.funnel.*;
import com.catalyst.terminal.repository.CatalystFilingRepository;
import com.catalyst.terminal.service.dhan.DhanMarketGateway;
import com.catalyst.terminal.service.dhan.DhanWebSocketFeedService;
import com.catalyst.terminal.service.funnel.DailyFunnelOrchestrator;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EodReportServiceTest {

    private CatalystFilingRepository filingRepository;
    private DailyFunnelOrchestrator orchestrator;
    private TelegramGateway telegramGateway;
    private EodReportService reportService;

    @BeforeEach
    void setUp() {
        DataSource ds = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).build();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        filingRepository = new CatalystFilingRepository(jdbc);
        filingRepository.initSchema();
        jdbc.execute("DELETE FROM catalyst_filings");

        orchestrator = Mockito.mock(DailyFunnelOrchestrator.class);
        telegramGateway = Mockito.mock(TelegramGateway.class);

        AppProperties props = new AppProperties();
        props.getAlerts().setTelegramEnabled(true);
        props.getAlerts().setTelegramBotToken("test-token");
        props.getAlerts().setTelegramChatId("12345");

        PipelineMetricsService metrics = new PipelineMetricsService(filingRepository, props);
        DhanWebSocketFeedService wsFeed = Mockito.mock(DhanWebSocketFeedService.class);
        DhanMarketGateway marketGw = Mockito.mock(DhanMarketGateway.class);

        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        long barTs1 = today.atTime(10, 0).atZone(ZoneId.of("Asia/Kolkata")).toEpochSecond();
        long barTs2 = today.atTime(15, 10).atZone(ZoneId.of("Asia/Kolkata")).toEpochSecond();
        when(wsFeed.getToday5mCandles("9552")).thenReturn(List.of(
                new Candle(barTs1, 420.0, 437.0, 418.0, 436.0, 10000L),
                new Candle(barTs2, 436.0, 438.0, 430.0, 432.6, 8000L)
        ));
        when(wsFeed.getToday5mCandles("766044")).thenReturn(List.of());
        when(marketGw.fetchIntradayCandles(eq("766044"), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(List.of());

        reportService = new EodReportService(filingRepository, orchestrator, telegramGateway, metrics, props, wsFeed, marketGw);

        LocalDateTime now = today.atTime(9, 45);
        filingRepository.save(new CatalystFilingRecord(
                null, "uid-bull-1", "RVNL", "Rail Vikas Nigam", "Won ₹850 Cr order", "https://example.com/1.pdf",
                Direction.BULLISH, 92, SignalTier.TIER_1, FilingCategory.ORDER_WIN,
                850.0, 1.0, true, "Won ₹850 Cr railway EPC order", "Strong order", "Delay",
                85000.0, 420.0, 3.2, false, "LIVE_FEED", now
        ));
        filingRepository.save(new CatalystFilingRecord(
                null, "uid-bear-1", "INFY", "Infosys", "Guidance cut", "https://example.com/2.pdf",
                Direction.BEARISH, 78, SignalTier.TIER_2, FilingCategory.EARNINGS,
                null, null, true, "Cut FY guidance", "Negative", "Margin",
                600000.0, 1500.0, -2.5, false, "LIVE_FEED", now
        ));

        FunnelSetupRecord top = new FunnelSetupRecord(
                "RVNL", "9552", "Rail Vikas Nigam", "NIFTY", TradeSide.LONG,
                86.5, 92, "LIVE_FEED", "Won ₹850 Cr order", "ORB Break + VWAP",
                420.0, 3.2, 415.0, 418.0, 408.0, 410.0, 398.0, 4.5, 1.2, 1.1,
                new ScoreBreakdown(92, 95, 85, 80, 75, 86.5),
                new GuardrailStatus(true, true, true, true, true, false, 12.0, 1.1, 150.0, 0.05, List.of()),
                new ExecutionPlan(TradeSide.LONG, 420.0, 412.0, 436.0, 125, 1000.0, 8.0, 16.0, 2.0),
                now
        );
        FunnelSetupRecord filtered = new FunnelSetupRecord(
                "LCCPROJECT", "766044", "LCC Projects Limited", "NIFTY", TradeSide.LONG,
                61.2, 90, "LIVE_FEED", "Won ₹553 Cr LoA", "16.1x RVOL",
                133.57, 2.68, 134.95, 136.97, 135.51, 136.63, 122.9, 16.12, 0.65, 0.65,
                new ScoreBreakdown(90, 100, 0, 70, 32, 61.2),
                new GuardrailStatus(false, false, true, true, true, false, 5.0, 0.7, 2.24, 0.0,
                        List.of("Outside Nifty 500 liquid universe")),
                new ExecutionPlan(TradeSide.LONG, 133.57, 133.01, 136.63, 1785, 1000.0, 0.56, 3.06, 5.46),
                now
        );
        when(orchestrator.getSnapshot()).thenReturn(Map.of(
                "topSetups", List.of(top),
                "allEvaluated", List.of(top, filtered)
        ));
    }

    @Test
    void buildsConsolidatedCsvWithFunnelAndPositiveTapeOnly() {
        byte[] csvBytes = reportService.generateReportBytes(LocalDate.now(), "csv");
        String csv = new String(csvBytes, StandardCharsets.UTF_8);

        String expectedDatePrefix = LocalDate.now(ZoneId.of("Asia/Kolkata"))
                .format(DateTimeFormatter.ofPattern("MM-dd"));
        assertTrue(csv.contains("=== FUNNEL SCAN SETUPS (GUARDRAILED & NON-GUARDRAILED) ==="));
        assertTrue(csv.contains("Filing Time (IST),Triggered (IST)"));
        assertTrue(csv.contains("GUARDRAILED,TOP_SETUP," + expectedDatePrefix + " 09:45," + expectedDatePrefix + " 09:45,RVNL,"));
        assertTrue(csv.contains(",TGT,"));
        assertTrue(csv.contains("NON_GUARDRAILED,FILTERED," + expectedDatePrefix + " 09:45," + expectedDatePrefix + " 09:45,LCCPROJECT,"));
        assertTrue(csv.contains("=== POSITIVE CATALYST TAPE (BULLISH) ==="));
        assertTrue(csv.contains("Won ₹850 Cr railway EPC order"));
        assertFalse(csv.contains("Cut FY guidance"), "BEARISH filings should not appear in Positive Tape");
    }

    @Test
    void buildsValidConsolidatedPdfAndSendsToTelegram() throws Exception {
        when(telegramGateway.sendDocument(anyString(), anyString(), anyString(), anyString(), any(), anyString()))
                .thenReturn(true);

        EodReportService.ReportResult result = reportService.sendEodReportToTelegram("pdf");

        assertTrue(result.configured());
        assertTrue(result.sent());
        assertEquals("pdf", result.format());
        assertEquals(2, result.funnelCount());
        assertEquals(1, result.positiveCount());

        ArgumentCaptor<byte[]> bytesCaptor = ArgumentCaptor.forClass(byte[].class);
        ArgumentCaptor<String> nameCaptor = ArgumentCaptor.forClass(String.class);
        verify(telegramGateway).sendDocument(eq("test-token"), eq("12345"), nameCaptor.capture(),
                eq("application/pdf"), bytesCaptor.capture(), anyString());

        assertTrue(nameCaptor.getValue().endsWith(".pdf"));
        try (PDDocument doc = Loader.loadPDF(bytesCaptor.getValue())) {
            String text = new PDFTextStripper().getText(doc);
            assertTrue(text.contains("FUNNEL SCAN SETUPS"));
            assertTrue(text.contains("FILING_TM"));
            assertTrue(text.contains("TRIG_TM"));
            assertTrue(text.contains("[GRD]"));
            assertTrue(text.contains("[NO-GRD]"));
            assertTrue(text.contains("RVNL"));
            assertTrue(text.contains("TGT"));
            assertTrue(text.contains("+3.0%"));
            assertTrue(text.contains("LCCPROJECT"));
            assertTrue(text.contains("POSITIVE CATALYST TAPE"));
        }
    }

    @Test
    void computesMfeMaeAndEodFromOriginalTriggerPriceNotLatestLtp() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        LocalDateTime filingTime = today.atTime(9, 10);
        LocalDateTime triggerTime = today.atTime(9, 45);
        // Simulate later tick where LTP moved up to 432.60, but original triggerPrice was 420.0
        FunnelSetupRecord laterTick = new FunnelSetupRecord(
                "RVNL", "9552", "Rail Vikas Nigam", "NIFTY", TradeSide.LONG,
                88.0, 92, "LIVE_FEED", "Won ₹850 Cr order", "ORB Break + VWAP",
                432.6, 3.2, 425.0, 418.0, 408.0, 410.0, 398.0, 4.5, 1.2, 1.1,
                new ScoreBreakdown(92, 95, 85, 80, 75, 88.0),
                new GuardrailStatus(true, true, true, true, true, false, 12.0, 1.1, 150.0, 0.05, List.of()),
                new ExecutionPlan(TradeSide.LONG, 420.0, 412.0, 436.0, 125, 1000.0, 8.0, 16.0, 2.0),
                filingTime, 420.0, triggerTime
        );
        when(orchestrator.getSnapshot()).thenReturn(Map.of(
                "topSetups", List.of(laterTick),
                "allEvaluated", List.of(laterTick)
        ));

        byte[] csvBytes = reportService.generateReportBytes(today, "csv");
        String csv = new String(csvBytes, StandardCharsets.UTF_8);
        // Bar high=438 vs triggerPrice=420 => +4.29% MFE; bar low=418 => -0.48% MAE; close=432.6 => +3.00% EOD
        assertTrue(csv.contains(",420.00,412.00,436.00,2.00,125,4.29,-0.48,3.00,TGT,"),
                "Expected MFE/MAE/EOD computed from triggerPrice 420.00, got:\n" + csv);
    }
}

