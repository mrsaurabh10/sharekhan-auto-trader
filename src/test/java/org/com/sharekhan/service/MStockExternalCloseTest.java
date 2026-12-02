package org.com.sharekhan.service;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class MStockExternalCloseTest {
    @Test void recordsExactBrokerManualClosureAndDecimalPnlWithoutChangingStrategyLevels() {
        var trade=TriggeredTradeSetupEntity.builder().quantity(65L).lots(1).entryPrice(25555.9).stopLoss(25576.65).target1(25535.15)
                .status(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION).build();
        var evidence=new JSONObject().put("entryOrderId","23522612021643").put("exitOrderId","22222612021671")
                .put("entryPrice",340.75).put("exitPrice",344.9).put("quantity",65)
                .put("entryTime","2026-12-02T12:00:39").put("exitTime","2026-12-02T12:09:36");
        MStockExternalClose.apply(trade,evidence);
        assertThat(trade.getStatus()).isEqualTo(TriggeredTradeStatus.EXITED_SUCCESS);
        assertThat(trade.getPnl()).isEqualTo(269.75);assertThat(trade.getExitReason()).isEqualTo("BROKER_MANUAL_CLOSE");
        assertThat(trade.getActualEntryPrice()).isEqualTo(340.75);assertThat(trade.getEntryPrice()).isEqualTo(25555.9);
        assertThat(trade.getStopLoss()).isEqualTo(25576.65);assertThat(trade.getTarget1()).isEqualTo(25535.15);
        evidence.put("quantity",20);
        assertThatThrownBy(()->MStockExternalClose.apply(trade,evidence)).isInstanceOf(IllegalArgumentException.class);
    }
}
