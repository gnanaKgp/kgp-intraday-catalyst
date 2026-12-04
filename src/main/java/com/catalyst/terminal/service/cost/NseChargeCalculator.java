package com.catalyst.terminal.service.cost;

import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * Exact NSE/BSE Cash-Equity transaction cost and net-expectancy calculator
 * aligned with Dhan tariff schedules and SEBI/Exchange statutory rates (as of Dec 2026).
 */
@Service
public class NseChargeCalculator {

    public enum ProductType {
        /** Intraday Margin (MIS): ₹20 or 0.03% per executed order, 0.025% sell STT, 0.003% buy stamp, ₹0 DP. */
        MIS,
        /** Delivery held overnight (>= T+1): ₹0 Dhan brokerage, 0.1% STT both sides, 0.015% buy stamp, ₹14.75 DP on sell. */
        CNC_DELIVERY,
        /** Same-day buy & sell under CNC: ₹0 Dhan brokerage, 0.025% sell STT (net-zero EOD), 0.015% buy stamp, ₹0 DP. */
        CNC_SAME_DAY
    }

    public enum Exchange {
        NSE, BSE
    }

    public record ChargeRequest(
            String symbol,
            int buyQty,
            BigDecimal buyPrice,
            int sellQty,
            BigDecimal sellPrice,
            ProductType productType,
            Exchange exchange,
            int buyOrderCount,
            int sellOrderCount,
            BigDecimal estimatedSlippageBps
    ) {
        public ChargeRequest {
            Objects.requireNonNull(productType, "productType must not be null");
            Objects.requireNonNull(exchange, "exchange must not be null");
            buyPrice = buyPrice != null ? buyPrice : BigDecimal.ZERO;
            sellPrice = sellPrice != null ? sellPrice : BigDecimal.ZERO;
            estimatedSlippageBps = estimatedSlippageBps != null ? estimatedSlippageBps : BigDecimal.ZERO;
        }
    }

    public record ChargeBreakdown(
            String symbol,
            ProductType productType,
            BigDecimal buyValue,
            BigDecimal sellValue,
            BigDecimal grossPnl,
            BigDecimal brokerage,
            BigDecimal stt,
            BigDecimal exchangeCharges,
            BigDecimal ipftCharges,
            BigDecimal sebiFees,
            BigDecimal stampDuty,
            BigDecimal gst,
            BigDecimal dpCharges,
            BigDecimal estimatedSlippage,
            BigDecimal totalStatutoryAndBrokerage,
            BigDecimal totalTransactionCosts,
            BigDecimal netRealisedPnl,
            BigDecimal returnOnCapitalPct,
            BigDecimal returnOnMarginPct
    ) {}

    private static final BigDecimal BROK_PCT = new BigDecimal("0.0003");
    private static final BigDecimal BROK_CAP = new BigDecimal("20.00");
    private static final BigDecimal STT_MIS = new BigDecimal("0.00025");
    private static final BigDecimal STT_CNC = new BigDecimal("0.00100");
    private static final BigDecimal EXCH_NSE_CM = new BigDecimal("0.0000297");
    private static final BigDecimal EXCH_BSE_CM = new BigDecimal("0.0000375");
    private static final BigDecimal IPFT_NSE = new BigDecimal("0.000001");
    private static final BigDecimal SEBI_RATE = new BigDecimal("0.000001");
    private static final BigDecimal STAMP_MIS = new BigDecimal("0.00003");
    private static final BigDecimal STAMP_CNC = new BigDecimal("0.00015");
    private static final BigDecimal GST_RATE = new BigDecimal("0.18");
    private static final BigDecimal DP_CHARGE_WITH_GST = new BigDecimal("14.75");
    private static final BigDecimal BPS_DIVISOR = new BigDecimal("10000");
    private static final BigDecimal HUNDRED = new BigDecimal("100");

