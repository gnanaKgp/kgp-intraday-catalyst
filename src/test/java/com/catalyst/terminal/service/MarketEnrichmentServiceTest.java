package com.catalyst.terminal.service;

import com.catalyst.terminal.gateway.MarketDataGateway;
import com.catalyst.terminal.model.MarketSnapshot;
import com.catalyst.terminal.repository.SymbolFundamentalsRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MarketEnrichmentServiceTest {

    private SymbolFundamentalsRepository fundamentalsRepo;
    private MarketDataGateway yahooGateway;
    private MarketEnrichmentService enrichmentService;

    @BeforeEach
    void setUp() {
        DataSource ds = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).build();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        fundamentalsRepo = new SymbolFundamentalsRepository(jdbc);
        fundamentalsRepo.initSchema();
        jdbc.execute("DELETE FROM symbol_fundamentals");

        yahooGateway = Mockito.mock(MarketDataGateway.class);
        enrichmentService = new MarketEnrichmentService(yahooGateway, null, null, null, null, fundamentalsRepo);
    }

    @Test
    void persistsFetchedMarketCapToH2AndServesAcrossServiceRestart() {
        when(yahooGateway.fetchSnapshot("MANINDS")).thenReturn(
                new MarketSnapshot("MANINDS", 730.0, 2.5, 4500.0, "YAHOO.NS", Instant.now())
        );

        MarketSnapshot first = enrichmentService.enrich("MANINDS", null);
        assertEquals(4500.0, first.marketCapCr(), 0.01);
        assertEquals(4500.0, fundamentalsRepo.findFresh("MANINDS", MarketEnrichmentService.MCAP_CACHE_TTL)
                .orElseThrow().marketCapCr(), 0.01);

        // Simulate restart with a fresh MarketEnrichmentService where Yahoo later misses marketCapCr
        MarketDataGateway flakyYahoo = Mockito.mock(MarketDataGateway.class);
        when(flakyYahoo.fetchSnapshot("MANINDS")).thenReturn(
                new MarketSnapshot("MANINDS", 735.0, 3.0, null, "YAHOO.NS", Instant.now())
        );
        MarketEnrichmentService restarted = new MarketEnrichmentService(flakyYahoo, null, null, null, null, fundamentalsRepo);
        restarted.warmMemoryFromH2();

        MarketSnapshot afterRestart = restarted.enrich("MANINDS", null);
        assertEquals(735.0, afterRestart.ltp(), 0.01);
        assertEquals(4500.0, afterRestart.marketCapCr(), 0.01);
    }

    @Test
    void preWarmSkipsCachedSymbolsAndPopulatesMissingOnes() {
        fundamentalsRepo.upsert("RVNL", 85000.0, "SEED");
        enrichmentService.warmMemoryFromH2();

        when(yahooGateway.fetchSnapshot("SUKHJITS")).thenReturn(
                new MarketSnapshot("SUKHJITS", 173.0, 4.0, 950.0, "YAHOO.NS", Instant.now())
        );

        int warmed = enrichmentService.preWarmMarketCaps(List.of("RVNL", "SUKHJITS"));
        assertEquals(1, warmed);
        verify(yahooGateway, never()).fetchSnapshot("RVNL");
        verify(yahooGateway, times(1)).fetchSnapshot("SUKHJITS");
        assertEquals(950.0, fundamentalsRepo.findFresh("SUKHJITS", MarketEnrichmentService.MCAP_CACHE_TTL)
                .orElseThrow().marketCapCr(), 0.01);
    }
}

