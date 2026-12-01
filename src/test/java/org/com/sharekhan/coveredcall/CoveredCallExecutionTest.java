package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import org.com.sharekhan.cache.QuoteCacheService;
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
  void finalAdmissionUsesReservedLimitAndExactBidQuantity() {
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
            .exchange("NF")
            .entryAction("SELL")
            .quantity(350L)
            .entryPrice(50d)
            .build();
    var p = new CoveredCallPosition();
    p.setLimitPrice(50d);
    when(guard.position(t)).thenReturn(p);
    var q =
        QuoteCacheService.QuoteSnapshot.builder()
            .scripCode(22)
            .bestBid(50.10)
            .bestAsk(50.15)
            .bidQuantity(350d)
            .askQuantity(350d)
            .coherentBook(true)
            .lastBookAt(Instant.now())
            .build();
    when(books.book(22, "NF", false, 350)).thenReturn(q);
    var ctx = new BrokerContext();
    when(broker.placeOrder(t, ctx, 50d))
        .thenReturn(OrderPlacementResult.builder().success(true).build());
    OrderPlacementResult result =
        ReflectionTestUtils.invokeMethod(
            execution, "attemptEntryPlacement", t, 50d, ctx, broker, false);
    assertThat(result.isSuccess()).isTrue();
    verify(broker).placeOrder(t, ctx, 50d);
    verify(guard).position(t);
  }

  @Test
  void insufficientBidDepthOrMissingBookNeverSubmits() {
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
            .exchange("NF")
            .entryAction("SELL")
            .quantity(350L)
            .entryPrice(50d)
            .build();
    var p = new CoveredCallPosition();
    p.setLimitPrice(50d);
    when(guard.position(t)).thenReturn(p);
    assertThatThrownBy(
            () ->
                ReflectionTestUtils.invokeMethod(
                    execution, "attemptEntryPlacement", t, 50d, new BrokerContext(), broker, false))
        .hasMessageContaining("fresh exact-contract book");
    when(books.book(22, "NF", false, 350))
        .thenReturn(
            QuoteCacheService.QuoteSnapshot.builder()
                .bestBid(50d)
                .bestAsk(50.05)
                .bidQuantity(349d)
                .askQuantity(350d)
                .coherentBook(true)
                .lastBookAt(Instant.now())
                .build());
    assertThatThrownBy(
            () ->
                ReflectionTestUtils.invokeMethod(
                    execution, "attemptEntryPlacement", t, 50d, new BrokerContext(), broker, false))
        .hasMessageContaining("outside your covered call limit");
    verifyNoInteractions(broker);
  }
}