    public ChargeBreakdown calculate(ChargeRequest req, BigDecimal accountCapital, BigDecimal marginEmployed) {
        Objects.requireNonNull(req, "ChargeRequest must not be null");
        BigDecimal buyVal = req.buyPrice().multiply(BigDecimal.valueOf(Math.max(0, req.buyQty())));
        BigDecimal sellVal = req.sellPrice().multiply(BigDecimal.valueOf(Math.max(0, req.sellQty())));
        BigDecimal turnover = buyVal.add(sellVal);
        BigDecimal grossPnl = sellVal.subtract(buyVal);

        BigDecimal brokerage = BigDecimal.ZERO;
        if (req.productType() == ProductType.MIS) {
            brokerage = calcSideBrokerage(buyVal, req.buyOrderCount())
                    .add(calcSideBrokerage(sellVal, req.sellOrderCount()));
        }

        // Statutory STT is rounded to the nearest rupee on contract notes
        BigDecimal stt = switch (req.productType()) {
            case MIS, CNC_SAME_DAY -> sellVal.multiply(STT_MIS).setScale(0, RoundingMode.HALF_UP);
            case CNC_DELIVERY -> turnover.multiply(STT_CNC).setScale(0, RoundingMode.HALF_UP);
        };

        BigDecimal exchRate = req.exchange() == Exchange.BSE ? EXCH_BSE_CM : EXCH_NSE_CM;
        BigDecimal exch = turnover.multiply(exchRate);
        BigDecimal ipft = req.exchange() == Exchange.NSE ? turnover.multiply(IPFT_NSE) : BigDecimal.ZERO;
        BigDecimal sebi = turnover.multiply(SEBI_RATE);

        BigDecimal stampRate = req.productType() == ProductType.MIS ? STAMP_MIS : STAMP_CNC;
        BigDecimal stamp = buyVal.multiply(stampRate);

        BigDecimal gst = brokerage.add(exch).add(ipft).add(sebi).multiply(GST_RATE);
        BigDecimal dp = (req.productType() == ProductType.CNC_DELIVERY && req.sellQty() > 0)
                ? DP_CHARGE_WITH_GST : BigDecimal.ZERO;

        BigDecimal slippage = turnover.multiply(req.estimatedSlippageBps())
                .divide(BPS_DIVISOR, 4, RoundingMode.HALF_UP);

        BigDecimal statutoryAndBrok = brokerage.add(stt).add(exch).add(ipft).add(sebi).add(stamp).add(gst).add(dp);
        BigDecimal totalCosts = statutoryAndBrok.add(slippage);
        BigDecimal netPnl = grossPnl.subtract(totalCosts);

        BigDecimal roc = (accountCapital != null && accountCapital.signum() > 0)
                ? netPnl.divide(accountCapital, 6, RoundingMode.HALF_UP).multiply(HUNDRED)
                : BigDecimal.ZERO;
        BigDecimal rom = (marginEmployed != null && marginEmployed.signum() > 0)
                ? netPnl.divide(marginEmployed, 6, RoundingMode.HALF_UP).multiply(HUNDRED)
                : BigDecimal.ZERO;

        return new ChargeBreakdown(
                req.symbol(),
                req.productType(),
                scale2(buyVal),
                scale2(sellVal),
                scale2(grossPnl),
                scale2(brokerage),
                scale2(stt),
                scale2(exch),
                scale2(ipft),
                scale2(sebi),
                scale2(stamp),
                scale2(gst),
                scale2(dp),
                scale2(slippage),
                scale2(statutoryAndBrok),
                scale2(totalCosts),
                scale2(netPnl),
                scale2(roc),
                scale2(rom)
        );
    }

    private static BigDecimal calcSideBrokerage(BigDecimal sideValue, int orderCount) {
        if (sideValue.signum() <= 0 || orderCount <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal avgOrderVal = sideValue.divide(BigDecimal.valueOf(orderCount), 4, RoundingMode.HALF_UP);
        return avgOrderVal.multiply(BROK_PCT).min(BROK_CAP).multiply(BigDecimal.valueOf(orderCount));
    }

    private static BigDecimal scale2(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}

