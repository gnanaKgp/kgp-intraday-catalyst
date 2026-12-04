package com.catalyst.terminal.service;

import com.catalyst.terminal.gateway.InstrumentMasterGateway;
import com.catalyst.terminal.service.dhan.DhanInstrumentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class InstrumentMappingService {

    private static final Logger log = LoggerFactory.getLogger(InstrumentMappingService.class);
    private static final Set<String> SYMBOL_STOPLIST = Set.of(
            "REG", "LODR", "SEBI", "BSE", "NSE", "INTIMATION", "UPDATE",
            "PRESS", "RELEASE", "OUTCOME", "NOTICE", "AGM", "EGM",
            "CORP", "LTD", "LIMITED", "INDIA"
    );

    private final InstrumentMasterGateway gateway;
    private DhanInstrumentService dhanInstrumentService;
    private final Map<String, String> symbolMap = new ConcurrentHashMap<>();
    private final Map<String, String> companyToSymbolMap = new ConcurrentHashMap<>();
    private final AtomicBoolean initialized = new AtomicBoolean(false);

    public InstrumentMappingService(InstrumentMasterGateway gateway) {
        this.gateway = gateway;
        seedFallbackSymbols();
    }

    @Autowired(required = false)
    public void setDhanInstrumentService(DhanInstrumentService dhanInstrumentService) {
        this.dhanInstrumentService = dhanInstrumentService;
    }

    private void seedFallbackSymbols() {
        for (String sym : new String[]{"BDL", "BEL", "RVNL", "BONDADA", "TCS", "INFY", "LT", "SUZLON", "TROM", "RAILTEL", "KPIGREEN"}) {
            symbolMap.put(sym, sym);
        }
    }

    @Scheduled(cron = "0 30 8 * * MON-FRI", zone = "Asia/Kolkata")
    public void refreshInstruments() {
        Optional<String> csvOpt = gateway.downloadInstrumentsCsv();
        if (csvOpt.isEmpty()) {
            log.debug("Instrument master refresh skipped (offline or unavailable); retaining {} symbols.", symbolMap.size());
            return;
        }
        String[] lines = csvOpt.get().split("\n");
        int count = 0;
        for (int i = 1; i < lines.length; i++) {
            String[] cols = lines[i].split(",");
            if (cols.length > 11) {
                String symbol = cols[2].replace("\"", "").trim().toUpperCase();
                String name = cols[3].replace("\"", "").trim().toUpperCase();
                String lotSize = cols[8].replace("\"", "").trim();
                String type = cols[9].replace("\"", "").trim();
                String exchange = cols[11].replace("\"", "").trim();

                if (("NSE".equals(exchange) || "BSE".equals(exchange))
                        && "EQ".equals(type)
                        && "1".equals(lotSize)
                        && !symbol.endsWith("-BE")
                        && !symbol.endsWith("-BZ")
                        && !symbol.endsWith("-SM")) {
                    symbolMap.put(symbol, symbol);
                    if (!name.isBlank()) {
                        companyToSymbolMap.put(name, symbol);
                    }
                    count++;
                }
            }
        }
        log.info("Loaded {} regular EQ instruments ({} company names).", count, companyToSymbolMap.size());
    }

    public void ensureLoadedLazily() {
        if (initialized.compareAndSet(false, true)) {
            refreshInstruments();
        }
    }

    public boolean isKnownRegularSymbol(String symbol) {
        if (symbol == null || symbol.isBlank()) return false;
        ensureLoadedLazily();
        String clean = symbol.trim().toUpperCase(Locale.ROOT);
        if (symbolMap.containsKey(clean)) {
            return true;
        }
        return dhanInstrumentService != null && dhanInstrumentService.getSecurityId(clean).isPresent();
    }

    public String resolveSymbol(String explicitSymbol, String companyName) {
        ensureLoadedLazily();
        String cleanExplicit = explicitSymbol != null ? explicitSymbol.trim().toUpperCase(Locale.ROOT) : "";
        boolean explicitRejected = cleanExplicit.isBlank() || SYMBOL_STOPLIST.contains(cleanExplicit);

        if (!explicitRejected && isKnownExactSymbol(cleanExplicit)) {
            return cleanExplicit;
        }
        if (companyName != null && !companyName.isBlank()) {
            if (dhanInstrumentService != null) {
                String dhanResolved = dhanInstrumentService.resolveSymbolFromCompanyName(companyName);
                if (dhanResolved != null && !dhanResolved.isBlank()) {
                    return dhanResolved.trim().toUpperCase(Locale.ROOT);
                }
            }
            String upper = companyName.trim().toUpperCase(Locale.ROOT);
            if (companyToSymbolMap.containsKey(upper)) {
                return companyToSymbolMap.get(upper);
            }
            String stripped = normalizeCompanyName(upper);
            if (companyToSymbolMap.containsKey(stripped)) {
                return companyToSymbolMap.get(stripped);
            }
            if (stripped.length() >= 5) {
                for (Map.Entry<String, String> entry : companyToSymbolMap.entrySet()) {
                    String normKey = normalizeCompanyName(entry.getKey());
                    if (normKey.equals(stripped) || normKey.startsWith(stripped) || stripped.startsWith(normKey)) {
                        return entry.getValue();
                    }
                }
            }
            String firstToken = upper.split("\\s+")[0].replaceAll("[^A-Z0-9&-]", "");
            if (!SYMBOL_STOPLIST.contains(firstToken) && isKnownExactSymbol(firstToken)) {
                return firstToken;
            }
            if (!explicitRejected) {
                return cleanExplicit;
            }
            if (!firstToken.isBlank() && !SYMBOL_STOPLIST.contains(firstToken)) {
                return firstToken;
            }
        }
        return !explicitRejected ? cleanExplicit : "UNKNOWN";
    }

    private boolean isKnownExactSymbol(String cleanSymbol) {
        if (symbolMap.containsKey(cleanSymbol)) {
            return true;
        }
        return dhanInstrumentService != null && dhanInstrumentService.getSecurityId(cleanSymbol).isPresent();
    }

    private static String normalizeCompanyName(String upper) {
        return upper.replaceAll("[^A-Z0-9\\s]", " ")
                .replaceAll("\\b(LIMITED|LTD|INDIA|ENTERPRISES|INDUSTRIES|CORP|CORPORATION|PRIVATE|PVT|THE)\\b", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }
}

