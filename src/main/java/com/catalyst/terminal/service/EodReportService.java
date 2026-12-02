package com.catalyst.terminal.service;

import com.catalyst.terminal.config.AppProperties;
import com.catalyst.terminal.gateway.TelegramGateway;
import com.catalyst.terminal.model.CatalystFilingRecord;
import com.catalyst.terminal.model.Direction;
import com.catalyst.terminal.model.funnel.Candle;
import com.catalyst.terminal.model.funnel.FunnelSetupRecord;
import com.catalyst.terminal.model.funnel.TradeSide;
import com.catalyst.terminal.repository.CatalystFilingRepository;
import com.catalyst.terminal.service.dhan.DhanMarketGateway;
import com.catalyst.terminal.service.dhan.DhanWebSocketFeedService;
import com.catalyst.terminal.service.funnel.DailyFunnelOrchestrator;
import com.catalyst.terminal.service.funnel.NseCalendarUtil;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Consolidates the day's Funnel Scan results and Positive (BULLISH) Catalyst
 * Tape
 * into a CSV or PDF report and dispatches it to Telegram at End of Day (15:20
 * IST)
 * or on demand.
 */
@Service
public class EodReportService {

    private static final Logger log = LoggerFactory.getLogger(EodReportService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter FUNNEL_TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    private final CatalystFilingRepository filingRepository;
    private final DailyFunnelOrchestrator funnelOrchestrator;
    private final TelegramGateway telegramGateway;
    private final PipelineMetricsService metricsService;
    private final AppProperties properties;
    private final DhanWebSocketFeedService webSocketFeed;
    private final DhanMarketGateway marketGateway;

    @Value("${catalyst.alerts.eod-format:csv}")
    private String defaultEodFormat = "csv";

    public EodReportService(
            CatalystFilingRepository filingRepository,
            DailyFunnelOrchestrator funnelOrchestrator,
            TelegramGateway telegramGateway,
            PipelineMetricsService metricsService,
            AppProperties properties) {
        this(filingRepository, funnelOrchestrator, telegramGateway, metricsService, properties, null, null);
    }

    @Autowired
    public EodReportService(
            CatalystFilingRepository filingRepository,
            DailyFunnelOrchestrator funnelOrchestrator,
            TelegramGateway telegramGateway,
            PipelineMetricsService metricsService,
            AppProperties properties,
            DhanWebSocketFeedService webSocketFeed,
            DhanMarketGateway marketGateway) {
        this.filingRepository = filingRepository;
        this.funnelOrchestrator = funnelOrchestrator;
        this.telegramGateway = telegramGateway;
        this.metricsService = metricsService;
        this.properties = properties;
        this.webSocketFeed = webSocketFeed;
        this.marketGateway = marketGateway;
    }

    @Scheduled(cron = "0 20 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduledEodTelegramReport() {
        LocalDate today = LocalDate.now(IST);
        if (!NseCalendarUtil.isTradingDay(today)) {
            return;
        }
        ReportResult result = sendEodReportToTelegram(defaultEodFormat);
        log.info("Scheduled EOD Telegram report ({}): sent={}, funnel={}, positive={}",
                result.format(), result.sent(), result.funnelCount(), result.positiveCount());
    }

    public ReportResult sendEodReportToTelegram(String requestedFormat) {
        AppProperties.Alerts alerts = properties.getAlerts();
        if (!alerts.isTelegramEnabled()
                || alerts.getTelegramBotToken() == null || alerts.getTelegramBotToken().isBlank()
                || alerts.getTelegramChatId() == null || alerts.getTelegramChatId().isBlank()) {
            return new ReportResult(false, false, "pdf", "", 0, 0,
                    "Configure TELEGRAM_ENABLED=true, TELEGRAM_BOT_TOKEN, and TELEGRAM_CHAT_ID in .env");
        }

        LocalDate today = LocalDate.now(IST);
        String format = normalizeFormat(requestedFormat);
        EodSnapshot data = collectSnapshot(today);

        byte[] bytes = "csv".equals(format)
                ? buildCsvReport(today, data)
                : buildPdfReport(today, data);
        String ext = "csv".equals(format) ? "csv" : "pdf";
        String contentType = "csv".equals(format) ? "text/csv" : "application/pdf";
        String filename = "nse-eod-report-" + today.format(DATE_FMT) + "." + ext;

        String caption = String.format(
                "<b>NSE Catalyst EOD Report (%s)</b>\n"
                        + "Funnel Top Setups: <b>%d</b> / Evaluated: <b>%d</b>\n"
                        + "Positive (BULLISH) Tape: <b>%d</b>",
                today.format(DATE_FMT), data.topSymbols().size(), data.funnelSetups().size(),
                data.positiveTape().size());

        boolean sent = telegramGateway.sendDocument(
                alerts.getTelegramBotToken(),
                alerts.getTelegramChatId(),
                filename,
                contentType,
                bytes,
                caption);
        if (sent) {
            metricsService.recordEvent("TELEGRAM", "SUCCESS", "EOD",
                    "Sent consolidated EOD " + ext.toUpperCase(Locale.ROOT) + " report ("
                            + data.funnelSetups().size() + " funnel, " + data.positiveTape().size() + " bullish)");
        } else {
            metricsService.recordEvent("TELEGRAM", "WARN", "EOD",
                    "Failed to send EOD " + ext.toUpperCase(Locale.ROOT) + " report to Telegram");
        }
        return new ReportResult(true, sent, ext, filename, data.funnelSetups().size(), data.positiveTape().size(),
                sent ? "EOD " + ext.toUpperCase(Locale.ROOT) + " report sent to Telegram."
                        : "Telegram sendDocument failed.");
    }

    public byte[] generateReportBytes(LocalDate date, String requestedFormat) {
        String format = normalizeFormat(requestedFormat);
        EodSnapshot data = collectSnapshot(date);
        return "csv".equals(format) ? buildCsvReport(date, data) : buildPdfReport(date, data);
    }

    @SuppressWarnings("unchecked")
    EodSnapshot collectSnapshot(LocalDate date) {
        Map<String, Object> snap = funnelOrchestrator.getSnapshot();
        List<FunnelSetupRecord> top = snap != null && snap.get("topSetups") instanceof List<?> l
                ? (List<FunnelSetupRecord>) l
                : List.of();
        List<FunnelSetupRecord> all = snap != null && snap.get("allEvaluated") instanceof List<?> l
                ? (List<FunnelSetupRecord>) l
                : List.of();

        Set<String> topSyms = new LinkedHashSet<>();
        for (FunnelSetupRecord r : top) {
            topSyms.add(r.symbol());
        }
        // Merge allEvaluated (both guardrail-passed and non-guardrailed/filtered) + any
        // topSetups
        List<FunnelSetupRecord> mergedFunnel = new ArrayList<>(all);
        Set<String> seenSyms = new LinkedHashSet<>();
        for (FunnelSetupRecord r : mergedFunnel) {
            seenSyms.add(r.symbol());
        }
        for (FunnelSetupRecord r : top) {
            if (seenSyms.add(r.symbol())) {
                mergedFunnel.add(r);
            }
        }

        List<CatalystFilingRecord> bullish = filingRepository.search(
                date, date, null, 0, null, Direction.BULLISH, null, null, 200);
        List<CatalystFilingRecord> sortedBullish = bullish.stream()
                .sorted(Comparator.comparingInt(CatalystFilingRecord::catalystScore).reversed()
                        .thenComparing(CatalystFilingRecord::evaluatedAt,
                                Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();

        return new EodSnapshot(mergedFunnel, topSyms, sortedBullish);
    }

    byte[] buildCsvReport(LocalDate date, EodSnapshot data) {
        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF');
        sb.append("# NSE Catalyst Terminal - Consolidated EOD Report (").append(date.format(DATE_FMT)).append(")\n\n");

        sb.append("=== FUNNEL SCAN SETUPS (GUARDRAILED & NON-GUARDRAILED) ===\n");
        sb.append(
                "Guardrail Tag,Status,Filing Time (IST),Triggered (IST),Symbol,Company,Side,Composite Score,Catalyst Score,RVOL,LTP,Day Chg %,Trigger Price,Stop Loss,Target,R:R,Qty,MFE %,MAE %,EOD Return %,Outcome,Guardrails Passed,Disqualification Reasons,Trigger\n");
        if (data.funnelSetups().isEmpty()) {
            sb.append("NONE,NONE,,,No funnel setups evaluated today,,,,,,,,,,,,,,,,,,,\n");
        } else {
            for (FunnelSetupRecord f : data.funnelSetups()) {
                boolean passed = f.guardrails() != null && f.guardrails().passed();
                String liqTier = f.guardrails() != null && f.guardrails().liquidityTier() != null
                        ? f.guardrails().liquidityTier() : (passed ? "NIFTY_500" : "BLOCKED");
                String guardrailTag = passed
                        ? ("CATALYST_BYPASS".equals(liqTier) ? "GUARDRAILED_BYPASS" : "GUARDRAILED")
                        : "NON_GUARDRAILED";
                String status = data.topSymbols().contains(f.symbol())
                        ? "TOP_SETUP"
                        : (passed ? "PASS_BELOW_75" : "FILTERED");
                String filingTime = f.evaluatedAt() != null ? f.evaluatedAt().format(FUNNEL_TIME_FMT) : "";
                String triggerTime = f.triggerTimeIst() != null ? f.triggerTimeIst().format(FUNNEL_TIME_FMT) : "";
                String reasons = (f.guardrails() != null && f.guardrails().disqualificationReasons() != null)
                        ? String.join("; ", f.guardrails().disqualificationReasons())
                        : "";
                double entry = f.triggerPrice() > 0 ? f.triggerPrice()
                        : (f.executionPlan() != null ? f.executionPlan().entry() : 0.0);
                double sl = f.executionPlan() != null ? f.executionPlan().stopLoss() : 0.0;
                double target = f.executionPlan() != null ? f.executionPlan().target() : 0.0;
                double rr = f.executionPlan() != null ? f.executionPlan().rrRatio() : 0.0;
                int qty = f.executionPlan() != null ? f.executionPlan().quantity() : 0;
                FunnelOutcome outcome = computeOutcome(f, date);

                sb.append(guardrailTag).append(',')
                        .append(status).append(',')
                        .append(filingTime).append(',')
                        .append(triggerTime).append(',')
                        .append(csvEsc(f.symbol())).append(',')
                        .append(csvEsc(f.companyName())).append(',')
                        .append(f.side() != null ? f.side().name() : "").append(',')
                        .append(fmt2(f.compositeScore())).append(',')
                        .append(f.catalystScore()).append(',')
                        .append(fmt2(f.rvol())).append(',')
                        .append(fmt2(f.ltp())).append(',')
                        .append(fmt2(f.dayChangePct())).append(',')
                        .append(fmt2(entry)).append(',')
                        .append(fmt2(sl)).append(',')
                        .append(fmt2(target)).append(',')
                        .append(fmt2(rr)).append(',')
                        .append(qty).append(',')
                        .append(outcome.available() ? fmt2(outcome.mfePct()) : "").append(',')
                        .append(outcome.available() ? fmt2(outcome.maePct()) : "").append(',')
                        .append(outcome.available() ? fmt2(outcome.eodPct()) : "").append(',')
                        .append(outcome.available() ? outcome.tag() : "").append(',')
                        .append(passed).append(',')
                        .append(csvEsc(reasons)).append(',')
                        .append(csvEsc(f.technicalTrigger()))
                        .append('\n');
            }
        }

        sb.append("\n=== POSITIVE CATALYST TAPE (BULLISH) ===\n");
        sb.append(
                "Time (IST),Symbol,Company,Tier,Score,Category,Actionable Intraday,Order Value (Cr),Market Cap (Cr),Order/MCap %,LTP,Day Chg %,Headline Summary,Key Risk\n");
        if (data.positiveTape().isEmpty()) {
            sb.append("NONE,No bullish catalyst filings recorded today,,,,,,,,,,,,\n");
        } else {
            for (CatalystFilingRecord r : data.positiveTape()) {
                sb.append(r.evaluatedAt() != null ? r.evaluatedAt().format(TIME_FMT) : "").append(',')
                        .append(csvEsc(r.symbol())).append(',')
                        .append(csvEsc(r.companyName())).append(',')
                        .append(r.tier() != null ? r.tier().name() : "").append(',')
                        .append(r.catalystScore()).append(',')
                        .append(r.category() != null ? r.category().name() : "").append(',')
                        .append(r.isActionableIntraday()).append(',')
                        .append(fmt2(r.orderValueCr())).append(',')
                        .append(fmt2(r.marketCapCr())).append(',')
                        .append(fmt2(r.orderToMcapPct())).append(',')
                        .append(fmt2(r.ltp())).append(',')
                        .append(fmt2(r.dayChangePct())).append(',')
                        .append(csvEsc(r.headlineSummary())).append(',')
                        .append(csvEsc(r.keyRisk()))
                        .append('\n');
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    byte[] buildPdfReport(LocalDate date, EodSnapshot data) {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDFont fontRegular = new PDType1Font(Standard14Fonts.FontName.COURIER);
            PDFont fontBold = new PDType1Font(Standard14Fonts.FontName.COURIER_BOLD);

            PDRectangle landscape = new PDRectangle(PDRectangle.A4.getHeight(), PDRectangle.A4.getWidth());
            PdfWriter writer = new PdfWriter(doc, landscape, fontRegular, fontBold);

            long guardrailedCount = data.funnelSetups().stream()
                    .filter(f -> f.guardrails() != null && f.guardrails().passed())
                    .count();
            long nonGuardrailedCount = data.funnelSetups().size() - guardrailedCount;

            writer.writeLine("NSE Catalyst Terminal - Consolidated EOD Report (" + date.format(DATE_FMT) + ")", 14,
                    true);
            writer.writeLine(String.format(
                    "Generated: %s IST | Top: %d | Guardrailed (GRD): %d | Non-Guardrailed (NO-GRD): %d | Positive Tape: %d",
                    LocalTime.now(IST).format(TIME_FMT),
                    data.topSymbols().size(), guardrailedCount, nonGuardrailedCount, data.positiveTape().size()), 9,
                    false);
            writer.blankLine();

            writer.writeLine(
                    "1. FUNNEL SCAN SETUPS ([GRD] = Guardrails Passed | [NO-GRD] = Non-Guardrailed / Filtered)", 11,
                    true);
            writer.writeLine(
                    String.format("%-8s %-4s %-11s %-11s %-10s %-5s %5s %4s %5s %8s %8s %8s %4s %6s %6s %6s %-4s  %s",
                            "GRD_TAG", "RANK", "FILING_TM", "TRIG_TM", "SYMBOL", "SIDE", "COMP", "CAT", "RVOL", "TRIG_PX", "SL",
                            "TARGET", "RR", "MFE%", "MAE%", "EOD%", "OUT", "REASON / TRIGGER"),
                    7.0f, true);
            if (data.funnelSetups().isEmpty()) {
                writer.writeLine("No funnel setups evaluated today.", 9, false);
            } else {
                for (FunnelSetupRecord f : data.funnelSetups()) {
                    boolean passed = f.guardrails() != null && f.guardrails().passed();
                    String liqTier = f.guardrails() != null && f.guardrails().liquidityTier() != null
                            ? f.guardrails().liquidityTier() : (passed ? "NIFTY_500" : "BLOCKED");
                    String grdTag = passed
                            ? ("CATALYST_BYPASS".equals(liqTier) ? "[BYP]" : "[GRD]")
                            : "[NO-GRD]";
                    String rankTag = data.topSymbols().contains(f.symbol()) ? "TOP" : (passed ? "PASS" : "FILT");
                    String filingTime = f.evaluatedAt() != null ? f.evaluatedAt().format(FUNNEL_TIME_FMT) : "-- --:--";
                    String trigTime = f.triggerTimeIst() != null ? f.triggerTimeIst().format(FUNNEL_TIME_FMT) : "-- --:--";
                    double entry = f.triggerPrice() > 0 ? f.triggerPrice()
                            : (f.executionPlan() != null ? f.executionPlan().entry() : 0.0);
                    double sl = f.executionPlan() != null ? f.executionPlan().stopLoss() : 0.0;
                    double target = f.executionPlan() != null ? f.executionPlan().target() : 0.0;
                    double rr = f.executionPlan() != null ? f.executionPlan().rrRatio() : 0.0;
                    FunnelOutcome outcome = computeOutcome(f, date);
                    String mfe = outcome.available() ? fmtSignedPct(outcome.mfePct()) : "-";
                    String mae = outcome.available() ? fmtSignedPct(outcome.maePct()) : "-";
                    String eod = outcome.available() ? fmtSignedPct(outcome.eodPct()) : "-";
                    String outTag = outcome.available() ? outcome.tag() : "-";
                    String notes = (!passed && f.guardrails() != null
                            && f.guardrails().disqualificationReasons() != null
                            && !f.guardrails().disqualificationReasons().isEmpty())
                                    ? String.join("; ", f.guardrails().disqualificationReasons())
                                    : (f.technicalTrigger() != null ? f.technicalTrigger() : "PASS");
                    String line = String.format(
                            "%-8s %-4s %-11s %-11s %-10s %-5s %5.1f %4d %5.1f %8.2f %8.2f %8.2f %4.1f %6s %6s %6s %-4s  %s",
                            grdTag, rankTag, filingTime, trigTime, safeClip(f.symbol(), 10),
                            f.side() != null ? f.side().name() : "-",
                            f.compositeScore(), f.catalystScore(), f.rvol(),
                            entry, sl, target, rr, mfe, mae, eod, outTag, safeClip(notes, 28));
                    writer.writeLine(line, 7.0f, false);
                }
            }

            writer.blankLine();
            writer.writeLine("2. POSITIVE CATALYST TAPE (BULLISH)", 11, true);
            writer.writeLine(String.format("%-6s %-12s %-7s %5s %-16s %8s %7s  %s",
                    "TIME", "SYMBOL", "TIER", "SCORE", "CATEGORY", "LTP", "CHG%", "HEADLINE"), 8, true);
            if (data.positiveTape().isEmpty()) {
                writer.writeLine("No bullish catalyst filings recorded today.", 9, false);
            } else {
                for (CatalystFilingRecord r : data.positiveTape()) {
                    String t = r.evaluatedAt() != null ? r.evaluatedAt().format(TIME_FMT) : "--:--";
                    String ltp = r.ltp() != null ? String.format("%.2f", r.ltp()) : "-";
                    String chg = r.dayChangePct() != null ? String.format("%.2f%%", r.dayChangePct()) : "-";
                    String line = String.format("%-6s %-12s %-7s %5d %-16s %8s %7s  %s",
                            t, safeClip(r.symbol(), 12), r.tier() != null ? r.tier().name() : "-",
                            r.catalystScore(), r.category() != null ? r.category().name() : "-",
                            ltp, chg, safeClip(r.headlineSummary(), 62));
                    writer.writeLine(line, 8, false);
                }
            }

            writer.close();
            doc.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to build EOD PDF report: " + e.getMessage(), e);
        }
    }

    private FunnelOutcome computeOutcome(FunnelSetupRecord f, LocalDate date) {
        if (f == null || f.side() == null || f.side() == TradeSide.NONE
                || f.securityId() == null || f.securityId().isBlank()) {
            return FunnelOutcome.EMPTY;
        }
        double entry = f.triggerPrice() > 0 ? f.triggerPrice()
                : ((f.executionPlan() != null && f.executionPlan().entry() > 0)
                        ? f.executionPlan().entry()
                        : f.ltp());
        if (entry <= 0) {
            return FunnelOutcome.EMPTY;
        }

        List<Candle> sessionBars = new ArrayList<>();
        if (webSocketFeed != null) {
            for (Candle c : webSocketFeed.getToday5mCandles(f.securityId())) {
                if (ZonedDateTime.ofInstant(Instant.ofEpochSecond(c.timestampEpoch()), IST).toLocalDate()
                        .equals(date)) {
                    sessionBars.add(c);
                }
            }
        }
        if (sessionBars.isEmpty() && marketGateway != null) {
            for (Candle c : marketGateway.fetchIntradayCandles(
                    f.securityId(), "NSE_EQ", "EQUITY", "5", date.minusDays(1), date)) {
                if (ZonedDateTime.ofInstant(Instant.ofEpochSecond(c.timestampEpoch()), IST).toLocalDate()
                        .equals(date)) {
                    sessionBars.add(c);
                }
            }
        }
        if (sessionBars.isEmpty()) {
            return FunnelOutcome.EMPTY;
        }

        LocalDateTime trigTime = f.triggerTimeIst() != null ? f.triggerTimeIst() : f.evaluatedAt();
        long fromEpoch = (trigTime != null && trigTime.toLocalDate().equals(date))
                ? trigTime.atZone(IST).toEpochSecond()
                : date.atTime(9, 15).atZone(IST).toEpochSecond();
        long cutoffEpoch = date.atTime(15, 15).atZone(IST).toEpochSecond();

        List<Candle> forwardBars = sessionBars.stream()
                .filter(c -> c.timestampEpoch() > fromEpoch && c.timestampEpoch() <= cutoffEpoch)
                .toList();
        if (forwardBars.isEmpty()) {
            forwardBars = sessionBars;
        }

        double maxHigh = Double.NEGATIVE_INFINITY;
        double minLow = Double.POSITIVE_INFINITY;
        double lastClose = forwardBars.get(forwardBars.size() - 1).close();
        double sl = f.executionPlan() != null ? f.executionPlan().stopLoss() : 0.0;
        double target = f.executionPlan() != null ? f.executionPlan().target() : 0.0;
        String tag = "EOD";

        for (Candle c : forwardBars) {
            maxHigh = Math.max(maxHigh, c.high());
            minLow = Math.min(minLow, c.low());
            if ("EOD".equals(tag) && sl > 0 && target > 0) {
                if (f.side() == TradeSide.LONG) {
                    if (c.low() <= sl) {
                        tag = "SL";
                    } else if (c.high() >= target) {
                        tag = "TGT";
                    }
                } else if (f.side() == TradeSide.SHORT) {
                    if (c.high() >= sl) {
                        tag = "SL";
                    } else if (c.low() <= target) {
                        tag = "TGT";
                    }
                }
            }
        }

        double mfePct = f.side() == TradeSide.LONG
                ? ((maxHigh - entry) / entry) * 100.0
                : ((entry - minLow) / entry) * 100.0;
        double maePct = f.side() == TradeSide.LONG
                ? ((minLow - entry) / entry) * 100.0
                : ((entry - maxHigh) / entry) * 100.0;
        double eodPct = f.side() == TradeSide.LONG
                ? ((lastClose - entry) / entry) * 100.0
                : ((entry - lastClose) / entry) * 100.0;
        return new FunnelOutcome(true, mfePct, maePct, eodPct, tag);
    }

    private static String fmtSignedPct(double v) {
        return String.format(Locale.ROOT, "%+.1f%%", v);
    }

    private static String normalizeFormat(String requestedFormat) {
        if (requestedFormat != null && requestedFormat.trim().equalsIgnoreCase("pdf")) {
            return "pdf";
        }
        return "csv";
    }

    private static String fmt2(Double v) {
        return v == null ? "" : String.format(Locale.ROOT, "%.2f", v);
    }

    private static String fmt2(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static String csvEsc(String val) {
        if (val == null)
            return "";
        if (val.contains(",") || val.contains("\"") || val.contains("\n") || val.contains("\r")) {
            return "\"" + val.replace("\"", "\"\"") + "\"";
        }
        return val;
    }

    private static String safeClip(String s, int max) {
        if (s == null)
            return "";
        // Strip non-WinAnsi characters (like ₹) so PDFBox Standard14 Helvetica never
        // throws encoding errors
        String cleaned = s.replace("\u20B9", "Rs ").replaceAll("[\\r\\n]+", " ").replaceAll("[^\\x20-\\x7E]", " ")
                .trim();
        return cleaned.length() > max ? cleaned.substring(0, max - 1) + "~" : cleaned;
    }

    private record FunnelOutcome(
            boolean available,
            double mfePct,
            double maePct,
            double eodPct,
            String tag) {
        static final FunnelOutcome EMPTY = new FunnelOutcome(false, 0.0, 0.0, 0.0, "");
    }

    record EodSnapshot(
            List<FunnelSetupRecord> funnelSetups,
            Set<String> topSymbols,
            List<CatalystFilingRecord> positiveTape) {
    }

    public record ReportResult(
            boolean configured,
            boolean sent,
            String format,
            String filename,
            int funnelCount,
            int positiveCount,
            String message) {
    }

    private static final class PdfWriter {
        private final PDDocument doc;
        private final PDRectangle pageSize;
        private final PDFont regular;
        private final PDFont bold;
        private final float margin = 32f;
        private PDPageContentStream cs;
        private float y;

        PdfWriter(PDDocument doc, PDRectangle pageSize, PDFont regular, PDFont bold) throws IOException {
            this.doc = doc;
            this.pageSize = pageSize;
            this.regular = regular;
            this.bold = bold;
            newPage();
        }

        private void newPage() throws IOException {
            if (cs != null) {
                cs.close();
            }
            PDPage page = new PDPage(pageSize);
            doc.addPage(page);
            cs = new PDPageContentStream(doc, page);
            y = pageSize.getHeight() - margin;
        }

        void writeLine(String text, float fontSize, boolean isBold) throws IOException {
            float lineHeight = fontSize + 5f;
            if (y - lineHeight < margin) {
                newPage();
            }
            cs.beginText();
            cs.setFont(isBold ? bold : regular, fontSize);
            cs.newLineAtOffset(margin, y);
            cs.showText(text);
            cs.endText();
            y -= lineHeight;
        }

        void blankLine() {
            y -= 8f;
        }

        void close() throws IOException {
            if (cs != null) {
                cs.close();
            }
        }
    }
}
