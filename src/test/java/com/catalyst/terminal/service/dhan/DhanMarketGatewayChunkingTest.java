package com.catalyst.terminal.service.dhan;

import com.catalyst.terminal.model.funnel.Candle;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DhanMarketGatewayChunkingTest {

    @Test
    void splitsLongRangeInto85DayChunksAndDeduplicates() {
        List<long[]> recordedRanges = new ArrayList<>();
        DhanMarketGateway gateway = new DhanMarketGateway(null, () -> null, new ObjectMapper()) {
            @Override
            protected List<Candle> fetchIntradayChunk(String securityId, String exchangeSegment, String instrument, String interval, LocalDate from, LocalDate to) {
                long span = ChronoUnit.DAYS.between(from, to);
                assertTrue(span <= 85, "Chunk span exceeded 85 days: " + span);
                recordedRanges.add(new long[]{from.toEpochDay(), to.toEpochDay()});
                // Emit a candle at 'from' and 'to' (with overlapping boundary to test dedup)
                return List.of(
                        new Candle(from.toEpochDay() * 86400L, 100, 102, 99, 101, 1000),
                        new Candle(to.toEpochDay() * 86400L, 101, 103, 100, 102, 1200)
                );
            }
        };

        LocalDate start = LocalDate.of(2026, 1, 1);
        LocalDate end = LocalDate.of(2026, 7, 20); // 200 days -> 3 chunks (85 + 85 + 30)
        List<Candle> result = gateway.fetchChunkedIntraday("11536", "NSE_EQ", "EQUITY", "5", start, end);

        assertEquals(3, recordedRanges.size());
        assertEquals(6, result.size());
        for (int i = 1; i < result.size(); i++) {
            assertTrue(result.get(i).timestampEpoch() > result.get(i - 1).timestampEpoch());
        }
    }
}

