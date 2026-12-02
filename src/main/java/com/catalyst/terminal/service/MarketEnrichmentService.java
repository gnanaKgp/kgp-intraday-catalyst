package com.catalyst.terminal.service;

import com.catalyst.terminal.gateway.MarketDataGateway;
import com.catalyst.terminal.model.MarketSnapshot;
import com.catalyst.terminal.model.funnel.DhanQuote;
import com.catalyst.terminal.repository.SymbolFundamentalsRepository;
import com.catalyst.terminal.service.dhan.DhanAuthService;
import com.catalyst.terminal.service.dhan.DhanInstrumentService;
import com.catalyst.terminal.service.dhan.DhanMarketGateway;
import com.catalyst.terminal.service.dhan.DhanWebSocketFeedService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class MarketEnrichmentService {

    private static final Logger log = LoggerFactory.getLogger(MarketEnrichmentService.class);
    private static final Duration SNAPSHOT_TTL = Duration.ofSeconds(15);
    static final Duration MCAP_CACHE_TTL = Duration.ofDays(7);

    private final MarketDataGateway marketDataGateway;
    private final DhanAuthService dhanAuthService;
    private final DhanInstrumentService dhanInstrumentService;
    private final DhanMarketGateway dhanMarketGateway;
    private final DhanWebSocketFeedService dhanWebSocketFeedService;
    private final SymbolFundamentalsRepository fundamentalsRepository;
    private final Map<String, MarketSnapshot> snapshotCache = new ConcurrentHashMap<>();
    private final Map<String, CachedMcap> mcapCache = new ConcurrentHashMap<>();

    public MarketEnrichmentService(MarketDataGateway marketDataGateway) {
        this(marketDataGateway, null, null, null, null, null);
    }

    public MarketEnrichmentService(
            MarketDataGateway marketDataGateway,
            DhanAuthService dhanAuthService,
            DhanInstrumentService dhanInstrumentService,
            DhanMarketGateway dhanMarketGateway,
            DhanWebSocketFeedService dhanWebSocketFeedService
    ) {
        this(marketDataGateway, dhanAuthService, dhanInstrumentService, dhanMarketGateway, dhanWebSocketFeedService, null);
    }

    @Autowired
    public MarketEnrichmentService(
            MarketDataGateway marketDataGateway,
            DhanAuthService dhanAuthService,
            DhanInstrumentService dhanInstrumentService,
            DhanMarketGateway dhanMarketGateway,
            DhanWebSocketFeedService dhanWebSocketFeedService,
            SymbolFundamentalsRepository fundamentalsRepository
    ) {
        this.marketDataGateway = marketDataGateway;
        this.dhanAuthService = dhanAuthService;
        this.dhanInstrumentService = dhanInstrumentService;
        this.dhanMarketGateway = dhanMarketGateway;
        this.dhanWebSocketFeedService = dhanWebSocketFeedService;
        this.fundamentalsRepository = fundamentalsRepository;
    }

    @PostConstruct
    public void warmMemoryFromH2() {
        if (fundamentalsRepository == null) return;
        fundamentalsRepository.findAllFresh(MCAP_CACHE_TTL)
                .forEach((sym, f) -> mcapCache.put(sym, new CachedMcap(f.marketCapCr(), f.updatedAt())));
        if (!mcapCache.isEmpty()) {
            log.info("Loaded {} cached symbol market caps from H2 symbol_fundamentals.", mcapCache.size());
        }
    }

    public MarketSnapshot enrich(String symbol, Double marketCapOverrideCr) {
        if (symbol == null || symbol.isBlank()) {
            return MarketSnapshot.empty("UNKNOWN");
        }
        String key = symbol.trim().toUpperCase();
        MarketSnapshot base = snapshotCache.get(key);

        if (base == null || Duration.between(base.fetchedAt(), Instant.now()).compareTo(SNAPSHOT_TTL) > 0) {
            base = tryDhanSnapshot(key).orElseGet(() -> marketDataGateway.fetchSnapshot(key));
            if (base != null && base.marketCapCr() != null && base.marketCapCr() > 0) {
                cacheMarketCap(key, base.marketCapCr(), base.source());
            } else if (base != null && (base.marketCapCr() == null || base.marketCapCr() <= 0)) {
                Double cachedMcap = getCachedMarketCapCr(key);
                if (cachedMcap != null && cachedMcap > 0) {
                    base = new MarketSnapshot(base.symbol(), base.ltp(), base.dayChangePct(), cachedMcap, base.source(), base.fetchedAt());
                }
            }
            if (base != null) {
                snapshotCache.put(key, base);
            }
        }

        if (marketCapOverrideCr != null && marketCapOverrideCr > 0) {
            return new MarketSnapshot(
                    key,
                    base != null ? base.ltp() : null,
                    base != null ? base.dayChangePct() : null,
                    marketCapOverrideCr,
                    "MANUAL_OVERRIDE",
                    Instant.now()
            );
        }

        return base != null ? base : MarketSnapshot.empty(key);
    }

    private Optional<MarketSnapshot> tryDhanSnapshot(String symbol) {
        if (dhanAuthService == null || !dhanAuthService.isConfigured() || dhanInstrumentService == null) {
            return Optional.empty();
        }
        Optional<String> secIdOpt = dhanInstrumentService.getSecurityId(symbol);
        if (secIdOpt.isEmpty()) {
            return Optional.empty();
        }
        String secId = secIdOpt.get();
        if (dhanWebSocketFeedService != null) {
            Optional<DhanQuote> wsQuote = dhanWebSocketFeedService.getLiveQuote(secId);
            if (wsQuote.isPresent() && wsQuote.get().ltp() > 0) {
                DhanQuote q = wsQuote.get();
                return Optional.of(enrichWithDhanCompanyInfoAndFallback(symbol, secId, q.ltp(), q.dayChangePct(), "DHAN_WS", q.fetchedAt()));
            }
        }
        if (dhanMarketGateway != null) {
            Map<String, DhanQuote> quotes = dhanMarketGateway.fetchQuotes(List.of(secId), List.of());
            DhanQuote q = quotes.get(secId);
            if (q != null && q.ltp() > 0) {
                return Optional.of(enrichWithDhanCompanyInfoAndFallback(symbol, secId, q.ltp(), q.dayChangePct(), "DHAN_REST", q.fetchedAt()));
            }
        }
        return Optional.empty();
    }

    private MarketSnapshot enrichWithDhanCompanyInfoAndFallback(
            String symbol,
            String secId,
            double ltp,
            double dayChangePct,
            String source,
            Instant fetchedAt
    ) {
        Double mcapCr = getCachedMarketCapCr(symbol);
        if (mcapCr == null && dhanMarketGateway != null) {
            mcapCr = dhanMarketGateway.fetchMarketCapCr(secId);
            if (mcapCr != null && mcapCr > 0) {
                cacheMarketCap(symbol, mcapCr, "DHAN_COMPANY_INFO");
            }
        }
        double effectiveChg = dayChangePct;
        if (effectiveChg == 0.0 || mcapCr == null) {
            MarketSnapshot yahoo = marketDataGateway.fetchSnapshot(symbol);
            if (yahoo != null) {
                if (effectiveChg == 0.0 && yahoo.dayChangePct() != null) {
                    effectiveChg = yahoo.dayChangePct();
                }
                if (mcapCr == null && yahoo.marketCapCr() != null && yahoo.marketCapCr() > 0) {
                    mcapCr = yahoo.marketCapCr();
                    cacheMarketCap(symbol, mcapCr, "YAHOO");
                }
            }
        }
        return new MarketSnapshot(symbol, ltp, effectiveChg, mcapCr, source, fetchedAt);
    }

    /**
     * Pre-warms missing symbol market caps during the 08:00 IST morning sweep
     * while respecting DhanHQ / Yahoo rate limits.
     */
    public int preWarmMarketCaps(Collection<String> symbols) {
        if (symbols == null || symbols.isEmpty()) return 0;
        int warmed = 0;
        int attempts = 0;
        for (String raw : symbols) {
            if (raw == null || raw.isBlank()) continue;
            String sym = raw.trim().toUpperCase();
            if (getCachedMarketCapCr(sym) != null) continue;
            if (attempts >= 40) break;
            attempts++;

            Double mcap = null;
            String src = null;
            if (dhanAuthService != null && dhanAuthService.isConfigured()
                    && dhanInstrumentService != null && dhanMarketGateway != null) {
                Optional<String> secIdOpt = dhanInstrumentService.getSecurityId(sym);
                if (secIdOpt.isPresent()) {
                    mcap = dhanMarketGateway.fetchMarketCapCr(secIdOpt.get());
                    src = "DHAN_PREWARM";
                }
            }
            if ((mcap == null || mcap <= 0)) {
                MarketSnapshot yahoo = marketDataGateway.fetchSnapshot(sym);
                if (yahoo != null && yahoo.marketCapCr() != null && yahoo.marketCapCr() > 0) {
                    mcap = yahoo.marketCapCr();
                    src = "YAHOO_PREWARM";
                }
            }
            if (mcap != null && mcap > 0) {
                cacheMarketCap(sym, mcap, src);
                warmed++;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return warmed;
    }

    private Double getCachedMarketCapCr(String symbol) {
        CachedMcap mem = mcapCache.get(symbol);
        if (mem != null && mem.mcapCr() > 0
                && Duration.between(mem.fetchedAt(), Instant.now()).compareTo(MCAP_CACHE_TTL) <= 0) {
            return mem.mcapCr();
        }
        if (fundamentalsRepository != null) {
            var dbOpt = fundamentalsRepository.findFresh(symbol, MCAP_CACHE_TTL);
            if (dbOpt.isPresent()) {
                double mcap = dbOpt.get().marketCapCr();
                mcapCache.put(symbol, new CachedMcap(mcap, dbOpt.get().updatedAt()));
                return mcap;
            }
        }
        return null;
    }

    private void cacheMarketCap(String symbol, double mcapCr, String source) {
        if (mcapCr <= 0) return;
        mcapCache.put(symbol, new CachedMcap(mcapCr, Instant.now()));
        if (fundamentalsRepository != null) {
            fundamentalsRepository.upsert(symbol, mcapCr, source);
        }
    }

    private record CachedMcap(double mcapCr, Instant fetchedAt) {}
}

