package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.*;
import org.com.sharekhan.dto.TriggerRequest;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.onboarding.UserTradingAccess;
import org.com.sharekhan.repository.*;
import org.com.sharekhan.service.*;
import org.com.sharekhan.strategy.batman.BatmanBooks;
import org.junit.jupiter.api.*;
import org.springframework.transaction.support.*;

class CoveredCallServiceTest {
  BrokerCredentialsRepository brokers = mock(BrokerCredentialsRepository.class);
  ScriptMasterRepository scripts = mock(ScriptMasterRepository.class);
  CoveredCallRepository positions = mock(CoveredCallRepository.class);
  TriggerTradeRequestRepository requests = mock(TriggerTradeRequestRepository.class);
  TriggeredTradeSetupRepository trades = mock(TriggeredTradeSetupRepository.class);
  CoveredCallHoldings holdings = mock(CoveredCallHoldings.class);
  CoveredCallExposure exposure = mock(CoveredCallExposure.class);
  CurrentUserService current = mock(CurrentUserService.class);
  UserTradingAccess access = mock(UserTradingAccess.class);
  TradeExecutionService execution = mock(TradeExecutionService.class);
  BatmanBooks books = mock(BatmanBooks.class);
  TransactionTemplate tx = mock(TransactionTemplate.class);
  CoveredCallService service =
      new CoveredCallService(
          brokers, scripts, positions, requests, trades, holdings, exposure, current, access,
          execution, books, tx);
  Map<String, CoveredCallPosition> saved = new LinkedHashMap<>();
  BrokerCredentialsEntity broker;

