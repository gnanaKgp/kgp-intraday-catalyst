package com.catalyst.terminal.service;

import com.catalyst.terminal.gateway.LlmGateway;
import com.catalyst.terminal.gateway.MarketDataGateway;
import com.catalyst.terminal.gateway.NseFeedGateway;
import com.catalyst.terminal.gateway.InstrumentMasterGateway;
import com.catalyst.terminal.model.*;
import com.catalyst.terminal.repository.CatalystFilingRepository;
import com.catalyst.terminal.repository.WatchlistRepository;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CatalystEvaluatorServiceTest {

    private CatalystFilingRepository filingRepository;
    private WatchlistRepository watchlistRepository;
    private LlmGateway llmGateway;
    private MarketDataGateway marketDataGateway;
    private NseFeedGateway feedGw;
    private TelegramAlertService tg;
    private PipelineMetricsService metricsService;
    private CatalystEvaluatorService evaluatorService;

    @BeforeEach
    void setUp() {
        DataSource ds = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).build();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        filingRepository = new CatalystFilingRepository(jdbc);
        filingRepository.initSchema();
        watchlistRepository = new WatchlistRepository(jdbc);
        watchlistRepository.initSchema();
        jdbc.execute("DELETE FROM catalyst_filings");
        jdbc.execute("DELETE FROM watchlist_items");

        var props = new com.catalyst.terminal.config.AppProperties();
        InstrumentMasterGateway instGw = Mockito.mock(InstrumentMasterGateway.class);
        when(instGw.downloadInstrumentsCsv()).thenReturn(Optional.empty());
        var mapper = new InstrumentMappingService(instGw);

        marketDataGateway = Mockito.mock(MarketDataGateway.class);
        var marketEnrichment = new MarketEnrichmentService(marketDataGateway);

        feedGw = Mockito.mock(NseFeedGateway.class);
        var pdfExtractor = new PdfExtractorService(feedGw, props);
        var firewall = new CatalystFirewall();

        llmGateway = Mockito.mock(LlmGateway.class);
        metricsService = new PipelineMetricsService(filingRepository, props);
        var sse = new SseBroadcastService();
        tg = Mockito.mock(TelegramAlertService.class);

        evaluatorService = new CatalystEvaluatorService(
                mapper, marketEnrichment, pdfExtractor, firewall, llmGateway,
                filingRepository, watchlistRepository, metricsService, sse, tg
        );
    }

    @Test
    void computesExactOrderToMcapPctAndActionableFlag() {
        watchlistRepository.upsert("BONDADA", "Solar EPC watch");
        when(marketDataGateway.fetchSnapshot("BONDADA")).thenReturn(
                new MarketSnapshot("BONDADA", 520.0, 2.1, 5000.0, "YAHOO.NS", Instant.now())
        );
        when(llmGateway.evaluateFiling(eq("BONDADA"), anyString(), anyString(), any())).thenReturn(
                new GeminiCatalystResult(
                        "BONDADA", Direction.BULLISH, 94, FilingCategory.ORDER_WIN,
                        1000.0, 12.0, false,
                        "Won ₹1,000 Cr solar EPC order (20% of MCap)",
                        "Large firm EPC contract represents 20% of current market capitalization.",
                        "Execution timeline risk"
                )
        );

        CatalystFilingRecord saved = evaluatorService.processLiveFiling(
                "uid-1", "BONDADA", "Bondada Engineering Limited", "Firm EPC order ₹1,000 Cr", ""
        );

        assertNotNull(saved.id());
        assertEquals(SignalTier.TIER_1, saved.tier());
        assertEquals(20.0, saved.orderToMcapPct(), 0.01);
        assertTrue(saved.isActionableIntraday());
        assertTrue(saved.watchlistHit());
        assertEquals(1L, filingRepository.countAll());
    }

    @Test
    void enforcesNeutralNotActionableAndClampsScore() {
        when(marketDataGateway.fetchSnapshot("TCS")).thenReturn(MarketSnapshot.empty("TCS"));
        when(llmGateway.evaluateFiling(eq("TCS"), anyString(), anyString(), any())).thenReturn(
                new GeminiCatalystResult(
                        "TCS", Direction.NEUTRAL, 120, FilingCategory.CORPORATE_ACTION,
                        null, null, true,
                        "Routine update", "No impact.", "None"
                )
        );

        CatalystFilingRecord saved = evaluatorService.processLiveFiling(
                "uid-2", "TCS", "Tata Consultancy Services", "Update", ""
        );

        assertEquals(100, saved.catalystScore());
        assertFalse(saved.isActionableIntraday());
    }

    @Test
    void extractsAndAppendsPdfForHighValueFiling() throws Exception {
        String pdfUrl = "https://nsearchives.nseindia.com/corporate/RVNL_27112026_ORDER.pdf";
        byte[] pdfBytes = createSamplePdfBytes("RVNL bagged railway EPC order worth Rs 850 Crore with 24-month execution.");

        when(marketDataGateway.fetchSnapshot("RVNL")).thenReturn(
                new MarketSnapshot("RVNL", 420.0, 1.8, 85000.0, "DHAN", Instant.now())
        );
        when(feedGw.downloadAttachmentBytes(pdfUrl)).thenReturn(pdfBytes);
        when(llmGateway.evaluateFiling(eq("RVNL"), anyString(), anyString(), any())).thenReturn(
                new GeminiCatalystResult(
                        "RVNL", Direction.BULLISH, 88, FilingCategory.ORDER_WIN,
                        850.0, 1.0, true,
                        "Won Rs 850 Cr railway EPC order",
                        "Firm EPC order with 24-month execution timeline.",
                        "Execution delay risk"
                )
        );

        CatalystFilingRecord saved = evaluatorService.processLiveFiling(
                "uid-pdf-1", "RVNL", "Rail Vikas Nigam Limited", "Receipt of Letter of Award for EPC order", pdfUrl
        );

        assertNotNull(saved);
        assertEquals(SignalTier.TIER_2, saved.tier());
        verify(feedGw, times(1)).downloadAttachmentBytes(pdfUrl);

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmGateway).evaluateFiling(eq("RVNL"), anyString(), payloadCaptor.capture(), any());
        String sentText = payloadCaptor.getValue();
        assertTrue(sentText.contains("Receipt of Letter of Award for EPC order"));
        assertTrue(sentText.contains("850 Crore"));
    }

    @Test
    void skipsPdfFetchForNonHighValueFiling() {
        String pdfUrl = "https://nsearchives.nseindia.com/corporate/INFY_27112026_CFO.pdf";
        when(marketDataGateway.fetchSnapshot("INFY")).thenReturn(MarketSnapshot.empty("INFY"));
        when(llmGateway.evaluateFiling(eq("INFY"), anyString(), anyString(), any())).thenReturn(
                new GeminiCatalystResult(
                        "INFY", Direction.NEUTRAL, 45, FilingCategory.CORPORATE_ACTION,
                        null, null, false,
                        "Press release on leadership update",
                        "Routine press release without financial terms.",
                        "None"
                )
        );

        CatalystFilingRecord saved = evaluatorService.processLiveFiling(
                "uid-pdf-2", "INFY", "Infosys Limited", "Press release regarding investor update", pdfUrl
        );

        assertNotNull(saved);
        verify(feedGw, never()).downloadAttachmentBytes(anyString());
    }

    @Test
    void fallsBackToHeadlineWhenPdfDownloadTimesOut() {
        String pdfUrl = "https://nsearchives.nseindia.com/corporate/BEL_27112026_APPROVAL.pdf";
        String headline = "Company receives USFDA approval for new oncology formulation";

        when(marketDataGateway.fetchSnapshot("BEL")).thenReturn(MarketSnapshot.empty("BEL"));
        when(feedGw.downloadAttachmentBytes(pdfUrl)).thenThrow(new RuntimeException("Read timed out"));
        when(llmGateway.evaluateFiling(eq("BEL"), anyString(), anyString(), any())).thenReturn(
                new GeminiCatalystResult(
                        "BEL", Direction.BULLISH, 85, FilingCategory.REGULATORY,
                        null, null, true,
                        "USFDA approval received",
                        "Positive regulatory milestone.",
                        "Commercial ramp-up risk"
                )
        );

        CatalystFilingRecord saved = evaluatorService.processLiveFiling(
                "uid-pdf-3", "BEL", "Bharat Electronics Limited", headline, pdfUrl
        );

        assertNotNull(saved);
        assertEquals(85, saved.catalystScore());
        verify(feedGw, times(1)).downloadAttachmentBytes(pdfUrl);

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmGateway).evaluateFiling(eq("BEL"), anyString(), payloadCaptor.capture(), any());
        assertEquals(headline, payloadCaptor.getValue());
    }

    @Test
    void deduplicatesSameDayCrossExchangeFilingsWithoutSecondSaveOrTelegramAlert() {
        when(marketDataGateway.fetchSnapshot("RVNL")).thenReturn(
                new MarketSnapshot("RVNL", 420.0, 2.0, 85000.0, "DHAN", Instant.now())
        );
        when(llmGateway.evaluateFiling(eq("RVNL"), anyString(), anyString(), any())).thenReturn(
                new GeminiCatalystResult(
                        "RVNL", Direction.BULLISH, 88, FilingCategory.ORDER_WIN,
                        850.0, 1.0, true,
                        "Won Rs 850 Cr railway EPC order", "Strong order", "Delay"
                )
        );

        CatalystFilingRecord first = evaluatorService.processLiveFiling(
                "NSE_RVNL_001", "RVNL", "Rail Vikas Nigam Limited",
                "RVNL bagged railway EPC order worth Rs 850 Cr", ""
        );
        // Second filing arrives hours later from BSE with different UID and slightly different wording
        CatalystFilingRecord second = evaluatorService.processLiveFiling(
                "BSE_RVNL_999", "RVNL", "Rail Vikas Nigam Limited",
                "Rail Vikas Nigam receives EPC contract valued at Rs 850 Cr", ""
        );

        assertNotNull(first);
        assertNotNull(second);
        assertEquals(first.id(), second.id());
        assertEquals(1L, filingRepository.countAll(), "Duplicate same-day order must not insert a 2nd row");
        verify(tg, times(1)).notifyIfEligible(any());
    }

    @Test
    void capsNoiseCategoryScoreAt39AndForcesNoiseTier() {
        when(marketDataGateway.fetchSnapshot("TCS")).thenReturn(MarketSnapshot.empty("TCS"));
        when(llmGateway.evaluateFiling(eq("TCS"), anyString(), anyString(), any())).thenReturn(
                new GeminiCatalystResult(
                        "TCS", Direction.BULLISH, 60, FilingCategory.NOISE,
                        null, null, true,
                        "Routine compliance intimation", "No material catalyst.", "None"
                )
        );

        CatalystFilingRecord saved = evaluatorService.processLiveFiling(
                "uid-noise-60", "TCS", "Tata Consultancy Services", "Routine compliance", ""
        );

        assertEquals(39, saved.catalystScore());
        assertEquals(SignalTier.NOISE, saved.tier());
        assertFalse(saved.isActionableIntraday());
    }

    @Test
    void deduplicatesSameDayNonOrderWinRegulatoryFilingsBySymbolAndCategory() {
        when(marketDataGateway.fetchSnapshot("GPIL")).thenReturn(
                new MarketSnapshot("GPIL", 950.0, 1.5, 12000.0, "DHAN", Instant.now())
        );
        when(llmGateway.evaluateFiling(eq("GPIL"), anyString(), anyString(), any())).thenReturn(
                new GeminiCatalystResult(
                        "GPIL", Direction.BULLISH, 82, FilingCategory.REGULATORY,
                        null, null, true,
                        "Consent to operate received for steel plant expansion",
                        "Positive regulatory clearance.", "Execution delay"
                )
        );

        CatalystFilingRecord first = evaluatorService.processLiveFiling(
                "NSE_GPIL_1011", "GPIL", "Godawari Power and Ispat Limited",
                "Intimation of receipt of Consent to Operate from Pollution Control Board", ""
        );
        // Second filing arrives 2 hours later with completely different wording and no orderValueCr
        CatalystFilingRecord second = evaluatorService.processLiveFiling(
                "BSE_GPIL_1219", "GPIL", "Godawari Power and Ispat Limited",
                "Update on statutory environmental clearance for captive power unit", ""
        );

        assertNotNull(first);
        assertNotNull(second);
        assertEquals(first.id(), second.id());
        assertEquals(1L, filingRepository.countAll(), "Same-day non-order-win category duplicate must not insert a 2nd row");
        verify(tg, times(1)).notifyIfEligible(any());
        assertEquals(1L, metricsService.getFilingsDeduplicated());
    }

    private static byte[] createSamplePdfBytes(String text) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 700);
                cs.showText(text);
                cs.endText();
            }
            doc.save(out);
            return out.toByteArray();
        }
    }
}

