package org.com.sharekhan.service;

import lombok.RequiredArgsConstructor;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.time.LocalDate;

/** Current account settings apply to read-only estimates; stored fills and execution decisions are untouched. */
@Service
@RequiredArgsConstructor
public class BrokerTradeCostService {
    public static final LocalDate OBSERVED_MSTOCK_PLAN_DATE = LocalDate.of(2026, 12, 2);
    private final BrokerCredentialsRepository brokers;

    public static BigDecimal perOrder(BrokerCredentialsEntity account) {
        return account.getOptionsBrokeragePerOrder() != null ? account.getOptionsBrokeragePerOrder()
                : "MStock".equalsIgnoreCase(account.getBrokerName()) ? new BigDecimal("5.00") : null;
    }

    public static LocalDate effectiveFrom(BrokerCredentialsEntity account) {
        return account.getOptionsBrokerageEffectiveFrom() != null ? account.getOptionsBrokerageEffectiveFrom()
                : OBSERVED_MSTOCK_PLAN_DATE;
    }

    public record Estimate(TradeCostCalculator.TradeCharges charges, boolean accountTariff) {}

    public TradeCostCalculator.TradeCharges calculate(TriggeredTradeSetupEntity trade) {
        return estimate(trade).charges();
    }

    public Estimate estimate(TriggeredTradeSetupEntity trade) {
        var legacy = TradeCostCalculator.calculateCharges(trade);
        if (legacy == null || !supportsOrderModel(trade) || brokers == null || trade.getBrokerCredentialsId() == null) return new Estimate(legacy, false);
        var account = brokers.findById(trade.getBrokerCredentialsId()).orElse(null);
        if (account == null || perOrder(account) == null) return new Estimate(legacy, false);
        var time = trade.getEntryAt() != null ? trade.getEntryAt() : trade.getTriggeredAt();
        // An undated trade cannot safely inherit today's tariff.
        if (time == null || time.toLocalDate().isBefore(effectiveFrom(account))) return new Estimate(legacy, false);
        return new Estimate(TradeCostCalculator.calculateWithOrderBrokerage(trade, perOrder(account)), true);
    }

    public TriggeredTradeSetupEntity costView(TriggeredTradeSetupEntity trade) {
        var result = estimate(trade);
        var charges = result.charges();
        if (charges == null || (!result.accountTariff() && !TradeCostCalculator.isCashEquity(trade))) return trade;
        var copy = new TriggeredTradeSetupEntity();
        org.springframework.beans.BeanUtils.copyProperties(trade, copy);
        if (result.accountTariff()) {
            var entry = BigDecimal.valueOf(trade.getActualEntryPrice() != null ? trade.getActualEntryPrice() : trade.getEntryPrice());
            var exit = BigDecimal.valueOf(trade.getExitPrice());
            var gross = exit.subtract(entry).multiply(BigDecimal.valueOf(trade.getQuantity()));
            if (org.com.sharekhan.util.TradeSide.isShort(trade)) gross = gross.negate();
            copy.setPnl(gross.setScale(2, java.math.RoundingMode.HALF_UP).doubleValue());
        }
        copy.setTradeCost(charges.totalTradeCost());
        copy.setEffectivePnl(charges.effectivePnl());
        return copy;
    }

    private boolean supportsOrderModel(TriggeredTradeSetupEntity trade) {
        // The supplied note verifies ordinary NSE/BSE option square-offs only, not exercise/futures/cash/MCX.
        return ("CE".equalsIgnoreCase(trade.getOptionType()) || "PE".equalsIgnoreCase(trade.getOptionType()))
                && ("NF".equalsIgnoreCase(trade.getExchange()) || "BF".equalsIgnoreCase(trade.getExchange()))
                && (trade.getExitReason() == null || !trade.getExitReason().toUpperCase(java.util.Locale.ROOT).contains("EXERCIS"));
    }
}
