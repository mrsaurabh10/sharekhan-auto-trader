package org.com.sharekhan.service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.util.TradeSide;
import org.json.JSONObject;

/** Apply only exact full entry/exit evidence returned by the scoped MStock adapter. No orders. */
public final class MStockExternalClose {
    private MStockExternalClose() {}
    public static void apply(TriggeredTradeSetupEntity trade, JSONObject evidence) {
        double entry=evidence.getDouble("entryPrice"),exit=evidence.getDouble("exitPrice");
        var entered=LocalDateTime.parse(evidence.getString("entryTime"));var exited=LocalDateTime.parse(evidence.getString("exitTime"));
        String entryId=evidence.getString("entryOrderId"),exitId=evidence.getString("exitOrderId");
        if(!Double.isFinite(entry)||!Double.isFinite(exit)||entry<=0||exit<=0||exited.isBefore(entered)
                ||trade.getQuantity()==null||trade.getQuantity()!=evidence.getLong("quantity")
                ||!entryId.matches("[1-9][0-9]*")||!exitId.matches("[1-9][0-9]*")||entryId.equals(exitId))
            throw new IllegalArgumentException("Invalid full broker closure evidence");
        trade.setOrderId(entryId);trade.setActualEntryPrice(entry);trade.setEntryAt(entered);
        trade.setExitOrderId(exitId);trade.setExitPrice(exit);trade.setExitedAt(exited);
        trade.setExitReason("BROKER_MANUAL_CLOSE");trade.setReason(null);
        trade.setComment("Exact entry and manual exit fills reconciled; no order submitted by recovery.");
        trade.setStatus(TriggeredTradeStatus.EXITED_SUCCESS);
        trade.setPnl(BigDecimal.valueOf(exit).subtract(BigDecimal.valueOf(entry)).multiply(BigDecimal.valueOf(trade.getQuantity()))
                .multiply(BigDecimal.valueOf(TradeSide.sign(trade))).doubleValue());
        var charges=TradeCostCalculator.calculateCharges(trade);
        if(charges!=null){trade.setTradeCost(charges.totalTradeCost());trade.setEffectivePnl(charges.effectivePnl());}
    }
}
