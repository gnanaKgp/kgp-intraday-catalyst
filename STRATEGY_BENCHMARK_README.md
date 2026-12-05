# NSE Catalyst Terminal — Intraday Strategy & Walk-Forward Benchmark Guide

This document summarizes the validated intraday strategy architecture, automated execution configuration, raw 5-minute OHLCV walk-forward benchmarks, SL-pattern diagnostics, and margin/risk sizing rules in `nse-catalyst-terminal`.

---

## 1. Automated Live / Paper Strategy Configuration

Implemented in `FunnelProperties.ChampionConfig` (`src/main/java/com/catalyst/terminal/config/FunnelProperties.java`), `application.properties` (`src/main/resources/application.properties`), and `PaperTradeService.java`:

| Property | Env Var | Default | Meaning |
|---|---|---:|---|
| `catalyst.funnel.champion.entry-start-ist` | `CHAMPION_ENTRY_START` | `09:30` | Morning entry window start (IST) |
| `catalyst.funnel.champion.entry-end-ist` | `CHAMPION_ENTRY_END` | `09:35` | Morning entry window end (IST) |
| `catalyst.funnel.champion.cutoff-ist` | `CHAMPION_CUTOFF` | `15:05` | Hard intraday square-off (IST) |
| `catalyst.funnel.champion.min-v2-score` | `CHAMPION_MIN_V2` | `75.0` | Minimum V2 composite setup score |
| `catalyst.funnel.champion.min-prob-target-first` | `CHAMPION_MIN_PROB` | `0.45` | Minimum `P(Target First)` from L2 logistic model |
| `catalyst.funnel.champion.target-pct` | `CHAMPION_TARGET_PCT` | **`1.50`** | Target profit barrier (`+1.50%`) |
| `catalyst.funnel.champion.stop-loss-pct` | `CHAMPION_SL_PCT` | **`0.50`** | Initial stop-loss barrier (`-0.50%`) |
| `catalyst.funnel.champion.trail-enabled` | `CHAMPION_TRAIL_ENABLED` | **`true`** | Enable delayed trailing stop |
| `catalyst.funnel.champion.trail-trigger-pct` | `CHAMPION_TRAIL_TRIGGER_PCT` | **`1.00`** | MFE trigger (`+1.00%`) before SL moves |
| `catalyst.funnel.champion.trail-new-sl-pct` | `CHAMPION_TRAIL_NEW_SL_PCT` | **`0.10`** | Locked profit SL (`+0.10%`) once triggered |
| `catalyst.funnel.long-champion.long-regime-filter` | `LONG_CHAMPION_REGIME_FILTER` | `true` | Gate `LONG` trades on bullish Nifty/breadth regime |
| `catalyst.funnel.long-champion.min-bullish-breadth-pct` | `LONG_CHAMPION_MIN_BREADTH_PCT` | `60.0` | Breadth fallback threshold (`>= 60%`) |

### Automated Tick Execution (`PaperTradeService.java`)
- **Entry:** At most **1 trade/day** (`09:30–11:30` window in `PaperTradeService`), Long fills at `bestAsk`, Short fills at `bestBid`, spread capped at `0.25%`, quantity clamped by live DhanHQ MIS margin (`DhanMarginService`).
- **Delayed Trail (`onLiveQuote`):**
  1. Checks current SL, Target (`+1.50%`), and `15:05 IST` cutoff first (worst-case order).
  2. Once live exit quote reaches **`+1.00%` MFE**, `stopLoss` tightens to **`+0.10%`** (profit lock) for subsequent ticks and marks exits on that trailed stop as `TRAIL_SL_HIT`.

---

## 2. Walk-Forward Methodology (Zero-Leakage)

- **Dataset:** `nse-intraday-backtest-24m-200syms-1pct.csv` (`2024-12-05` to `2026-12-04`) + `494` cached raw 5-minute OHLCV CSV files in `data/candles/` (`BarsFound = 192/192` and `276/276`).
- **Splits:** Rolling **6-month train → 2-month out-of-sample (OOS)** across **9 windows** (`18` OOS months).
- **Models:** Separate `SHORT` and `LONG` L2 Logistic Regression + `StandardScaler` models trained strictly on each 6-month training slice.
- **Execution Realism:** Worst-case same-bar tie-breaking (SL checked before Target), `15:05 IST` square-off, exact MIS charges via `NseChargeCalculator`, tested at `5 bps`, `10 bps`, and `15 bps` per-side slippage.

---

## 3. Exit Strategy Comparison — Locked `192`-Trade Max 1/Day Champion (`09:30–09:35`)

