package org.com.sharekhan.service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.com.sharekhan.repository.TriggerTradeRequestRepository;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.com.sharekhan.service.broker.BrokerServiceFactory;
import org.com.sharekhan.service.broker.SharekhanBrokerService;
import org.com.sharekhan.ws.WebSocketClientService;
import org.com.sharekhan.ws.WebSocketSubscriptionHelper;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrderStatusPollingServiceSharekhanTargetTest {
    private final TriggeredTradeSetupRepository trades = mock(TriggeredTradeSetupRepository.class);
    private final TradeExecutionService engine = mock(TradeExecutionService.class);
    private final SharekhanBrokerService broker = mock(SharekhanBrokerService.class);
    private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    private final ScheduledFuture<?> timer = mock(ScheduledFuture.class);
    private final TriggeredTradeSetupEntity trade = TriggeredTradeSetupEntity.builder()
            .id(88L).appUserId(4L).brokerCredentialsId(7L).symbol("LODHA").exchange("NF").scripCode(109724)
            .status(TriggeredTradeStatus.TARGET_ORDER_PLACED).exitReason("TARGET_HIT")
            .quantity(625L).lots(1).actualEntryPrice(80.10).entryPrice(80.10)
            .orderId("223232036").exitOrderId("223232669").build();
    private OrderStatusPollingService service;

    @BeforeEach
    void setUp() {
        var credentials = mock(BrokerCredentialsRepository.class);
        when(credentials.findById(7L)).thenReturn(Optional.of(BrokerCredentialsEntity.builder()
                .id(7L).appUserId(4L).brokerName("Sharekhan").customerId(123L).apiKey("test-api-key").build()));
        var factory = mock(BrokerServiceFactory.class);
        when(factory.getService("Sharekhan")).thenReturn(broker);
        service = new OrderStatusPollingService(trades, mock(TriggerTradeRequestRepository.class),
                mock(WebSocketClientService.class), engine, mock(WebSocketSubscriptionHelper.class), credentials, factory);
        service.shutdown();
        ReflectionTestUtils.setField(service, "executor", scheduler);
        ReflectionTestUtils.setField(service, "telegramNotificationService", mock(TelegramNotificationService.class));
        ReflectionTestUtils.setField(service, "orderPollDelayMs", 2000L);
        setTime("2026-12-04T04:32:00Z");
        when(trades.findById(88L)).thenReturn(Optional.of(trade));
        when(engine.evaluateOrderFinalStatus(any(), any())).thenCallRealMethod();
        doAnswer(call -> {
            call.getArgument(1, Runnable.class).run();
            return null;
        }).when(engine).reconcileEntryUnderLock(anyLong(), any(Runnable.class));
        doReturn(timer).when(scheduler).scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), eq(TimeUnit.MILLISECONDS));
    }

    @AfterEach
    void shutDown() {
        service.shutdown();
    }

    @Test
    void cancelledSellReleasesOnlyWhenTheExactBrokerOrderConfirmsZeroFill() {
        assertThat(OrderStatusPollingService.sharekhanLimitInactivity(
                trade, history("Cancelled", "223232669", 0, 0), "223232669")).isEqualTo(OrderStatusPollingService.LimitInactivity.ZERO_FILL);
        assertThat(OrderStatusPollingService.sharekhanLimitInactivity(
                trade, history("Cancelled", "223232669", 100, 0), "223232669")).isEqualTo(OrderStatusPollingService.LimitInactivity.REQUIRES_RECONCILIATION);
        assertThat(OrderStatusPollingService.sharekhanLimitInactivity(
                trade, history("Cancelled", "different-order", 0, 0), "223232669")).isEqualTo(OrderStatusPollingService.LimitInactivity.UNCONFIRMED);
        assertThat(OrderStatusPollingService.sharekhanLimitInactivity(
                trade, history("Cancellation Rejected", "223232669", 0, 625), "223232669")).isEqualTo(OrderStatusPollingService.LimitInactivity.UNCONFIRMED);
        var missingQuantity = history("Cancelled", "223232669", 0, 0);
        missingQuantity.getJSONArray("data").getJSONObject(0).remove("execQty");
        assertThat(OrderStatusPollingService.sharekhanLimitInactivity(
                trade, missingQuantity, "223232669")).isEqualTo(OrderStatusPollingService.LimitInactivity.REQUIRES_RECONCILIATION);
    }

    @Test
    void exchangeTerminalStatusesRequireExactZeroFill() {
        for (String status : java.util.List.of("Exchange Cancelled", "Exchange Rejected")) {
            assertThat(OrderStatusPollingService.sharekhanLimitInactivity(
                    trade, history(status, "223232669", 0, 625), "223232669"))
                    .isEqualTo(OrderStatusPollingService.LimitInactivity.ZERO_FILL);
            assertThat(OrderStatusPollingService.sharekhanLimitInactivity(
                    trade, history(status, "223232669", 125, 500), "223232669"))
                    .isEqualTo(OrderStatusPollingService.LimitInactivity.REQUIRES_RECONCILIATION);
        }
    }

    @Test
    void gasEntryConfirmsAt2332DuringWinterButDoesNotExtendSummerOrStrategyHours() {
        trade.setExchange("MX");
        trade.setSymbol("NATURALGAS");
        trade.setStatus(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION);
        trade.setExitOrderId(null);
        trade.setExitReason(null);
        trade.setSource("app_ng");
        var full = history("Fully Executed", trade.getOrderId(), 625, 0);
        full.getJSONArray("data").getJSONObject(0).put("buySell", "B")
                .put("updateDate", "2026-12-21 23:32:29");
        when(broker.fetchOrderStatus(eq(trade), any(), eq(trade.getOrderId()))).thenReturn(full);
        service.monitorOrderStatus(trade);
        var callback = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleWithFixedDelay(callback.capture(), eq(250L), eq(2000L), eq(TimeUnit.MILLISECONDS));
        setTime("2026-06-22T18:02:30Z");
        callback.getValue().run();
        setTime("2026-12-21T18:25:00Z");
        callback.getValue().run();
        setTime("2026-12-21T18:02:30Z");
        trade.setSource("strategy:MCX_NATURALGAS_ATM_BREAKOUT");
        callback.getValue().run();
        verifyNoInteractions(broker);
        trade.setSource("app_ng");
        callback.getValue().run();
        verify(broker).fetchOrderStatus(eq(trade), any(), eq(trade.getOrderId()));
        assertThat(trade.getStatus()).isEqualTo(TriggeredTradeStatus.EXECUTED);
        verify(engine).handleEntryOrderExecution(trade);
        verify(timer).cancel(false);
    }

    @Test
    void liveLimitKeepsMonitoringAfterCancelRejectionAndReleasesOnVerifiedCancellation() {
        setTime("2026-12-04T04:34:00Z");
        trade.setSymbol("NATURALGAS");
        trade.setExchange("MX");
        trade.setSource("app_ng");
        trade.setStatus(TriggeredTradeStatus.EXIT_ORDER_PLACED);
        trade.setExitReason(org.com.sharekhan.appng.AppNgTrading.BROKER_LIMIT_EXIT);
        when(broker.fetchOrderStatus(eq(trade), any(), eq("223232669")))
                .thenReturn(history("Cancellation Rejected", "223232669", 0, 625),
                        history("Cancelled", "223232669", 0, 0));
        when(engine.releaseInactiveAppNgBrokerLimit(trade, "223232669")).thenReturn(true);

        service.monitorOrderStatus(trade);
        var callback = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleWithFixedDelay(callback.capture(), eq(250L), eq(2_000L), eq(TimeUnit.MILLISECONDS));
        callback.getValue().run();
        verify(timer, never()).cancel(false);
        verify(trades, never()).save(any());
        callback.getValue().run();
        verify(engine).releaseInactiveAppNgBrokerLimit(trade, "223232669");
        verify(engine).notifyAppNgPositionChanged(trade);
        verify(timer).cancel(false);
    }

    @Test
    void combinedLimitMonitorRequiresTheCombinedFillQuantity() {
        setTime("2026-12-04T04:34:00Z");
        trade.setSymbol("NATURALGAS");
        trade.setExchange("MX");
        trade.setSource("app_ng");
        trade.setStatus(TriggeredTradeStatus.EXIT_ORDER_PLACED);
        trade.setExitReason(org.com.sharekhan.appng.AppNgTrading.BROKER_LIMIT_EXIT);
        var group = mock(org.com.sharekhan.appng.AppNgLimitGroup.class);
        ReflectionTestUtils.setField(service, "appNgLimitGroup", group);
        var brokerOrder = TriggeredTradeSetupEntity.builder().id(88L).appUserId(4L).brokerCredentialsId(7L)
                .symbol("NATURALGAS").exchange("MX").scripCode(109724)
                .status(TriggeredTradeStatus.EXIT_ORDER_PLACED).quantity(1250L)
                .exitOrderId("223232669").build();
        when(group.orderTrade(trade)).thenReturn(brokerOrder);
        var full = history("Fully Executed", "223232669", 1250, 0);
        full.getJSONArray("data").getJSONObject(0).put("orderQty", 1250);
        when(broker.fetchOrderStatus(eq(trade), any(), eq("223232669")))
                .thenReturn(history("Fully Executed", "223232669", 625, 0), full);
        var time = LocalDateTime.of(2026, 12, 4, 10, 3, 40);
        var telegram = mock(TelegramNotificationService.class);
        ReflectionTestUtils.setField(service, "telegramNotificationService", telegram);
        when(group.filled(trade, "223232669", 1250L, 84d, time)).thenReturn(Optional.of(
                new org.com.sharekhan.appng.AppNgLimitGroup.FillSummary(2, new BigDecimal("85.2500"),
                        new BigDecimal("84.0"), new BigDecimal("-1562.50"))));

        service.monitorOrderStatus(trade);
        var callback = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleWithFixedDelay(callback.capture(), eq(250L), eq(2_000L), eq(TimeUnit.MILLISECONDS));
        callback.getValue().run();
        verifyNoInteractions(telegram);
        verify(group, never()).filled(any(), anyString(), anyLong(), anyDouble(), any());
        callback.getValue().run();
        verify(group).filled(trade, "223232669", 1250L, 84d, time);
        var body = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendTradeMessageForBroker(eq(4L), eq(7L), anyString(), body.capture());
        assertThat(body.getValue()).contains("EXITED_SUCCESS", "Total lots: 2", "Avg entry: ₹85.25",
                "Exit price: ₹84.0", "Gross P&L: ₹-1562.50", "Order ID: 223232669");
        verifyNoMoreInteractions(telegram);
        verify(engine).notifyAppNgPositionChanged(trade);
        verify(timer).cancel(false);
    }

    @ParameterizedTest
    @EnumSource(value = TriggeredTradeStatus.class, names = {"TARGET_ORDER_PLACED", "EXIT_TRIGGERED", "EXIT_ORDER_PLACED"})
    void brokerHistoryClosesExactTargetWithoutWebsocketHint(TriggeredTradeStatus status) {
        trade.setStatus(status);
        when(broker.fetchOrderStatus(eq(trade), any(), eq("223232669")))
                .thenReturn(history("Pending", "223232669", 0, 625), history("Fully Executed", "223232669", 625, 0));
        var fillTime = LocalDateTime.of(2026, 12, 4, 10, 3, 40);
        when(trades.markSharekhanTargetExited(88L, 7L, "223232669", 84.0, fillTime, 2437.5, 108.32, 2329.18))
                .thenReturn(1);

        var poll = startMonitoring();
        poll.run();
        assertThat(trade.getStatus()).isEqualTo(status);
        verify(timer, never()).cancel(false);
        setTime("2026-12-04T04:35:00Z");
        poll.run();
        poll.run();

        assertThat(trade.getStatus()).isEqualTo(TriggeredTradeStatus.EXITED_SUCCESS);
        verify(trades).markSharekhanTargetExited(88L, 7L, "223232669", 84.0, fillTime, 2437.5, 108.32, 2329.18);
        verify(engine).advanceStagedTargetStopsAfterTargetExit(trade);
        verify(broker, times(2)).fetchOrderStatus(eq(trade), any(), eq("223232669"));
        verify(broker, never()).placeExitOrder(any(), any(), anyDouble());
        verify(timer).cancel(false);
    }

    @Test
    void partialOrUnrelatedFillKeepsMonitoring() {
        when(broker.fetchOrderStatus(eq(trade), any(), eq("223232669")))
                .thenReturn(history("Fully Executed", "223232698", 625, 0), history("Fully Executed", "223232669", 20, 605));

        var poll = startMonitoring();
        poll.run();
        poll.run();

        assertThat(trade.getStatus()).isEqualTo(TriggeredTradeStatus.TARGET_ORDER_PLACED);
        verify(trades, never()).markSharekhanTargetExited(anyLong(), anyLong(), anyString(), anyDouble(), any(), anyDouble(), anyDouble(), anyDouble());
        verify(timer, never()).cancel(false);
    }

    @Test
    void pollsSparinglyOutsideMarketAndSkipsWhenExitChaseOwnsReconciliation() {
        when(broker.fetchOrderStatus(eq(trade), any(), eq("223232669")))
                .thenReturn(history("Pending", "223232669", 0, 625));
        setTime("2026-12-04T11:00:00Z");
        var poll = startMonitoring();
        when(engine.isExitOrderChaseActive(88L)).thenReturn(true);
        poll.run();
        verifyNoInteractions(broker);
        when(engine.isExitOrderChaseActive(88L)).thenReturn(false);
        poll.run();
        setTime("2026-12-04T11:01:00Z");
        poll.run();
        setTime("2026-12-04T11:15:00Z");
        poll.run();
        verify(broker, times(2)).fetchOrderStatus(eq(trade), any(), eq("223232669"));
    }

    private Runnable startMonitoring() {
        service.monitorOrderStatus(trade);
        var callback = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleWithFixedDelay(callback.capture(), eq(250L), eq(60_000L), eq(TimeUnit.MILLISECONDS));
        return callback.getValue();
    }

    private void setTime(String instant) {
        ReflectionTestUtils.setField(service, "monitorClock", Clock.fixed(Instant.parse(instant), ZoneOffset.UTC));
    }

    private JSONObject history(String status, String orderId, int filled, int open) {
        return new JSONObject().put("data", new JSONArray().put(new JSONObject()
                .put("orderId", orderId).put("orderStatus", status).put("scripCode", "109724")
                .put("exchange", trade.getExchange()).put("buySell", "S").put("orderQty", 625).put("execQty", filled)
                .put("openQty", open).put("avgPrice", filled > 0 ? "84.00" : "0")
                .put("updateDate", "2026-12-04 10:03:40")));
    }
}
