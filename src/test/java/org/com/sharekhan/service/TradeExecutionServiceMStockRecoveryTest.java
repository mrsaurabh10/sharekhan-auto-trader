package org.com.sharekhan.service;
import java.util.*;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.mstock.MStockSubmissionStore;
import org.com.sharekhan.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class TradeExecutionServiceMStockRecoveryTest {
    @Test void restoresAnAlreadyClosedOrphanAsClosedWithoutEntryOrExitHooks() {
        var engine=mock(TradeExecutionService.class,CALLS_REAL_METHODS);
        var requests=mock(TriggerTradeRequestRepository.class);var trades=mock(TriggeredTradeSetupRepository.class);
        var accounts=mock(BrokerCredentialsRepository.class);var submissions=mock(MStockSubmissionStore.class);
        var factory=mock(org.com.sharekhan.service.broker.BrokerServiceFactory.class);
        var broker=mock(org.com.sharekhan.service.broker.MStockBrokerService.class);
        ReflectionTestUtils.setField(engine,"triggerTradeRequestRepository",requests);ReflectionTestUtils.setField(engine,"triggeredTradeRepo",trades);
        ReflectionTestUtils.setField(engine,"brokerCredentialsRepository",accounts);ReflectionTestUtils.setField(engine,"brokerServiceFactory",factory);
        ReflectionTestUtils.setField(engine,"mStockSubmissions",submissions);
        ReflectionTestUtils.setField(engine,"cryptoService",mock(org.com.sharekhan.util.CryptoService.class));
        ReflectionTestUtils.setField(engine,"preparedStrategyEntriesInFlight",java.util.concurrent.ConcurrentHashMap.newKeySet());
        ReflectionTestUtils.setField(engine,"brokerTriggerEntriesInFlight",java.util.concurrent.ConcurrentHashMap.newKeySet());
        var request=TriggerTradeRequestEntity.builder().id(99L).appUserId(1L).brokerCredentialsId(5L).exchange("NF").scripCode(64038)
            .quantity(65L).lots(1).source("strategy:THREE_CANDLE_ATM").entryPrice(25555.9).stopLoss(25576.65).target1(25535.15)
            .status(TriggeredTradeStatus.REJECTED).build();
        when(requests.findByIdForReconciliation(99L)).thenReturn(Optional.of(request));
        when(accounts.findById(5L)).thenReturn(Optional.of(BrokerCredentialsEntity.builder().id(5L).appUserId(1L).brokerName("MStock").build()));
        when(factory.getService("MStock")).thenReturn(broker);
        when(submissions.latest(5L,"ENTRY:REQUEST:99:0")).thenReturn(Optional.of(new MStockSubmissionStore.Attempt("MSknown",1,null,null)));
        var close=new org.json.JSONObject().put("entryOrderId","12345").put("exitOrderId","67890").put("entryPrice",340.75).put("exitPrice",344.9)
            .put("quantity",65).put("entryTime","2026-12-02T12:00:39").put("exitTime","2026-12-02T12:09:36");
        when(broker.fetchOrderStatus(any(),any(),eq("MSTOCK-TAG-MSknown"))).thenReturn(new org.json.JSONObject().put("data",new org.json.JSONArray())
            .put("resolvedOrderId","12345").put("externalClose",close));
        when(trades.saveAndFlush(any())).thenAnswer(c->c.getArgument(0));
        assertThat(engine.recoverMStockSubmittedEntry(99L,5L,"MSknown")).isTrue();
        var captured=org.mockito.ArgumentCaptor.forClass(TriggeredTradeSetupEntity.class);verify(trades).saveAndFlush(captured.capture());
        assertThat(captured.getValue().getStatus()).isEqualTo(TriggeredTradeStatus.EXITED_SUCCESS);
        assertThat(captured.getValue().getPnl()).isEqualTo(269.75);assertThat(request.getStatus()).isEqualTo(TriggeredTradeStatus.EXECUTED);
        verify(engine,never()).handleEntryOrderExecution(any());verify(broker,never()).placeOrder(any(),any(),anyDouble());
        verify(broker,never()).placeExitOrder(any(),any(),anyDouble());
    }
    @Test void existingTradeOrActiveSubmissionCannotBeRecoveredTwice() {
        var engine=mock(TradeExecutionService.class,CALLS_REAL_METHODS);
        var requests=mock(TriggerTradeRequestRepository.class);var trades=mock(TriggeredTradeSetupRepository.class);
        ReflectionTestUtils.setField(engine,"triggerTradeRequestRepository",requests);ReflectionTestUtils.setField(engine,"triggeredTradeRepo",trades);
        var active=java.util.concurrent.ConcurrentHashMap.<Long>newKeySet();active.add(99L);
        ReflectionTestUtils.setField(engine,"preparedStrategyEntriesInFlight",active);ReflectionTestUtils.setField(engine,"brokerTriggerEntriesInFlight",java.util.concurrent.ConcurrentHashMap.newKeySet());
        assertThat(engine.recoverMStockSubmittedEntry(99L,5L,"MSknown")).isFalse();verifyNoInteractions(requests,trades);
        active.clear();when(requests.findByIdForReconciliation(99L)).thenReturn(Optional.of(TriggerTradeRequestEntity.builder().id(99L).brokerCredentialsId(5L).build()));
        when(trades.findByTriggerRequestId(99L)).thenReturn(List.of(new TriggeredTradeSetupEntity()));
        assertThat(engine.recoverMStockSubmittedEntry(99L,5L,"MSknown")).isFalse();verify(trades,never()).saveAndFlush(any());
    }
}
