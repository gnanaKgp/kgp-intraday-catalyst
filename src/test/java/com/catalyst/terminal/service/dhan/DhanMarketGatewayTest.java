package com.catalyst.terminal.service.dhan;

import com.catalyst.terminal.config.TraderDhanProperties;
import com.catalyst.terminal.model.funnel.DhanQuote;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DhanMarketGatewayTest {

    @Test
    void parsesAndCachesUpperAndLowerCircuitLimitsFromQuoteJson() throws Exception {
        ObjectMapper om = new ObjectMapper();
        TraderDhanProperties props = new TraderDhanProperties();
        DhanAuthService auth = new DhanAuthService(props, HttpClient::newHttpClient, om);
        DhanMarketGateway gw = new DhanMarketGateway(auth, HttpClient::newHttpClient, om);

        String json = """
                {
                  "1333": {
                    "last_price": 510.0,
                    "average_price": 506.0,
                    "volume": 1250000,
                    "buy_quantity": 45000,
                    "sell_quantity": 30000,
                    "upper_circuit_limit": 550.80,
                    "lower_circuit_limit": 450.20,
                    "ohlc": { "open": 502.0, "high": 512.0, "low": 499.0, "close": 500.0 },
                    "depth": {
                      "buy": [{"price": 509.95}],
                      "sell": [{"price": 510.05}]
                    }
                  }
                }
                """;
        JsonNode segNode = om.readTree(json);
        Map<String, DhanQuote> out = new HashMap<>();
        gw.parseSegmentQuotes(segNode, "NSE_EQ", out);

        DhanQuote quote = out.get("1333");
        assertNotNull(quote);
        assertEquals(550.80, quote.upperCircuitLimit(), 0.01);
        assertEquals(450.20, quote.lowerCircuitLimit(), 0.01);

        var cached = gw.getCachedCircuitLimits("1333");
        assertTrue(cached.isPresent());
        assertEquals(550.80, cached.get().upperCircuitLimit(), 0.01);
        assertEquals(450.20, cached.get().lowerCircuitLimit(), 0.01);
    }
}

