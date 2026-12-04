package com.catalyst.terminal.service.cost;

import com.catalyst.terminal.service.cost.NseChargeCalculator.ChargeBreakdown;
import com.catalyst.terminal.service.cost.NseChargeCalculator.ChargeRequest;
import com.catalyst.terminal.service.cost.NseChargeCalculator.Exchange;
import com.catalyst.terminal.service.cost.NseChargeCalculator.ProductType;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NseChargeCalculatorTest {

    private final NseChargeCalculator calculator = new NseChargeCalculator();

    @Test
    void kopranMisVsCncSameDay() {
        BigDecimal capital = new BigDecimal("100000");

        ChargeBreakdown mis = calculator.calculate(new ChargeRequest(
                "KOPRAN", 340, new BigDecimal("294.67"),
                340, new BigDecimal("300.22"),
                ProductType.MIS, Exchange.NSE, 1, 1, BigDecimal.ZERO
        ), capital, capital);

        assertEquals(new BigDecimal("1887.00"), mis.grossPnl());
        assertEquals(new BigDecimal("40.00"), mis.brokerage());
        assertEquals(new BigDecimal("26.00"), mis.stt()); // 25.52 rounded to ₹26
        assertEquals(new BigDecimal("0.00"), mis.dpCharges());
        assertEquals(new BigDecimal("83.77"), mis.totalTransactionCosts());
        assertEquals(new BigDecimal("1803.23"), mis.netRealisedPnl());

        ChargeBreakdown cncSameDay = calculator.calculate(new ChargeRequest(
                "KOPRAN", 340, new BigDecimal("294.67"),
                340, new BigDecimal("300.22"),
                ProductType.CNC_SAME_DAY, Exchange.NSE, 1, 1, BigDecimal.ZERO
        ), capital, capital);

        assertEquals(new BigDecimal("0.00"), cncSameDay.brokerage());
        assertEquals(new BigDecimal("0.00"), cncSameDay.dpCharges());
        assertTrue(cncSameDay.netRealisedPnl().compareTo(mis.netRealisedPnl()) > 0);
    }

    @Test
    void urbanCompany5xMisScenarioB() {
        BigDecimal capital = new BigDecimal("100000");
        BigDecimal margin = new BigDecimal("99963.18"); // ~1L margin at 5x

        ChargeBreakdown res = calculator.calculate(new ChargeRequest(
                "URBANCO", 2565, new BigDecimal("194.86"),
                2565, new BigDecimal("197.21"),
                ProductType.MIS, Exchange.NSE, 1, 1, BigDecimal.ZERO
        ), capital, margin);

        assertEquals(new BigDecimal("499815.90"), res.buyValue());
        assertEquals(new BigDecimal("505843.65"), res.sellValue());
        assertEquals(new BigDecimal("6027.75"), res.grossPnl());
        assertEquals(new BigDecimal("40.00"), res.brokerage());
        assertEquals(new BigDecimal("126.00"), res.stt()); // 126.46 rounded
        assertEquals(new BigDecimal("225.81"), res.totalTransactionCosts());
        assertEquals(new BigDecimal("5801.94"), res.netRealisedPnl());
    }

    @Test
    void cncDeliveryIncludesDpAndTwoSidedStt() {
        BigDecimal capital = new BigDecimal("100000");

        ChargeBreakdown res = calculator.calculate(new ChargeRequest(
                "INFY", 50, new BigDecimal("1800.00"),
                50, new BigDecimal("1850.00"),
                ProductType.CNC_DELIVERY, Exchange.NSE, 1, 1, new BigDecimal("5.0")
        ), capital, capital);

        assertEquals(new BigDecimal("0.00"), res.brokerage());
        assertEquals(new BigDecimal("183.00"), res.stt()); // 0.1% of 182,500 = 182.50 -> 183
        assertEquals(new BigDecimal("14.75"), res.dpCharges());
        assertEquals(new BigDecimal("91.25"), res.estimatedSlippage()); // 5 bps of 182,500
    }
}