  @SuppressWarnings("unchecked")
  @BeforeEach
  void setup() {
    broker = BrokerCredentialsEntity.builder().id(2L).appUserId(3L).brokerName("Sharekhan").build();
    when(brokers.findById(2L)).thenReturn(Optional.of(broker));
    when(brokers.lockForCoveredCall(2L)).thenReturn(Optional.of(broker));
    when(current.requireAppUserId()).thenReturn(3L);
    when(scripts.findById(11))
        .thenReturn(
            Optional.of(
                ScriptMasterEntity.builder()
                    .scripCode(11)
                    .tradingSymbol("POLICYBZR")
                    .exchange("NC")
                    .tickSize(.05)
                    .build()));
    when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("NF", "POLICYBZR"))
        .thenReturn(
            List.of(
                ScriptMasterEntity.builder()
                    .scripCode(22)
                    .tradingSymbol("POLICYBZR")
                    .exchange("NF")
                    .instrumentType("OS")
                    .optionType("CE")
                    .strikePrice(1240d)
                    .expiry("31/12/2099")
                    .lotSize(350)
                    .tickSize(.05)
                    .build()));
    when(holdings.load(broker))
        .thenReturn(List.of(new CoveredCallHoldings.Holding("POLICYBZR", 350, 350, 1000d)));
    when(tx.execute(any()))
        .thenAnswer(
            i ->
                ((TransactionCallback<Object>) i.getArgument(0))
                    .doInTransaction(new SimpleTransactionStatus()));
    when(positions.findByBrokerIdOrderByCreatedAtDesc(2L))
        .thenAnswer(i -> new ArrayList<>(saved.values()));
    when(positions.findByBrokerIdAndSubmissionKey(eq(2L), anyString()))
        .thenAnswer(
            i ->
                saved.values().stream()
                    .filter(p -> p.getSubmissionKey().equals(i.getArgument(1)))
                    .findFirst());
    when(positions.findById(anyString()))
        .thenAnswer(i -> Optional.ofNullable(saved.get(i.getArgument(0))));
    when(positions.saveAndFlush(any()))
        .thenAnswer(
            i -> {
              CoveredCallPosition p = i.getArgument(0);
              saved.put(p.getId(), p);
              return p;
            });
    when(positions.save(any())).thenAnswer(i -> i.getArgument(0));
    when(execution.executeTriggeredTrade(any()))
        .thenAnswer(
            i -> {
              TriggerRequest r = i.getArgument(0);
              assertThat(CoveredCallRules.authorized(r)).isTrue();
              return TriggerTradeRequestEntity.builder().id(9L).build();
            });
  }

  CoveredCallService.Order order(String key) {
    return new CoveredCallService.Order(2L, 11, 22, 1, null, 50d, key);
  }

  @Test
  void brokerReportReadsExecutionsWithoutRequiringHoldingsOrPlacingOrders() {
    broker.setCustomerId(123L);
    var row = new org.json.JSONObject("{\"customerId\":123,\"exchange\":\"NC\",\"scripCode\":11,\"tradingSymbol\":\"POLICYBZR\",\"buyQty\":350,\"buyPrice\":1180,\"accessToken\":\"must-not-return\"}");
    var response = new org.json.JSONObject().put("status", 200).put("data", new org.json.JSONArray().put(row));
    when(holdings.exposure(broker)).thenReturn(new CoveredCallHoldings.Exposure(response, response));
    var report = service.brokerReport(2L, 11);
    assertThat(report.get("positions").toString()).contains("1180").doesNotContain("accessToken", "must-not-return", "customerId");
    verify(holdings, never()).load(any());
    verifyNoInteractions(execution, positions, requests, trades);
  }

  @Test
  void brokerReportRejectsOtherAccountsBeforeReadingBrokerData() {
    when(current.requireAppUserId()).thenReturn(99L);
    assertThatThrownBy(() -> service.brokerReport(2L, 11))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    verifyNoInteractions(holdings, execution);
  }

  @Test
  void settlementFailureDoesNotHideVerifiedBrokerPositionsOrImplyZeroHoldings() {
    var response = new org.json.JSONObject().put("status", 200).put("data", new org.json.JSONArray());
    when(holdings.exposure(broker)).thenReturn(new CoveredCallHoldings.Exposure(response, response));
    when(holdings.settlementReport(broker)).thenThrow(new IllegalStateException("unavailable"));
    var report = service.brokerReport(2L, 11);
    assertThat(report.get("holdingsVerified")).isEqualTo(false);
    assertThat(report).containsKeys("positions", "orders").doesNotContainKey("holdings");
    verifyNoInteractions(execution, positions, requests, trades);
  }

  @Test
  void brokerReportKeepsHistoricalRowsExplicitlyUnverifiedWhenMasterHasExpired() {
    broker.setCustomerId(123L);
    var row = new org.json.JSONObject("{\"customerId\":123,\"exchange\":\"NF\",\"scripCode\":99999,\"tradingSymbol\":\"POLICYBZR 29Dec2026 CE 1220\",\"sellQty\":350}");
    var response = new org.json.JSONObject().put("status", 200).put("data", new org.json.JSONArray().put(row));
    when(holdings.exposure(broker)).thenReturn(new CoveredCallHoldings.Exposure(response, response));
    var report = service.brokerReport(2L, 11);
    assertThat(report.get("positions").toString()).contains("masterIdentityVerified=false", "sellQty=350");
    verifyNoInteractions(execution, positions, requests, trades);
  }

  @Test
  void brokerReportRejectsWrongCustomerAndFlagsUnverifiedContractIdentity() {
    broker.setCustomerId(123L);
    var row = new org.json.JSONObject("{\"customerId\":999,\"exchange\":\"NC\",\"scripCode\":11,\"tradingSymbol\":\"POLICYBZR\"}");
    var response = new org.json.JSONObject().put("status", 200).put("data", new org.json.JSONArray().put(row));
    when(holdings.exposure(broker)).thenReturn(new CoveredCallHoldings.Exposure(response, response));
    assertThatThrownBy(() -> service.brokerReport(2L, 11)).hasMessageContaining("account identity");
    row.put("customerId", 123).put("exchange", "NF");
    assertThat(service.brokerReport(2L, 11).get("positions").toString())
        .contains("masterIdentityVerified=false");
    verifyNoInteractions(execution, positions, requests, trades);
  }

  @Test
  void saleReservesExactSharesAndUsesStandardPipeline() {
    var p = service.submit(order("11111111-1111-1111"), false);
    assertThat(p.getUnits()).isEqualTo(350);
    assertThat(p.getRequestId()).isEqualTo(9);
    var captor = org.mockito.ArgumentCaptor.forClass(TriggerRequest.class);
    verify(execution).executeTriggeredTrade(captor.capture());
    assertThat(captor.getValue().getAction()).isEqualTo("SELL");
    assertThat(captor.getValue().getQuantity()).isEqualTo(1);
    assertThat(captor.getValue().getExpiry()).isEqualTo("31/12/2099");
    verify(exposure).verify(broker, "POLICYBZR");
  }

  @Test
  void anotherCallCannotReuseReservedShares() {
    service.submit(order("11111111-1111-1111"), false);
    assertThatThrownBy(() -> service.submit(order("22222222-2222-2222"), false))
        .hasMessageContaining("Insufficient");
    verify(execution, times(1)).executeTriggeredTrade(any());
  }

  @Test
  void duplicateSubmissionReturnsOriginalWithoutNewOrder() {
    var a = service.submit(order("11111111-1111-1111"), false);
    assertThat(service.submit(order("11111111-1111-1111"), false)).isSameAs(a);
    verify(execution, times(1)).executeTriggeredTrade(any());
  }

  @Test
  void unknownBrokerOutcomeRetainsReservationAndNeverResubmits() {
    doThrow(new IllegalStateException("unknown")).when(execution).executeTriggeredTrade(any());
    assertThatThrownBy(() -> service.submit(order("11111111-1111-1111"), false))
        .hasMessageContaining("review");
    assertThat(saved.values().iterator().next().isReleased()).isFalse();
    service.submit(order("11111111-1111-1111"), false);
    verify(execution, times(1)).executeTriggeredTrade(any());
  }

  @Test
  void knownPrePlacementFailureReportsNoOrderAndDoesNotRetry() {
    doThrow(
            new org.com.sharekhan.exception.EntryNotReadyException(
                "Waiting for a fresh exact-contract book; no order submitted"))
        .when(execution)
        .executeTriggeredTrade(any());
    assertThatThrownBy(() -> service.submit(order("11111111-1111-1111"), false))
        .hasMessageContaining("no order submitted");
    service.submit(order("11111111-1111-1111"), false);
    verify(execution, times(1)).executeTriggeredTrade(any());
  }

  @Test
  void missingSharesCanBeBoughtButDoNotPermitCallSale() {
    when(holdings.load(broker)).thenReturn(List.of());
    var buy = new CoveredCallService.Order(2L, 11, 22, 1, 350, 1200d, "11111111-1111-1111");
    var p = service.submit(buy, true);
    assertThat(p.getKind()).isEqualTo("BUY_STOCK");
    assertThat(p.getUnits()).isEqualTo(350);
    assertThatThrownBy(() -> service.submit(order("22222222-2222-2222"), false))
        .hasMessageContaining("Insufficient");
    assertThatThrownBy(
            () ->
                service.submit(
                    new CoveredCallService.Order(2L, 11, 22, 1, 350, 1200d, "33333333-3333-3333"),
                    true))
        .hasMessageContaining("purchase already exists");
  }

  @Test
  void crossAccountAndWrongCallAreRejected() {
    when(current.requireAppUserId()).thenReturn(4L);
    assertThatThrownBy(() -> service.submit(order("11111111-1111-1111"), false))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    when(current.requireAppUserId()).thenReturn(3L);
    assertThatThrownBy(
            () ->
                service.submit(
                    new CoveredCallService.Order(2L, 11, 23, 1, null, 50d, "11111111-1111-1111"),
                    false))
        .hasMessageContaining("unexpired call");
    verifyNoInteractions(execution);
  }

  @Test
  void invalidTickAndExcessPurchaseAreRejected() {
    assertThatThrownBy(
            () ->
                service.submit(
                    new CoveredCallService.Order(2L, 11, 22, 1, null, 50.01, "11111111-1111-1111"),
                    false))
        .hasMessageContaining("tick");
    when(holdings.load(broker)).thenReturn(List.of());
    assertThatThrownBy(
            () ->
                service.submit(
                    new CoveredCallService.Order(2L, 11, 22, 1, 351, 1200d, "11111111-1111-1111"),
                    true))
        .hasMessageContaining("missing shares");
    verifyNoInteractions(execution);
  }

  @Test
  @SuppressWarnings("unchecked")
  void rejectedRequestHistoryIncludesTheReasonAndMessage() {
    var position = service.submit(order("11111111-1111-1111"), false);
    position.setReleased(true);
    when(requests.findBySource(CoveredCallRules.PREFIX + position.getId()))
        .thenReturn(
            List.of(
                TriggerTradeRequestEntity.builder()
                    .id(9L)
                    .status(TriggeredTradeStatus.REJECTED)
                    .reason("ENTRY_NOT_READY_NO_ORDER")
                    .comment("Waiting for a fresh exact-contract book; no order submitted")
                    .build()));
    var rows = service.positionViews(2L);
    var history = (List<Map<String, Object>>) rows.getFirst().get("requests");
    assertThat(history.getFirst())
        .containsEntry("reason", "ENTRY_NOT_READY_NO_ORDER")
        .containsEntry("message", "Waiting for a fresh exact-contract book; no order submitted");
    verify(execution, times(1)).executeTriggeredTrade(any());
  }

  @Test
  @SuppressWarnings("unchecked")
  void confirmedPurchaseShowsActualFillAndOrderWhileAwaitingEligibleHoldings() {
    when(holdings.load(broker)).thenReturn(List.of());
    var position =
        service.submit(
            new CoveredCallService.Order(2L, 11, 22, 1, 350, 1179.1, "11111111-1111-1111"), true);
    when(requests.findBySource(CoveredCallRules.PREFIX + position.getId()))
        .thenReturn(
            List.of(
                TriggerTradeRequestEntity.builder()
                    .id(9L)
                    .status(TriggeredTradeStatus.EXECUTED)
                    .build()));
    when(trades.findBySourceAndAppUserIdAndBrokerCredentialsId(
        CoveredCallRules.PREFIX + position.getId(), 3L, 2L))
        .thenReturn(
            List.of(
                TriggeredTradeSetupEntity.builder()
                    .id(88L)
                    .status(TriggeredTradeStatus.EXECUTED)
                    .quantity(350L)
                    .entryPrice(1179.1)
                    .actualEntryPrice(1179d)
                    .orderId("301559557")
                    .build()));
    var view = service.positionViews(2L).getFirst();
    var tradeViews = (List<Map<String, Object>>) view.get("trades");
    assertThat(tradeViews.getFirst())
        .containsEntry("status", TriggeredTradeStatus.EXECUTED)
        .containsEntry("actualEntryPrice", 1179d)
        .containsEntry("orderId", "301559557");
    assertThat(view.get("released")).isEqualTo(false);
    verify(execution, times(1)).executeTriggeredTrade(any());
  }

  @Test
  void cleanedRequestRetainsCombinedPnlAndFreshnessChecksWithThinDepth() {
    var p = service.submit(order("11111111-1111-1111"), false);
    var option = service.calls(11).getFirst();
    when(scripts.findById(22)).thenReturn(Optional.of(option));
    // No request row remains after nightly cleanup; the fill still values the position.
    when(trades.findBySourceAndAppUserIdAndBrokerCredentialsId(
        CoveredCallRules.PREFIX + p.getId(), 3L, 2L)).thenReturn(List.of(
        TriggeredTradeSetupEntity.builder().status(TriggeredTradeStatus.EXECUTED)
            .quantity(350L).actualEntryPrice(53d).build()));
    var now = java.time.Instant.now();
    java.util.function.Function<java.time.Instant, org.com.sharekhan.cache.QuoteCacheService.QuoteSnapshot>
        stockAt = at -> org.com.sharekhan.cache.QuoteCacheService.QuoteSnapshot.builder()
            .scripCode(11).coherentBook(true).bestBid(1200d).bestAsk(1200.2)
            .bidQuantity(1d).askQuantity(1d).lastBookAt(at).build();
    var stockMark = new java.util.concurrent.atomic.AtomicReference<>(stockAt.apply(now));
    var callMark = org.com.sharekhan.cache.QuoteCacheService.QuoteSnapshot.builder()
        .scripCode(22).coherentBook(true).bestBid(60d).bestAsk(60.5)
        .bidQuantity(350d).askQuantity(350d).lastBookAt(now).build();
    when(books.book(eq(11), eq("NC"), eq(false), anyLong())).thenAnswer(
        i -> (long) i.getArgument(3) <= 1 ? stockMark.get() : null);
    when(books.book(eq(22), eq("NF"), eq(true), anyLong())).thenReturn(callMark);
    clearInvocations(execution);
    assertThat((java.math.BigDecimal) service.positionViews(2L).getFirst().get("combinedGrossPnl"))
        .isEqualByComparingTo("67375.00");
    stockMark.set(stockAt.apply(now.minusSeconds(60)));
    assertThat(service.positionViews(2L).getFirst().get("combinedGrossPnl")).isNull();
    stockMark.set(stockAt.apply(now));
    p.setStockCost(null);
    assertThat(service.positionViews(2L).getFirst().get("combinedGrossPnl")).isNull();
    verifyNoInteractions(execution);
  }

  @Test
  void stockPurchaseQuoteRequiresOnlyMissingShares() {
    var preview =
        service.preview(
            new CoveredCallService.Order(2L, 11, 22, 2, null, 50d, "11111111-1111-1111"));
    assertThat(preview.get("averagePrice")).isNull();
    verify(books).book(11, "NC", true, 350);
    verify(books).book(22, "NF", false, 700);
  }

  @Test
  void ownedInventoryExposesSettlementBreakdownAndKeepsAvailabilitySeparate() {
    when(holdings.load(broker))
        .thenReturn(
            List.of(
                new CoveredCallHoldings.Holding(
                    "POLICYBZR",
                    0,
                    350,
                    1181.89,
                    0,
                    new CoveredCallHoldings.Settlement(350, 0, 350, 0, 0, true))));
    var row = service.inventory(2L).getFirst();
    assertThat(row)
        .containsEntry("receivableShares", 350L)
        .containsEntry("brokerReportedQuantity", 350L)
        .containsEntry("poolShares", 0L)
        .containsEntry("available", 350L)
        .containsEntry("reserved", 0L)
        .containsEntry("tradingAllowed", true);
    verifyNoInteractions(execution);
  }

  @Test
  void receivablesSatisfyOneLotPreviewButCannotBeReservedTwice() {
    when(holdings.load(broker))
        .thenReturn(
            List.of(
                new CoveredCallHoldings.Holding(
                    "POLICYBZR",
                    0,
                    350,
                    1181.89,
                    0,
                    new CoveredCallHoldings.Settlement(350, 0, 350, 0, 0, true))));
    assertThat(service.preview(order("receivable-key-1111")))
        .containsEntry("available", 350L)
        .containsEntry("missing", 0L)
        .containsEntry("receivableShares", 350L);
    service.submit(order("receivable-key-1111"), false);
    assertThatThrownBy(() -> service.submit(order("receivable-key-2222"), false))
        .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    verify(execution, times(1)).executeTriggeredTrade(any());
    assertThat(service.preview(order("receivable-key-3333")))
        .containsEntry("available", 0L)
        .containsEntry("missing", 350L);
  }
}