All 7 variants tested on the exact same `192` OOS trades using raw 5m bars (`BarsFound = 192/192`):

| Variant | Trades | WR% | AvgR | PF@5 | PF@10 | PF@15 | FlatNet@5 (₹1L, 1%) | FlatNet@10 | Comp @ 1.5% (5 bps) | FlatDD | CompDD | PosWin |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Baseline `+1.0% / -0.5%` (No Trail) | 192 | 58.85% | 0.429 | 1.79 | 1.37 | 1.04 | ₹82,340 | ₹44,167 | ₹3,27,076 (+227.1%) | 5.27% | 7.67% | 9/9 |
| Extended `+1.5% / -0.5%` (No Trail) | 192 | 52.08% | 0.611 | 1.97 | 1.57 | 1.26 | ₹1,17,273 | ₹79,109 | ₹5,33,042 (+433.0%) | 11.23% | 15.66% | 9/9 |
| Trail `@ +0.75% -> +0.25%, TP +1.5%` | 192 | 62.50% | 0.521 | 2.06 | 1.56 | 1.18 | ₹1,00,100 | ₹61,930 | ₹4,18,918 (+318.9%) | 7.17% | 10.30% | 9/9 |
| ScaleOut `50%@+1.0% + Runner@+1.5% (BE SL)` | 192 | 58.85% | 0.484 | 1.90 | 1.46 | 1.12 | ₹93,071 | ₹54,902 | ₹3,80,765 (+280.8%) | 6.63% | 9.60% | 9/9 |
| ScaleOut `50%@+1.0% + Runner@+2.0% (BE SL)` | 192 | 58.85% | 0.535 | 1.99 | 1.54 | 1.19 | ₹1,02,697 | ₹64,531 | ₹4,36,188 (+336.2%) | 7.31% | 10.53% | 9/9 |
| **Delayed Trail `@ +1.00% -> +0.10%, TP +1.5%`** | **192** | **45.83%** | **0.586** | **2.06** | **1.58** | **1.24** | **₹1,12,489** | **₹74,322** | **₹4,99,781 (+399.8%)** | **8.14%** | **11.61%** | **9/9** |
| Two-Step Trail (`+1.0->0%`, `+1.25->+0.5%`), `TP +1.5%` | 192 | 50.52% | 0.564 | 2.00 | 1.55 | 1.22 | ₹1,08,300 | ₹70,129 | ₹4,70,205 (+370.2%) | 8.50% | 12.19% | 9/9 |

### Key Conclusions
- **Automated Best Risk-Adjusted (`Delayed Trail @ +1.00% -> +0.10%, TP +1.5%`):** Captures 96% of `Extended +1.5%`'s flat profit with the highest `PF@5 (2.06)` and `PF@10 (1.58)`, `9/9` positive windows, and `11.61%` compounded drawdown.
- **Manual/Psychological Best (`ScaleOut 50%@+1.0% + Runner@+2.0% (BE SL)`):** Preserves a `58.85%` win rate and `10.53%` compounded drawdown while delivering `+336.2%` (`₹4,36,188`).
- **Trailing too early (`+0.50%` or `+0.65%`) hurts** on volatile `ATR >= 2.0%` stocks.

---

## 4. Post-SL Bounce Audit & Re-Entry Upgrade (Variant B)

Across the `78` `SL_HIT` trades (`40.63%`) in the 192-trade `Delayed Trail` champion:
- **Timing:** `66.7%` of all SLs occur in the first 15 minutes (`26.9%` on the 1st 5m bar, `39.7%` in 10–15m).
- **Post-SL Bounces:** `28/78` (**35.90%**) later reached `+1.0%`, and `19/78` (**24.36%**) later reached `+1.5%` (median MAE before bouncing: **`-0.80%`**; `8` within `<=0.65%`, `9` within `<=0.75%`, `14` within `<=1.00%`).

| Variant | Trades | WR% | PF@5 | PF@10 | FlatNet@5 | FlatNet@10 | Comp @ 1.5% (5 bps) | CompDD | PosWin |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Delayed Trail (`-0.50% SL`, `+1.0->+0.1`, `TP +1.5%`) | 192 | 45.83% | 2.06 | 1.58 | ₹1,12,489 | ₹74,322 | ₹4,99,781 (+399.8%) | 11.61% | 9/9 |
| Variant A: Wider `-0.75%` SL (Same Risk) | 192 | 50.00% | 1.90 | 1.51 | ₹73,787 | ₹48,351 | ₹2,90,671 (+190.7%) | 9.12% | 9/9 |
| **Variant B: 1-Time Re-Entry (`< 11:00 IST`)** | **225** | **44.89%** | **2.06** | **1.58** | **₹1,30,521** | **₹85,790** | **₹6,46,807 (+546.8%)** | **12.15%** | **9/9** |

