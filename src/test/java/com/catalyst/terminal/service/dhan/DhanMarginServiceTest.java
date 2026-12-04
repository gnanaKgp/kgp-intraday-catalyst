package com.catalyst.terminal.service.dhan;

import com.catalyst.terminal.service.dhan.DhanMarginService.FundLimitSnapshot;
import com.catalyst.terminal.service.dhan.DhanMarginService.MarginResult;
import com.catalyst.terminal.service.dhan.DhanMarginService.MarginStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DhanMarginServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private static class StubDhanMarketGateway extends DhanMarketGateway {
        private JsonNode marginResponse;
        private JsonNode fundLimitResponse;

        StubDhanMarketGateway() {
            super(null, () -> null, new ObjectMapper());
        }

        void setMarginResponse(JsonNode marginResponse) {
            this.marginResponse = marginResponse;
        }

        void setFundLimitResponse(JsonNode fundLimitResponse) {
            this.fundLimitResponse = fundLimitResponse;
        }

        @Override
        public JsonNode fetchMultiMargin(List<Map<String, Object>> scripList, boolean includePosition, boolean includeOrder) {
            return marginResponse;
        }

        @Override
        public JsonNode fetchFundLimit() {
            return fundLimitResponse;
        }
    }

    @Test
    void computesActualLeverageAndAppliesSafetyBuffer() throws Exception {
        StubDhanMarketGateway gateway = new StubDhanMarketGateway();
        // 100 shares @ 200 = 20,000 notional; required margin = 5,000 -> 4.0x leverage
        gateway.setMarginResponse(mapper.readTree("""
                {
                  "clientId": "1000000132",
                  "totalMargin": 5000.0,
                  "equityMargin": 5000.0
                }
                """));

        DhanMarginService service = new DhanMarginService(gateway);
        MarginResult res = service.checkIntradayMargin("TATASTEEL", "3499", 200.0, "BUY", 100000.0);

        assertTrue(res.isEligible());
        assertEquals(MarginStatus.VERIFIED, res.status());
        assertEquals(4.0, res.actualLeverage());
        // 100,000 * 0.90 / 50 per share = 1800 shares
        assertEquals(1800, res.maxPermittedQty());
    }

    @Test
    void apiFailureReturnsApiErrorAndNeverAssumes5x() {
        StubDhanMarketGateway gateway = new StubDhanMarketGateway();
        gateway.setMarginResponse(null);

        DhanMarginService service = new DhanMarginService(gateway);
        MarginResult res = service.checkIntradayMargin("KOPRAN", "1234", 295.0, "BUY", 100000.0);

        assertFalse(res.isEligible());
        assertEquals(MarginStatus.API_ERROR, res.status());
        assertEquals(0, res.maxPermittedQty());
        assertEquals(0.0, res.actualLeverage());
    }

    @Test
    void fundLimitHandlesDhanSpellingAndSafetyBuffer() throws Exception {
        StubDhanMarketGateway gateway = new StubDhanMarketGateway();
        gateway.setFundLimitResponse(mapper.readTree("""
                {
                  "availabelBalance": 100000.0,
                  "sodLimit": 100000.0,
                  "withdrawableBalance": 95000.0
                }
                """));

        DhanMarginService service = new DhanMarginService(gateway);
        FundLimitSnapshot snap = service.fetchFundLimit();

        assertTrue(snap.valid());
        assertEquals(100000.0, snap.availableBalance());
        assertEquals(90000.0, snap.safeUsableMargin());
    }
}
