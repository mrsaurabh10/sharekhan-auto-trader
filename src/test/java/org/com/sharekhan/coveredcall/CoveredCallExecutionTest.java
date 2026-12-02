package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.com.sharekhan.dto.*;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.service.TradeExecutionService;
import org.com.sharekhan.service.broker.SharekhanBrokerService;
import org.com.sharekhan.strategy.batman.BatmanBooks;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class CoveredCallExecutionTest {
  @Test
  void publicOrderPayloadCannotForgeCoveredCallSource() {
    var execution = mock(TradeExecutionService.class, CALLS_REAL_METHODS);
    var r = new TriggerRequest();
    r.setSource("covered-call:forged");
    r.setAction("SELL");
    r.setExchange("NF");
    r.setOptionType("CE");
    assertThatThrownBy(
            () -> ReflectionTestUtils.invokeMethod(execution, "normalizedEntryAction", r))
        .hasMessageContaining("server-owned reservation");
  }

  @Test
  void restingSellUsesReservedLimitWithoutRequiringExecutableDepthOrQuotes() {
    assertRestingLimit("SELL", "NF", 56d);
  }

  @Test
  void restingStockBuyUsesReservedLimitWithoutRequiringExecutableDepthOrQuotes() {
    assertRestingLimit("BUY", "NC", 1179.1);
  }

  void assertRestingLimit(String side, String exchange, double limit) {
    var execution = mock(TradeExecutionService.class, CALLS_REAL_METHODS);
    var guard = mock(CoveredCallGuard.class);
    var books = mock(BatmanBooks.class);
    var broker = mock(SharekhanBrokerService.class);
    ReflectionTestUtils.setField(execution, "coveredCallGuard", guard);
    ReflectionTestUtils.setField(execution, "batmanBooks", books);
    var t =
        TriggeredTradeSetupEntity.builder()
            .source("covered-call:one")
            .scripCode(22)
            .exchange(exchange)
            .entryAction(side)
            .quantity(350L)
            .entryPrice(limit)
            .build();
    var p = new CoveredCallPosition();
    p.setLimitPrice(limit);
    when(guard.position(t)).thenReturn(p);
    var ctx = new BrokerContext();
    when(broker.placeOrder(t, ctx, limit))
        .thenReturn(
            OrderPlacementResult.builder()
                .success(true)
                .orderId("PENDING-LIMIT")
                .status("Pending")
                .build());
    OrderPlacementResult result =
        ReflectionTestUtils.invokeMethod(
            execution, "attemptEntryPlacement", t, 1d, ctx, broker, true);
    assertThat(result.isSuccess()).isTrue();
    assertThat(result.getStatus()).isEqualTo("Pending");
    verify(broker, times(1)).placeOrder(t, ctx, limit);
    verify(guard).position(t);
    verifyNoInteractions(books);
  }

  @Test
  void failedCoverageNeverSubmitsEvenAsRestingLimit() {
    var execution = mock(TradeExecutionService.class, CALLS_REAL_METHODS);
    var guard = mock(CoveredCallGuard.class);
    var broker = mock(SharekhanBrokerService.class);
    ReflectionTestUtils.setField(execution, "coveredCallGuard", guard);
    var t = TriggeredTradeSetupEntity.builder().source("covered-call:one").build();
    when(guard.position(t))
        .thenThrow(
            new org.com.sharekhan.exception.EntryNotReadyException(
                "Holdings no longer cover the reserved calls"));
    assertThatThrownBy(
            () ->
                ReflectionTestUtils.invokeMethod(
                    execution, "attemptEntryPlacement", t, 56d, new BrokerContext(), broker, false))
        .hasMessageContaining("no longer cover");
    verifyNoInteractions(broker);
  }

  @Test
  void restingCoveredEntryDoesNotStartPriceChasing() {
    var execution = mock(TradeExecutionService.class, CALLS_REAL_METHODS);
    var controls = mock(org.com.sharekhan.repository.EntryChaseControlRepository.class);
    ReflectionTestUtils.setField(execution, "entryChaseControlRepository", controls);
    var t =
        TriggeredTradeSetupEntity.builder()
            .id(42L)
            .orderId("PENDING-LIMIT")
            .source("covered-call:one")
            .status(org.com.sharekhan.enums.TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION)
            .build();
    ReflectionTestUtils.invokeMethod(execution, "scheduleEntryOrderChaseLocked", t, false);
    verifyNoInteractions(controls);
  }
}
