package com.catalyst.terminal.service;

import com.catalyst.terminal.gateway.LlmGateway;
import com.catalyst.terminal.model.*;
import com.catalyst.terminal.repository.CatalystFilingRepository;
import com.catalyst.terminal.repository.WatchlistRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class CatalystEvaluatorService {

    private static final Logger log = LoggerFactory.getLogger(CatalystEvaluatorService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int LIVE_PDF_MAX_PAGES = 3;
    private static final int LIVE_PDF_MAX_CHARS = 6000;
    private static final Set<FilingCategory> SAME_DAY_CATEGORY_DEDUP = EnumSet.of(
            FilingCategory.REGULATORY,
            FilingCategory.JOINT_VENTURE,
            FilingCategory.CORPORATE_ACTION,
            FilingCategory.EARNINGS
    );

    private final InstrumentMappingService instrumentMapper;
    private final MarketEnrichmentService marketEnrichment;
    private final PdfExtractorService pdfExtractor;
    private final CatalystFirewall firewall;
    private final LlmGateway llmGateway;
    private final CatalystFilingRepository filingRepository;
    private final WatchlistRepository watchlistRepository;
    private final PipelineMetricsService metricsService;
    private final SseBroadcastService sseBroadcast;
    private final TelegramAlertService telegramAlertService;
    private final Queue<PendingLiveFiling> retryQueue = new ConcurrentLinkedQueue<>();
    private final Map<String, CatalystFilingRecord> dailyDedupMap = new ConcurrentHashMap<>();
    private final AtomicReference<LocalDate> dedupSessionDate = new AtomicReference<>(LocalDate.now(IST));
    private ApplicationEventPublisher eventPublisher;

    @Autowired(required = false)
    public void setEventPublisher(ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    public CatalystEvaluatorService(
            InstrumentMappingService instrumentMapper,
            MarketEnrichmentService marketEnrichment,
            PdfExtractorService pdfExtractor,
            CatalystFirewall firewall,
            LlmGateway llmGateway,
            CatalystFilingRepository filingRepository,
            WatchlistRepository watchlistRepository,
            PipelineMetricsService metricsService,
            SseBroadcastService sseBroadcast,
            TelegramAlertService telegramAlertService
    ) {
        this.instrumentMapper = instrumentMapper;
        this.marketEnrichment = marketEnrichment;
        this.pdfExtractor = pdfExtractor;
        this.firewall = firewall;
        this.llmGateway = llmGateway;
        this.filingRepository = filingRepository;
        this.watchlistRepository = watchlistRepository;
        this.metricsService = metricsService;
        this.sseBroadcast = sseBroadcast;
        this.telegramAlertService = telegramAlertService;
    }

    public CatalystFilingRecord processLiveFiling(
            String filingUid,
            String rawSymbol,
            String companyName,
            String headline,
            String attachmentUrl
    ) {
        if (filingRepository.existsByFilingUid(filingUid)) {
            return null;
        }
        String baseHeadline = headline != null ? headline : "";
        String filingPayload = baseHeadline;

        if (PdfExtractorService.isValidPdfUrl(attachmentUrl)
                && firewall.isHighValueForPdf(companyName, baseHeadline)) {
            String pdfText = pdfExtractor.extractFromUrl(attachmentUrl, LIVE_PDF_MAX_PAGES, LIVE_PDF_MAX_CHARS);
            if (!pdfText.isBlank()) {
                filingPayload = baseHeadline.isBlank()
                        ? pdfText
                        : baseHeadline + "\n\n--- EXTRACTED PDF DISCLOSURE ---\n" + pdfText;
            }
        }
        return evaluateAndPersist(filingUid, rawSymbol, companyName, headline, filingPayload, attachmentUrl, null, "LIVE_FEED", 0);
    }

    public CatalystFilingRecord processManualAnalysis(AnalyzeFilingRequest req, byte[] uploadedPdfBytes) {
        String extracted = uploadedPdfBytes != null && uploadedPdfBytes.length > 0
                ? pdfExtractor.extractFromBytes(uploadedPdfBytes)
                : "";
        if (extracted.isBlank() && req.attachmentUrl() != null && !req.attachmentUrl().isBlank()) {
            extracted = pdfExtractor.extractFromUrl(req.attachmentUrl());
        }
        String textToAnalyze = !extracted.isBlank()
                ? extracted
                : (req.filingText() != null && !req.filingText().isBlank() ? req.filingText() : req.headline());

        if (textToAnalyze == null || textToAnalyze.isBlank()) {
            throw new IllegalArgumentException("Provide filingText, headline, attachmentUrl, or a readable PDF file.");
        }

        String uid = "MANUAL_" + System.currentTimeMillis();
        return evaluateAndPersist(
                uid,
                req.symbol(),
                req.companyName(),
                req.headline() != null && !req.headline().isBlank() ? req.headline() : "Manual Filing Analysis",
                textToAnalyze,
                req.attachmentUrl(),
                req.marketCapCrOverride(),
                "MANUAL_SANDBOX",
                0
        );
    }

    @Scheduled(fixedDelay = 30000)
    public void processRetryQueue() {
        int batch = Math.min(3, retryQueue.size());
        for (int i = 0; i < batch; i++) {
            PendingLiveFiling p = retryQueue.poll();
            if (p == null) break;
            if (filingRepository.existsByFilingUid(p.filingUid())) continue;
            evaluateAndPersist(
                    p.filingUid(), p.symbol(), p.companyName(), p.headline(),
                    p.filingText(), p.attachmentUrl(), null, "LIVE_FEED_RETRY", p.attempt()
            );
        }
    }

    private CatalystFilingRecord evaluateAndPersist(
            String filingUid,
            String rawSymbol,
            String companyName,
            String headline,
            String filingText,
            String attachmentUrl,
            Double marketCapOverrideCr,
            String sourceMode,
            int retryAttempt
    ) {
        String symbol = instrumentMapper.resolveSymbol(rawSymbol, companyName);
        resetDedupIfNewDay();

        // Check headline fingerprint before spending LLM quota
        String headlineKey = buildHeadlineDedupKey(symbol, headline);
        if (!headlineKey.isBlank() && dailyDedupMap.containsKey(headlineKey)) {
            log.info("Skipped same-day duplicate headline for {} ({})", symbol, filingUid);
            metricsService.incrementFilingsDeduplicated();
            return dailyDedupMap.get(headlineKey);
        }

        MarketSnapshot market = marketEnrichment.enrich(symbol, marketCapOverrideCr);

        metricsService.incrementAiEvaluated();
        metricsService.recordEvent("AI_EVAL", "INFO", symbol, "Scoring filing with institutional rubric...");

        GeminiCatalystResult rawResult = llmGateway.evaluateFiling(symbol, companyName, filingText, market);
        if (isUpstreamUnavailable(rawResult)) {
            if ("MANUAL_SANDBOX".equals(sourceMode)) {
                metricsService.recordEvent("AI_EVAL", "WARN", symbol,
                        "Gemini upstream unavailable (503); skipped saving fallback record.");
                throw new IllegalStateException("Gemini API is temporarily unavailable (503). Please retry in a few seconds.");
            }
            if (retryAttempt < 3 && retryQueue.size() < 50) {
                retryQueue.offer(new PendingLiveFiling(
                        filingUid, symbol, companyName, headline, filingText, attachmentUrl, retryAttempt + 1
                ));
                metricsService.recordEvent("AI_EVAL", "WARN", symbol,
                        "Gemini unavailable; queued for retry #" + (retryAttempt + 1));
            } else {
                metricsService.recordEvent("AI_EVAL", "WARN", symbol,
                        "Gemini unavailable after retries; skipped persisting bogus NOISE record.");
            }
            return null;
        }

        CatalystFilingRecord validated = applyDeterministicGuardrails(
                filingUid, symbol, companyName, headline, attachmentUrl, market, rawResult, sourceMode
        );

        String orderKey = buildOrderDedupKey(validated.symbol(), validated.category(), validated.orderValueCr());
        if (!orderKey.isBlank() && dailyDedupMap.containsKey(orderKey)) {
            log.info("Deduplicated same-day {} filing for {} (key={}) — skipping duplicate save & Telegram alert.",
                    validated.category(), validated.symbol(), orderKey);
            metricsService.incrementFilingsDeduplicated();
            return dailyDedupMap.get(orderKey);
        }

        String categoryKey = buildCategoryDedupKey(validated.symbol(), validated.category(), validated.orderValueCr());
        if (!categoryKey.isBlank() && dailyDedupMap.containsKey(categoryKey)) {
            log.info("Deduplicated same-day {} filing for {} (key={}) — skipping duplicate save & Telegram alert.",
                    validated.category(), validated.symbol(), categoryKey);
            metricsService.incrementFilingsDeduplicated();
            return dailyDedupMap.get(categoryKey);
        }

        CatalystFilingRecord saved = filingRepository.save(validated);
        if (!headlineKey.isBlank()) {
            dailyDedupMap.putIfAbsent(headlineKey, saved);
        }
        if (!orderKey.isBlank()) {
            dailyDedupMap.putIfAbsent(orderKey, saved);
        }
        if (!categoryKey.isBlank()) {
            dailyDedupMap.putIfAbsent(categoryKey, saved);
        }
        sseBroadcast.broadcastFiling(saved);
        if (eventPublisher != null) {
            eventPublisher.publishEvent(saved);
        }

        String level = saved.tier() == SignalTier.TIER_1 ? "SUCCESS"
                : (saved.tier() == SignalTier.TIER_2 ? "INFO" : "WARN");
        metricsService.recordEvent("SCORED", level, saved.symbol(),
                String.format("[%s | %d/100 | %s] %s",
                        saved.tier().name(), saved.catalystScore(), saved.direction().name(), saved.headlineSummary()));

        telegramAlertService.notifyIfEligible(saved);
        log.info("Scored {} ({}) -> {} | Score: {} | Category: {} | Actionable: {}",
                saved.symbol(), saved.companyName(), saved.direction(), saved.catalystScore(),
                saved.category(), saved.isActionableIntraday());

        return saved;
    }

    private void resetDedupIfNewDay() {
        LocalDate today = LocalDate.now(IST);
        LocalDate prev = dedupSessionDate.get();
        if (!today.equals(prev) && dedupSessionDate.compareAndSet(prev, today)) {
            dailyDedupMap.clear();
        }
    }

    static String buildOrderDedupKey(String symbol, FilingCategory category, Double orderValueCr) {
        if (symbol == null || symbol.isBlank() || category == null || orderValueCr == null || orderValueCr <= 0) {
            return "";
        }
        return symbol.trim().toUpperCase(Locale.ROOT) + ":" + category.name() + ":" + Math.round(orderValueCr);
    }

    static String buildCategoryDedupKey(String symbol, FilingCategory category, Double orderValueCr) {
        if (symbol == null || symbol.isBlank() || category == null
                || !SAME_DAY_CATEGORY_DEDUP.contains(category)
                || (orderValueCr != null && orderValueCr > 0)) {
            return "";
        }
        return symbol.trim().toUpperCase(Locale.ROOT) + ":" + category.name();
    }

    static String buildHeadlineDedupKey(String symbol, String headline) {
        if (symbol == null || symbol.isBlank() || headline == null || headline.isBlank()) {
            return "";
        }
        String fp = headline.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9\\s]", " ")
                .replaceAll("\\b(limited|ltd|has|informed|the|exchange|regarding|subject|of|and|a|an|for|to|in)\\b", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (fp.length() > 64) {
            fp = fp.substring(0, 64);
        }
        return fp.isBlank() ? "" : symbol.trim().toUpperCase(Locale.ROOT) + ":" + fp;
    }

    private static boolean isUpstreamUnavailable(GeminiCatalystResult raw) {
        return raw != null
                && "Evaluation unavailable".equals(raw.headlineSummary())
                && "Upstream API error".equals(raw.keyRisk());
    }

    private record PendingLiveFiling(
            String filingUid,
            String symbol,
            String companyName,
            String headline,
            String filingText,
            String attachmentUrl,
            int attempt
    ) {}

    CatalystFilingRecord applyDeterministicGuardrails(
            String filingUid,
            String symbol,
            String companyName,
            String headline,
            String attachmentUrl,
            MarketSnapshot market,
            GeminiCatalystResult raw,
            String sourceMode
    ) {
        int clampedScore = Math.max(0, Math.min(100, raw != null ? raw.catalystScore() : 0));
        Direction direction = (raw != null && raw.direction() != null) ? raw.direction() : Direction.NEUTRAL;
        FilingCategory category = (raw != null && raw.category() != null) ? raw.category() : FilingCategory.NOISE;

        // Deterministic NOISE cap: NOISE filings must never exceed 39 or trigger Tier 3/actionable alerts
        if (category == FilingCategory.NOISE) {
            clampedScore = Math.min(clampedScore, 39);
        }

        Double orderValueCr = raw != null ? raw.orderValueCr() : null;
        Double marketCapCr = market != null ? market.marketCapCr() : null;
        Double orderToMcapPct = raw != null ? raw.orderToMcapPct() : null;

        if (orderValueCr != null && orderValueCr > 0 && marketCapCr != null && marketCapCr > 0) {
            orderToMcapPct = Math.round(((orderValueCr / marketCapCr) * 100.0) * 100.0) / 100.0;
        }

        boolean actionable = category != FilingCategory.NOISE && clampedScore >= 70 && direction != Direction.NEUTRAL;
        SignalTier tier = category == FilingCategory.NOISE ? SignalTier.NOISE : SignalTier.fromScore(clampedScore);
        boolean watchlistHit = watchlistRepository.exists(symbol);

        String summary = (raw != null && raw.headlineSummary() != null && !raw.headlineSummary().isBlank())
                ? raw.headlineSummary().trim()
                : (headline != null ? headline : "Corporate disclosure evaluated");
        String rationale = (raw != null && raw.institutionalRationale() != null && !raw.institutionalRationale().isBlank())
                ? raw.institutionalRationale().trim()
                : "No institutional catalyst rationale provided.";
        String risk = (raw != null && raw.keyRisk() != null && !raw.keyRisk().isBlank())
                ? raw.keyRisk().trim()
                : "Execution / market sentiment";

        return new CatalystFilingRecord(
                null,
                filingUid,
                symbol,
                companyName,
                headline,
                attachmentUrl,
                direction,
                clampedScore,
                tier,
                category,
                orderValueCr,
                orderToMcapPct,
                actionable,
                summary,
                rationale,
                risk,
                marketCapCr,
                market != null ? market.ltp() : null,
                market != null ? market.dayChangePct() : null,
                watchlistHit,
                sourceMode,
                LocalDateTime.now()
        );
    }
}

