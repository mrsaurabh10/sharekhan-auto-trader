package org.com.sharekhan.appng;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.com.sharekhan.service.BrokerExitSubmissionStore;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static org.com.sharekhan.enums.TriggeredTradeStatus.*;

@Service
@RequiredArgsConstructor
public class AppNgLimitGroup {
    private final TriggeredTradeSetupRepository trades;
    private final BrokerExitSubmissionStore submissions;

    /**
     * Only the newest entry carries the broker order ID. Use a copy for the broker
     * quantity so the anchor keeps its original size and cost basis.
     */
    public TriggeredTradeSetupEntity orderTrade(TriggeredTradeSetupEntity anchor) {
        if (!AppNgTrading.brokerLimit(anchor) || anchor.getAppNgLimitId() == null) return anchor;
        var members = trades.findAppNgLimitMembers(anchor.getAppNgLimitId(), anchor.getAppUserId(),
                anchor.getBrokerCredentialsId(), anchor.getScripCode());
        if (members.isEmpty()) return anchor;
        long quantity = anchor.getQuantity();
        int lots = anchor.getLots();
        for (var member : members) {
            if (!holdsForOrder(member, anchor))
                throw new IllegalStateException("Sharekhan limit quantities require reconciliation");
            quantity = Math.addExact(quantity, member.getQuantity());
            lots = Math.addExact(lots, member.getLots());
        }
        var order = new TriggeredTradeSetupEntity();
        BeanUtils.copyProperties(anchor, order);
        order.setQuantity(quantity);
        order.setLots(lots);
        return order;
    }

    @Transactional
    public boolean expireUnsent(TriggeredTradeSetupEntity trade) {
        var legs = lock(trade);
        if (legs.size() < 2) return false;
        var anchor = matchingAnchor(legs, trade, EXIT_TRIGGERED, null);
        if (anchor == null || !AppNgBrokerOrders.SUBMITTING.equals(anchor.getReason()))
            throw new IllegalStateException("Sharekhan limit changed before its unsubmitted group could be released");
        legs.forEach(AppNgLimitGroup::restore);
        return true;
    }

    @Transactional
    public boolean cancelled(TriggeredTradeSetupEntity trade, String orderId) {
        var legs = lock(trade);
        var anchor = matchingAnchor(legs, trade, EXIT_ORDER_PLACED, orderId);
        if (anchor == null) return false;
        submissions.inactive(anchor.getId(), anchor.getBrokerCredentialsId(), orderId);
        legs.forEach(AppNgLimitGroup::restore);
        return true;
    }

    public record FillSummary(int lots, BigDecimal averageEntry, BigDecimal exitPrice, BigDecimal pnl) {}

    @Transactional
    public Optional<FillSummary> filled(TriggeredTradeSetupEntity trade, String orderId, long quantity, double price, LocalDateTime time) {
        var legs = lock(trade);
        var anchor = matchingAnchor(legs, trade, EXIT_ORDER_PLACED, orderId);
        if (anchor == null || legs.stream().mapToLong(TriggeredTradeSetupEntity::getQuantity).sum() != quantity
                || !Double.isFinite(price) || price <= 0 || time == null || quantity <= 0) return Optional.empty();
        BigDecimal cost = BigDecimal.ZERO;
        BigDecimal exit = BigDecimal.valueOf(price);
        int lots = 0;
        for (var leg : legs) {
            Double entry = leg.getActualEntryPrice() != null ? leg.getActualEntryPrice() : leg.getEntryPrice();
            if (entry == null || !Double.isFinite(entry) || entry <= 0)
                throw new IllegalStateException("Combined Sharekhan limit has an invalid entry price");
            leg.setStatus(EXITED_SUCCESS);
            leg.setExitPrice(price);
            leg.setExitedAt(time);
            var units = BigDecimal.valueOf(leg.getQuantity());
            var entryCost = BigDecimal.valueOf(entry).multiply(units);
            cost = cost.add(entryCost);
            lots = Math.addExact(lots, leg.getLots());
            leg.setPnl(exit.multiply(units).subtract(entryCost).doubleValue());
            leg.setReason(null);
            leg.setComment("Filled by Sharekhan sell limit " + orderId + " for " + quantity + " units.");
        }
        var units = BigDecimal.valueOf(quantity);
        return Optional.of(new FillSummary(lots, cost.divide(units, 4, RoundingMode.HALF_UP),
                exit, exit.multiply(units).subtract(cost)));
    }

    @Transactional
    public boolean inactiveWithUnconfirmedQuantity(TriggeredTradeSetupEntity trade, String orderId) {
        var legs = lock(trade);
        if (matchingAnchor(legs, trade, EXIT_ORDER_PLACED, orderId) == null) return false;
        for (var leg : legs) {
            leg.setStatus(EXIT_FAILED);
            leg.setReason("EXIT_RECONCILIATION_REQUIRED");
            leg.setComment("Sharekhan limit " + orderId + " is inactive. Reconcile any fills before selling again.");
        }
        return true;
    }

    private List<TriggeredTradeSetupEntity> lock(TriggeredTradeSetupEntity anchor) {
        return trades.lockAppNgLimitGroup(anchor.getAppNgLimitId(), anchor.getAppUserId(),
                anchor.getBrokerCredentialsId(), anchor.getScripCode(), anchor.getId());
    }

    private static TriggeredTradeSetupEntity matchingAnchor(List<TriggeredTradeSetupEntity> legs,
            TriggeredTradeSetupEntity original, TriggeredTradeStatus status, String orderId) {
        if (legs.size() < 2) return null;
        var anchor = legs.getLast();
        if (!original.getId().equals(anchor.getId()) || !AppNgTrading.brokerLimit(anchor)
                || anchor.getStatus() != status || !Objects.equals(anchor.getExitOrderId(), orderId))
            return null;
        for (int i = 0; i < legs.size() - 1; i++) {
            if (!holdsForOrder(legs.get(i), anchor)) return null;
        }
        return anchor;
    }

    private static boolean holdsForOrder(TriggeredTradeSetupEntity member, TriggeredTradeSetupEntity anchor) {
        return Objects.equals(member.getSource(), anchor.getSource())
                && Objects.equals(member.getExchange(), anchor.getExchange())
                && Objects.equals(member.getSpotScripCode(), anchor.getSpotScripCode())
                && member.getId() < anchor.getId() && member.getStatus() == EXIT_TRIGGERED && member.getExitOrderId() == null
                && member.getQuantity() != null && member.getQuantity() > 0 && member.getLots() != null && member.getLots() > 0
                && Objects.equals(member.getAppNgLimitPrice(), anchor.getAppNgLimitPrice());
    }

    private static void restore(TriggeredTradeSetupEntity leg) {
        leg.setStatus(EXECUTED);
        leg.setReason(null);
        leg.setExitReason(null);
        leg.setExitOrderId(null);
        leg.setExitOrderPlacedAt(null);
        leg.setExitClaimedAt(null);
        leg.setAppNgLimitPrice(null);
        leg.setAppNgLimitId(null);
    }
}
