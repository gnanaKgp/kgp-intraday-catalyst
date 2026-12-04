package com.catalyst.terminal.service.dhan;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Live intraday margin verification via DhanHQ v2 (/v2/margincalculator/multi and /v2/fundlimit).
 * Never assumes 5x leverage; marks symbols MARGIN_UNVERIFIED on API failures or stale caches.
 */
@Service
public class DhanMarginService {

    public enum MarginStatus {
        VERIFIED,
        MARGIN_UNVERIFIED,
        API_ERROR
    }

    public record MarginResult(
            String symbol,
            String securityId,
            String productType,
            double orderNotional,
            double requiredMargin,
            double actualLeverage,
            int maxPermittedQty,
            Instant fetchedAt,
            MarginStatus status,
            String errorMessage
    ) {
        public boolean isEligible() {
            return status == MarginStatus.VERIFIED && requiredMargin > 0 && actualLeverage > 0;
        }
    }

    public record FundLimitSnapshot(
            double availableBalance,
            double sodLimit,
            double withdrawableBalance,
            double safeUsableMargin,
            Instant fetchedAt,
            boolean valid
    ) {}

    private static final Duration MARGIN_CACHE_TTL = Duration.ofMinutes(15);
    private static final double MARGIN_SAFETY_BUFFER = 0.90; // 10% buffer for intraday VaR+ELM spikes
    private static final int PROBE_QTY = 100;

    private final DhanMarketGateway marketGateway;
    private final Map<String, MarginResult> marginCache = new ConcurrentHashMap<>();

    public DhanMarginService(DhanMarketGateway marketGateway) {
        this.marketGateway = marketGateway;
    }

    /**
     * Queries live INTRADAY margin for a single NSE_EQ scrip and caches for 15 minutes.
     * Returns MARGIN_UNVERIFIED / API_ERROR if DhanHQ fails (never falls back to 5x).
     */
    public MarginResult checkIntradayMargin(String symbol, String securityId, double price, String transactionType, double availableMargin) {
        if (securityId == null || securityId.isBlank() || price <= 0) {
            return new MarginResult(symbol, securityId, "INTRADAY", 0.0, 0.0, 0.0, 0,
                    Instant.now(), MarginStatus.MARGIN_UNVERIFIED, "Invalid securityId or price");
        }

        String cacheKey = securityId.trim() + ":" + transactionType;
        MarginResult cached = marginCache.get(cacheKey);
        if (cached != null && Duration.between(cached.fetchedAt(), Instant.now()).compareTo(MARGIN_CACHE_TTL) < 0) {
            int maxQty = computeMaxQty(availableMargin, cached.requiredMargin() / PROBE_QTY);
            return new MarginResult(
                    cached.symbol(), cached.securityId(), cached.productType(),
                    cached.orderNotional(), cached.requiredMargin(), cached.actualLeverage(),
                    maxQty, cached.fetchedAt(), cached.status(), cached.errorMessage()
            );
        }

        Map<String, Object> scrip = new LinkedHashMap<>();
        scrip.put("exchangeSegment", "NSE_EQ");
        scrip.put("transactionType", transactionType != null ? transactionType : "BUY");
        scrip.put("quantity", PROBE_QTY);
        scrip.put("productType", "INTRADAY");
        scrip.put("securityId", securityId.trim());
        scrip.put("price", price);
        scrip.put("triggerPrice", 0);

        JsonNode root = marketGateway.fetchMultiMargin(List.of(scrip), false, false);
        Instant now = Instant.now();
        if (root == null || root.isMissingNode()) {
            return new MarginResult(symbol, securityId, "INTRADAY", 0.0, 0.0, 0.0, 0,
                    now, MarginStatus.API_ERROR, "DhanHQ margincalculator/multi returned null");
        }

        double equityMargin = root.path("equityMargin").asDouble(0.0);
        double totalMargin = root.path("totalMargin").asDouble(0.0);
        double requiredMargin = equityMargin > 0 ? equityMargin : totalMargin;

        if (requiredMargin <= 0) {
            return new MarginResult(symbol, securityId, "INTRADAY", 0.0, 0.0, 0.0, 0,
                    now, MarginStatus.MARGIN_UNVERIFIED, "Margin returned <= 0 (ineligible for MIS)");
        }

        double notional = price * PROBE_QTY;
        double actualLeverage = Math.round((notional / requiredMargin) * 100.0) / 100.0;
        double marginPerShare = requiredMargin / PROBE_QTY;
        int maxQty = computeMaxQty(availableMargin, marginPerShare);

        MarginResult result = new MarginResult(
                symbol, securityId.trim(), "INTRADAY",
                Math.round(notional * 100.0) / 100.0,
                Math.round(requiredMargin * 100.0) / 100.0,
                actualLeverage, maxQty, now, MarginStatus.VERIFIED, null
        );
        marginCache.put(cacheKey, result);
        return result;
    }

    public FundLimitSnapshot fetchFundLimit() {
        JsonNode root = marketGateway.fetchFundLimit();
        Instant now = Instant.now();
        if (root == null || root.isMissingNode()) {
            return new FundLimitSnapshot(0.0, 0.0, 0.0, 0.0, now, false);
        }
        // DhanHQ v2 uses 'availabelBalance' (sic) in fundlimit response; support both spellings defensively
        double avail = root.has("availabelBalance")
                ? root.path("availabelBalance").asDouble(0.0)
                : root.path("availableBalance").asDouble(0.0);
        double sod = root.path("sodLimit").asDouble(0.0);
        double withdrawable = root.path("withdrawableBalance").asDouble(0.0);
        double safeMargin = Math.max(0.0, avail * MARGIN_SAFETY_BUFFER);
        return new FundLimitSnapshot(avail, sod, withdrawable, safeMargin, now, true);
    }

    public void clearCache() {
        marginCache.clear();
    }

    private static int computeMaxQty(double availableMargin, double marginPerShare) {
        if (availableMargin <= 0 || marginPerShare <= 0) {
            return 0;
        }
        return (int) Math.floor((availableMargin * MARGIN_SAFETY_BUFFER) / marginPerShare);
    }
}

