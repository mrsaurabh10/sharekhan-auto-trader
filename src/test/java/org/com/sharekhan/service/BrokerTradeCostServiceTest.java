package org.com.sharekhan.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class BrokerTradeCostServiceTest {
    private final BrokerCredentialsRepository brokers = mock(BrokerCredentialsRepository.class);
    private final BrokerTradeCostService costs = new BrokerTradeCostService(brokers);

    private TriggeredTradeSetupEntity option() {
        return TriggeredTradeSetupEntity.builder().brokerCredentialsId(7L).optionType("PE").exchange("NF")
                .quantity(65L).lots(1).actualEntryPrice(340.75).exitPrice(344.90).pnl(269.75)
                .entryAt(LocalDate.of(2026,12,2).atTime(12,0)).build();
    }
    private BrokerCredentialsEntity account(String broker) {
        var account = BrokerCredentialsEntity.builder().id(7L).brokerName(broker).build();
        when(brokers.findById(7L)).thenReturn(Optional.of(account));
        return account;
    }

    @Test void mstockNoteOrderUsesFiveRupeesPerSideAndCurrentTaxesWithoutChangingStoredValues() {
        account("MStock"); var trade = option(); trade.setTradeCost(999d); trade.setEffectivePnl(-729.25);
        var result = costs.calculate(trade);
        assertThat(result.brokerage()).isEqualTo(10d);
        assertThat(result.stt()).isEqualTo(33.63);
        assertThat(result.totalTradeCost()).isEqualTo(64.83);
        assertThat(result.effectivePnl()).isEqualTo(204.92);
        assertThat(trade.getTradeCost()).isEqualTo(999d);
        assertThat(trade.getPnl()).isEqualTo(269.75);
        assertThat(trade.getEffectivePnl()).isEqualTo(-729.25);
    }
    @Test void truncatedLegacyGrossIsCorrectedOnlyOnAccountDisplayCopy() {
        account("MStock"); var trade = option(); trade.setPnl(269d);
        var copy = costs.costView(trade);
        assertThat(copy.getPnl()).isEqualTo(269.75);
        assertThat(copy.getEffectivePnl()).isEqualTo(204.92);
        assertThat(trade.getPnl()).isEqualTo(269d);
    }
    @Test void multipleLotsInOneOrderDoNotMultiplyBrokerage() {
        account("MStock"); var trade = option(); trade.setLots(10); trade.setQuantity(650L);
        assertThat(costs.calculate(trade).brokerage()).isEqualTo(10d);
    }
    @Test void sharedEntryAllocatesOneEntryAndThreeExitFees() {
        account("MStock"); double fees = 0;
        for (int lots : new int[]{1,1,2}) {
            var trade = option(); trade.setTargetOrderGroupId(4L); trade.setOriginalLots(4); trade.setLots(lots);
            fees += costs.calculate(trade).brokerage();
        }
        assertThat(fees).isEqualTo(20d);
    }
    @Test void customZeroBrokerageStillIncludesStatutoryChargesAndEffectiveDateIsRespected() {
        var account = account("Dhan"); account.setOptionsBrokeragePerOrder(BigDecimal.ZERO);
        account.setOptionsBrokerageEffectiveFrom(LocalDate.of(2026,12,3)); var trade = option();
        assertThat(costs.calculate(trade)).isEqualTo(TradeCostCalculator.calculateCharges(trade));
        trade.setEntryAt(LocalDate.of(2026,12,3).atStartOfDay());
        assertThat(costs.calculate(trade).brokerage()).isZero();
        assertThat(costs.calculate(trade).totalTradeCost()).isPositive();
    }
    @Test void beforeObservedDateAndMissingDatesKeepReferenceModel() {
        account("MStock"); var trade = option(); trade.setEntryAt(LocalDate.of(2026,12,1).atStartOfDay());
        assertThat(costs.calculate(trade)).isEqualTo(TradeCostCalculator.calculateCharges(trade));
        trade.setEntryAt(null);
        assertThat(costs.calculate(trade)).isEqualTo(TradeCostCalculator.calculateCharges(trade));
    }
    @Test void bseUsesBseExchangeRateAndShortsUseActualSellSide() {
        account("MStock"); var trade = option(); trade.setExchange("BF"); trade.setEntryAction("SELL");
        var result = costs.calculate(trade);
        assertThat(result.exchangeTransactionCharges()).isEqualTo(14.48);
        assertThat(result.stt()).isEqualTo(33.22);
    }
    @Test void otherAccountsAndUnsupportedSegmentsKeepReferenceModel() {
        account("Sharekhan"); var trade = option();
        assertThat(costs.calculate(trade)).isEqualTo(TradeCostCalculator.calculateCharges(trade));
        trade.setOptionType(null); trade.setExchange("NC");
        assertThat(costs.calculate(trade)).isEqualTo(TradeCostCalculator.calculateCharges(trade));
        trade.setOptionType("PE"); trade.setExchange("NF"); trade.setExitReason("EXERCISED");
        assertThat(costs.calculate(trade)).isEqualTo(TradeCostCalculator.calculateCharges(trade));
    }
    @Test void unknownAccountAndOpenTradeAreSafe() {
        when(brokers.findById(7L)).thenReturn(Optional.empty()); var trade = option();
        assertThat(costs.calculate(trade)).isEqualTo(TradeCostCalculator.calculateCharges(trade));
        trade.setExitPrice(null); assertThat(costs.calculate(trade)).isNull(); assertThat(costs.calculate(null)).isNull();
    }
}