- **Variant A (Wider `-0.75%` SL) hurts:** Resizing down by 1/3 to maintain 1.5% risk reduces R:R from `3:1` to `2:1`.
- **Variant B (1-Time Re-Entry `< 11:00 IST`) wins:** Re-entering once at the original entry price if a 5m bar closes back through it before `11:00 IST` adds `33` trades (`36.4%` SL rate, `39.4%` `TARGET_HIT`, `+0.546R` avg) and lifts compounded equity from **`+399.8%` → `+546.8%` (`₹6,46,807`)** with `9/9` positive windows.

---

## 5. Sector Exclusion Audit (`testsSectorExclusionImpact`)

Even though `NIFTY METAL` showed `7/13` SLs (`53.8%`, `-0.042R`) in raw inspection, removing sectors from rolling training/selection degraded OOS results:

| Variant | Trades | WR% | PF@5 | PF@10 | FlatNet@5 | Comp @ 1.5% (5 bps) | CompDD | PosWin |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| **All Sectors (Baseline) [Delayed]** | 192 | 45.83% | **2.06** | **1.58** | **₹1,12,489** | **₹4,99,781 (+399.8%)** | 11.61% | 9/9 |
| Exclude `NIFTY METAL` [Delayed] | 186 | 43.01% | 1.85 | 1.42 | ₹91,425 | ₹3,66,252 (+266.3%) | 13.47% | 9/9 |
| **All Sectors (Baseline) [Var B]** | 225 | 44.89% | **2.06** | **1.58** | **₹1,30,521** | **₹6,46,807 (+546.8%)** | 12.15% | 9/9 |
| Exclude `NIFTY METAL` [Var B] | 218 | 42.66% | 1.88 | 1.44 | ₹1,09,469 | ₹4,74,098 (+374.1%) | 11.39% | 9/9 |
| Exclude `METAL + AUTO` [Var B] | 224 | 44.64% | 1.95 | 1.50 | ₹1,19,466 | ₹5,49,215 (+449.2%) | 12.82% | 9/9 |

**Decision:** Keep **all sectors enabled**.

---

## 6. Leverage & Margin Sizing Reality

With a `-0.50%` SL:
$$\text{Notional per trade} = \frac{\text{Risk \%}}{0.50\%}$$
- **`1.0%` risk/trade:** `2×` equity notional per trade.
- **`1.5%` risk/trade:** `3×` equity notional per trade (fits comfortably inside SEBI `5×` MIS on `Max 1/Day`).
- **`Max 2/Day` (Distinct Sectors):** Two simultaneous `3×` trades require `~6×` notional on ₹1L — exceeding SEBI `5×` MIS; on ₹1L, use `Max 1/Day @ 1.5%` (`3×`) or `Max 2/Day @ 1.0%–1.25%` (`4×–5×`), or clamp `qty` via live `DhanMarginService`.

---

## 7. Generated CSV Exports & Verification Commands

### Exported Trade-by-Trade CSVs
- `nse-intraday-wfa-delayed-trail-compounded.csv` — `192` trades (`Delayed Trail @ +1.00% -> +0.10%, TP +1.5%`, `1.5%` compounded, `₹4,99,781`).
- `nse-intraday-wfa-delayed-trail-reentry-compounded.csv` — `225` trades (`Delayed Trail + 1-Time Re-Entry < 11:00 IST`, `1.5%` compounded, `₹6,46,807`).
- `nse-intraday-wfa-sweetspot-max2-compounded.csv` — `276` trades (`Max 2/Day` distinct sectors, `+1.0% / -0.5%`, `1.5%` compounded, `₹3,08,699`).

### Test Commands
```powershell
# Automated Delayed Trail unit tests (offline)
mvn test "-Dtest=PaperTradeServiceTest"

# Raw-5m-bar exit strategy comparison + Delayed Trail CSV export (requires network for Dhan scrip master)
mvn test "-Dtest=RollingWalkForwardServiceTest#testsTrailingStopAndExtendedTargetComparison"

# Post-SL bounce audit + Variant A/B comparison + Variant B CSV export
mvn test "-Dtest=RollingWalkForwardServiceTest#testsPostSlBounceAuditAndVariants"

# Sector exclusion WFA check
mvn test "-Dtest=RollingWalkForwardServiceTest#testsSectorExclusionImpact"
```

