package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.*;
import java.util.*;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.onboarding.UserTradingAccess;
import org.com.sharekhan.repository.*;
import org.com.sharekhan.service.*;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.*;

class CoveredCallCloseServiceTest {
  CoveredCallService accounts = mock(CoveredCallService.class);
  CoveredCallRepository positions = mock(CoveredCallRepository.class);
  CoveredCallCloseRepository jobs = mock(CoveredCallCloseRepository.class);
  BrokerCredentialsRepository brokers = mock(BrokerCredentialsRepository.class);
  TriggerTradeRequestRepository requests = mock(TriggerTradeRequestRepository.class);
  TriggeredTradeSetupRepository trades = mock(TriggeredTradeSetupRepository.class);
  ScriptMasterRepository scripts = mock(ScriptMasterRepository.class);
  CoveredCallHoldings holdings = mock(CoveredCallHoldings.class);
  CoveredCallExposure exposure = mock(CoveredCallExposure.class);
  CoveredCallQuotes quotes = mock(CoveredCallQuotes.class);
  CoveredCallCloseOrders orders = mock(CoveredCallCloseOrders.class);
  UserTradingAccess access = mock(UserTradingAccess.class);
  TransactionTemplate tx = mock(TransactionTemplate.class);
  TradeAuditService audit = mock(TradeAuditService.class);
  CoveredCallCloseService service;
  Map<String, CoveredCallCloseJob> saved = new LinkedHashMap<>();
  BrokerCredentialsEntity broker =
      BrokerCredentialsEntity.builder()
          .id(2L)
          .appUserId(1L)
          .customerId(123L)
          .brokerName("Sharekhan")
          .build();
  CoveredCallPosition p = new CoveredCallPosition(), buy = new CoveredCallPosition();
  ScriptMasterEntity stock =
      ScriptMasterEntity.builder()
          .scripCode(11)
          .exchange("NC")
          .tradingSymbol("POLICYBZR")
          .tickSize(.05)
          .build();
  ScriptMasterEntity option =
      ScriptMasterEntity.builder()
          .scripCode(22)
          .exchange("NF")
          .instrumentType("OS")
          .tradingSymbol("POLICYBZR")
          .optionType("CE")
          .expiry("29/12/2026")
          .strikePrice(1200d)
          .tickSize(.05)
          .lotSize(350)
          .build();
  TriggeredTradeSetupEntity call, stockTrade;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setup() {
    service =
        new CoveredCallCloseService(
            accounts, positions, jobs, brokers, trades, scripts, holdings, exposure,
            quotes, orders, access, tx, audit);
    time("2026-12-02T10:00:00");
    p.setId("call");
    p.setBrokerId(2L);
    p.setUserId(1L);
    p.setKind("SELL_CALL");
    p.setStockCode(11);
    p.setCallCode(22);
    p.setSymbol("POLICYBZR");
    p.setUnits(350);
    p.setStockCost(1179.1);
    p.setCallExpiry("29/12/2026");
    p.setCallStrike(1200d);
    p.setCallLotSize(350);
    buy.setId("buy");
    buy.setKind("BUY_STOCK");
    buy.setStockCode(11);
    buy.setBrokerId(2L);
    buy.setUserId(1L);
    call =
        TriggeredTradeSetupEntity.builder()
            .id(100L)
            .triggerRequestId(99L)
            .appUserId(1L)
            .brokerCredentialsId(2L)
            .source("covered-call:call")
            .quantity(350L)
            .entryAction("SELL")
            .symbol("POLICYBZR")
            .intraday(false)
            .exchange("NF")
            .optionType("CE")
            .scripCode(22)
            .expiry("29/12/2026")
            .strikePrice(1200d)
            .actualEntryPrice(56.65)
            .entryPrice(57d)
            .orderId("900")
            .status(TriggeredTradeStatus.EXECUTED)
            .build();
    stockTrade =
        TriggeredTradeSetupEntity.builder()
            .id(200L)
            .triggerRequestId(98L)
            .appUserId(1L)
            .brokerCredentialsId(2L)
            .source("covered-call:buy")
            .quantity(350L)
            .entryAction("BUY")
            .symbol("POLICYBZR")
            .intraday(false)
            .orderId("800")
            .exchange("NC")
            .scripCode(11)
            .actualEntryPrice(1179.1)
            .status(TriggeredTradeStatus.EXECUTED)
            .build();
    when(accounts.account(2L)).thenReturn(broker);
    when(brokers.findById(2L)).thenReturn(Optional.of(broker));
    when(brokers.lockForCoveredCall(2L)).thenReturn(Optional.of(broker));
    when(positions.findById("call")).thenReturn(Optional.of(p));
    when(positions.findById("buy")).thenReturn(Optional.of(buy));
    when(positions.findByBrokerIdOrderByCreatedAtDesc(2L)).thenReturn(List.of(p, buy));
    when(scripts.findById(11)).thenReturn(Optional.of(stock));
    when(scripts.findById(22)).thenReturn(Optional.of(option));
    when(trades.findBySourceAndAppUserIdAndBrokerCredentialsId("covered-call:call", 1L, 2L)).thenReturn(List.of(call));
    when(trades.findBySourceAndAppUserIdAndBrokerCredentialsId("covered-call:buy", 1L, 2L)).thenReturn(List.of(stockTrade));
    when(trades.findById(100L)).thenReturn(Optional.of(call));
    when(trades.findById(200L)).thenReturn(Optional.of(stockTrade));
    when(holdings.load(broker))
        .thenReturn(List.of(new CoveredCallHoldings.Holding("POLICYBZR", 0, 350, 1179.1, 350)));
    when(jobs.findById(anyString()))
        .thenAnswer(i -> Optional.ofNullable(saved.get(i.getArgument(0))));
    when(jobs.findByPositionId(anyString()))
        .thenAnswer(
            i ->
                saved.values().stream()
                    .filter(j -> Objects.equals(j.getPositionId(), i.getArgument(0)))
                    .findFirst());
    when(jobs.findByBrokerId(2L)).thenAnswer(i -> new ArrayList<>(saved.values()));
    when(jobs.findByStateIn(any()))
        .thenAnswer(
            i -> {
              Collection<String> states = i.getArgument(0);
              return saved.values().stream().filter(j -> states.contains(j.getState())).toList();
            });
    when(jobs.saveAndFlush(any()))
        .thenAnswer(
            i -> {
              CoveredCallCloseJob j = i.getArgument(0);
              saved.put(j.getId(), j);
              return j;
            });
    when(tx.execute(any()))
        .thenAnswer(
            i ->
                ((TransactionCallback<Object>) i.getArgument(0))
                    .doInTransaction(new SimpleTransactionStatus()));
    when(orders.callNet(broker, option)).thenReturn(-350L);
    when(orders.place(broker, option, true, 350, 50d)).thenReturn("1000");
    when(orders.place(broker, stock, false, 350, 1185d)).thenReturn("2000");
  }

  @Test
  void cleanedRequestStillAllowsReadOnlyExitReviewButAmbiguousFillsBlock() {
    var review = service.review("call", null);
    assertThat(review).containsEntry("units", 350L).containsEntry("callPremium", 56.65);
    verifyNoInteractions(requests);
    verify(orders, never()).place(any(), any(), anyBoolean(), anyLong(), anyDouble());
    when(trades.findBySourceAndAppUserIdAndBrokerCredentialsId("covered-call:call", 1L, 2L))
        .thenReturn(List.of(call, call));
    assertThatThrownBy(() -> service.review("call", null))
        .hasMessageContaining("single fully filled");
  }

  void time(String local) {
    ReflectionTestUtils.setField(
        service,
        "clock",
        Clock.fixed(
            LocalDateTime.parse(local).atZone(CoveredCallCloseSession.IST).toInstant(),
            ZoneOffset.UTC));
  }

  CoveredCallCloseService.Limits limits(String key, double stockPrice) {
    var l = new CoveredCallCloseService.Limits(50d, stockPrice, key, null);
    var review = service.review("call", l);
    return new CoveredCallCloseService.Limits(
        50d, stockPrice, key, (String) review.get("fingerprint"));
  }

  CoveredCallCloseJob start() {
    service.confirm("call", limits("1111111111111111", 1185d));
    return saved.values().iterator().next();
  }

  CoveredCallCloseOrders.Fill fill(String status, long qty, double price) {
    return new CoveredCallCloseOrders.Fill(
        status, qty, qty > 0 ? price : null, qty > 0 ? LocalDateTime.of(2026, 12, 2, 10, 5) : null);
  }

  void closeCall(CoveredCallCloseJob j) {
    when(orders.read(broker, option, true, 350, 50d, "1000", LocalDate.of(2026, 12, 2)))
        .thenReturn(fill("FULLYEXECUTED", 350, 49.5));
    when(orders.callNet(broker, option)).thenReturn(0L);
    service.advance(j.getId());
  }

  @Test
  void approvedLimitsReserveSharesAndSendOnlyCallFirst() {
    var j = start();
    assertThat(j.getState()).isEqualTo("CALL_PENDING");
    assertThat(p.isCloseStockPending()).isTrue();
    assertThat(p.isReleased()).isFalse();
    verify(orders).place(broker, option, true, 350, 50d);
    verify(orders, never()).place(eq(broker), eq(stock), anyBoolean(), anyLong(), anyDouble());
    assertThat(j.getCallOrderId()).isEqualTo("1000");
    assertThat(j.getStockOrderId()).isNull();
  }

  @Test
  void sameDayBseStockCannotTriggerAnNseExitOrEvenTheCallBuyback() {
    when(holdings.load(broker)).thenReturn(List.of(
        new CoveredCallHoldings.Holding("POLICYBZR", 18, 350, 1178d, 332, null, 322)));
    var review = service.review("call", null);
    assertThat(review.get("canConfirm")).isEqualTo(false);
    assertThat(review.get("stockExitReason").toString()).contains("Same-day BSE");
    var l = limits("1111111111111111", 1185d);
    assertThatThrownBy(() -> service.confirm("call", l)).hasMessageContaining("NSE-sellable");
    verify(orders, never()).place(any(), any(), anyBoolean(), anyLong(), anyDouble());
    assertThat(saved).isEmpty();
  }

  @Test
  void partialCallAndCancelledBuybackNeverSellShares() {
    var j = start();
    when(orders.read(broker, option, true, 350, 50d, "1000", LocalDate.of(2026, 12, 2)))
        .thenReturn(fill("PARTIALLYEXECUTED", 100, 49.5));
    service.advance(j.getId());
    assertThat(j.getCallFilled()).isEqualTo(100);
    assertThat(j.getState()).isEqualTo("CALL_PENDING");
    when(orders.read(broker, option, true, 350, 50d, "1000", LocalDate.of(2026, 12, 2)))
        .thenReturn(fill("CANCELLED", 100, 49.5));
    service.advance(j.getId());
    service.tick();
    assertThat(j.getState()).isEqualTo("NEEDS_REVIEW");
    assertThat(j.getStockFilled()).isZero();
    verify(orders, never()).place(eq(broker), eq(stock), anyBoolean(), anyLong(), anyDouble());
  }

  @Test
  void stockCanStartOnlyAfterFullCallAndPartialStockRemainsClearlyOpen() {
    var j = start();
    closeCall(j);
    assertThat(call.getStatus()).isEqualTo(TriggeredTradeStatus.EXITED_SUCCESS);
    assertThat(j.getState()).isEqualTo("STOCK_PENDING");
    verify(orders).place(broker, stock, false, 350, 1185d);
    when(orders.read(broker, stock, false, 350, 1185d, "2000", LocalDate.of(2026, 12, 2)))
        .thenReturn(fill("PARTIALLYEXECUTED", 100, 1185.2));
    service.advance(j.getId());
    var view = service.list(2L).getFirst();
    assertThat(view.get("stockRemaining")).isEqualTo(250L);
    assertThat(view.get("actualCombinedGrossPnl")).isNull();
    assertThat(view.get("realizedGrossPnl")).isEqualTo(new java.math.BigDecimal("3112.50"));
    assertThat(p.isCloseStockPending()).isTrue();
    when(orders.read(broker, stock, false, 350, 1185d, "2000", LocalDate.of(2026, 12, 2)))
        .thenReturn(fill("FULLYEXECUTED", 350, 1185.2));
    service.advance(j.getId());
    assertThat(j.getState()).isEqualTo("CLOSED");
    assertThat(p.isReleased()).isTrue();
    assertThat(p.isCloseStockPending()).isFalse();
    assertThat(stockTrade.getStatus()).isEqualTo(TriggeredTradeStatus.EXITED_SUCCESS);
    assertThat(service.list(2L).getFirst().get("actualCombinedGrossPnl"))
        .isEqualTo(new java.math.BigDecimal("4637.50"));
  }

  @Test
  void duplicateConfirmAndRestartNeverPlaceAnotherCall() {
    var l = limits("1111111111111111", 1185d);
    service.confirm("call", l);
    var j = saved.values().iterator().next();
    service.confirm("call", l);
    when(orders.read(broker, option, true, 350, 50d, "1000", LocalDate.of(2026, 12, 2)))
        .thenReturn(fill("PENDING", 0, 0));
    service.tick();
    service.tick();
    verify(orders, times(1)).place(broker, option, true, 350, 50d);
    assertThat(j.getCallFilled()).isZero();
  }

  @Test
  void lostAcknowledgementAndInterruptedClaimNeverReplay() {
    when(orders.place(broker, option, true, 350, 50d))
        .thenThrow(new IllegalStateException("lost acknowledgement"));
    var j = start();
    assertThat(j.getState()).isEqualTo("NEEDS_REVIEW");
    service.tick();
    service.tick();
    verify(orders, times(1)).place(broker, option, true, 350, 50d);
    assertThat(j.getCallClaimedAt()).isNotNull();
  }

  @Test
  void marketClosingBetweenLegsLeavesStockOpenAndFreshNextDayApprovalCanResume() {
    var j = start();
    time("2026-12-02T15:16:00");
    closeCall(j);
    assertThat(j.getState()).isEqualTo("STOCK_REVIEW_REQUIRED");
    assertThat(j.getStockClaimedAt()).isNull();
    verify(orders, never()).place(eq(broker), eq(stock), anyBoolean(), anyLong(), anyDouble());
    time("2026-12-03T10:00:00");
    when(orders.place(broker, stock, false, 350, 1186d)).thenReturn("2001");
    service.confirm("call", limits("2222222222222222", 1186d));
    verify(orders, times(1)).place(broker, option, true, 350, 50d);
    verify(orders).place(broker, stock, false, 350, 1186d);
    assertThat(j.getCallLimit()).isEqualTo(50d);
    assertThat(j.getCallFillPrice()).isEqualTo(49.5);
  }

  @Test
  void pausedFollowupStillObservesCallFillButNeverSellsStock() {
    var j = start();
    service.pause("call");
    closeCall(j);
    assertThat(j.getState()).isEqualTo("PAUSED");
    assertThat(call.getStatus()).isEqualTo(TriggeredTradeStatus.EXITED_SUCCESS);
    assertThat(p.isReleased()).isTrue();
    verify(orders, never()).place(eq(broker), eq(stock), anyBoolean(), anyLong(), anyDouble());
  }

  @Test
  void alreadyClosedCallIsNotBoughtAgainAndOnlyAllocatedSharesAreSold() {
    call.setStatus(TriggeredTradeStatus.EXITED_SUCCESS);
    call.setExitOrderId("777");
    call.setExitPrice(63.55);
    p.setReleased(true);
    when(orders.callNet(broker, option)).thenReturn(0L);
    var j = start();
    assertThat(j.getCallFilled()).isEqualTo(350);
    verify(orders, never()).place(eq(broker), eq(option), anyBoolean(), anyLong(), anyDouble());
    verify(orders).place(broker, stock, false, 350, 1185d);
  }

  @Test
  void staleReviewWrongOwnerInvalidTickAndMarketClosedCannotCreateOrders() {
    var l = limits("1111111111111111", 1185d);
    call.setActualEntryPrice(56.7);
    assertThatThrownBy(() -> service.confirm("call", l)).hasMessageContaining("changed");
    call.setActualEntryPrice(56.65);
    assertThatThrownBy(
            () ->
                service.review(
                    "call", new CoveredCallCloseService.Limits(50.01, 1185d, null, null)))
        .hasMessageContaining("tick");
    time("2026-12-02T15:16:00");
    assertThatThrownBy(() -> start()).hasMessageContaining("session");
    assertThat(saved).isEmpty();
    verifyNoInteractions(orders);
    when(accounts.account(2L))
        .thenThrow(new org.springframework.security.access.AccessDeniedException("other account"));
    assertThatThrownBy(() -> service.review("call", null))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
  }

  @Test
  void lostCoverageBeforeSecondLegStopsStockSale() {
    var j = start();
    when(holdings.load(broker)).thenReturn(List.of());
    closeCall(j);
    assertThat(j.getState()).isEqualTo("STOCK_REVIEW_REQUIRED");
    verify(orders, never()).place(eq(broker), eq(stock), anyBoolean(), anyLong(), anyDouble());
  }

  @Test
  void stockRejectedOrPartialTerminalNeverReportsBothClosed() {
    var j = start();
    closeCall(j);
    when(orders.read(broker, stock, false, 350, 1185d, "2000", LocalDate.of(2026, 12, 2)))
        .thenReturn(fill("REJECTED", 0, 0));
    service.advance(j.getId());
    assertThat(j.getState()).isEqualTo("NEEDS_REVIEW");
    assertThat(service.list(2L).getFirst().get("stockRemaining")).isEqualTo(350L);
    assertThat(service.list(2L).getFirst().get("actualCombinedGrossPnl")).isNull();
    assertThat(p.isCloseStockPending()).isTrue();
  }

  @Test
  void knownNoOrderAtWindowBoundaryAllowsFreshReviewWithoutDuplicateCall() {
    var j = start();
    when(orders.place(broker, stock, false, 350, 1185d))
        .thenThrow(new CoveredCallCloseOrders.NotSent("session closed"));
    closeCall(j);
    assertThat(j.getState()).isEqualTo("STOCK_REVIEW_REQUIRED");
    assertThat(j.getStockClaimedAt()).isNull();
    assertThat(stockTrade.getStatus()).isEqualTo(TriggeredTradeStatus.EXECUTED);
  }

  @Test
  void missingCostWithholdsCombinedProfitInsteadOfInventingIt() {
    p.setStockCost(null);
    assertThat(
            service
                .review("call", new CoveredCallCloseService.Limits(50d, 1185d, null, null))
                .get("combinedAtLimits"))
        .isNull();
  }

  @Test
  void pauseDuringSlowAcknowledgementCannotBeOverwrittenByAcceptance() {
    when(orders.place(broker, option, true, 350, 50d))
        .thenAnswer(
            i -> {
              service.pause("call");
              return "1000";
            });
    var j = start();
    assertThat(j.getState()).isEqualTo("PAUSED");
    assertThat(j.getCallOrderId()).isEqualTo("1000");
    closeCall(j);
    assertThat(j.getState()).isEqualTo("PAUSED");
    verify(orders, never()).place(eq(broker), eq(stock), anyBoolean(), anyLong(), anyDouble());
  }

  @Test
  void brokerPositionLagWaitsWithoutSellingAndThenContinuesOnceFlat() {
    var j = start();
    when(orders.read(broker, option, true, 350, 50d, "1000", LocalDate.of(2026, 12, 2)))
        .thenReturn(fill("FULLYEXECUTED", 350, 49.5));
    service.advance(j.getId());
    assertThat(j.getState()).isEqualTo("READY_STOCK");
    assertThat(j.getStockClaimedAt()).isNull();
    verify(orders, never()).place(eq(broker), eq(stock), anyBoolean(), anyLong(), anyDouble());
    when(orders.callNet(broker, option)).thenReturn(0L);
    service.advance(j.getId());
    assertThat(j.getState()).isEqualTo("STOCK_PENDING");
    verify(orders, times(1)).place(broker, stock, false, 350, 1185d);
  }

  @Test
  void abandonedDurableClaimOnRestartNeverSendsAnotherOrder() {
    var j = new CoveredCallCloseJob();
    j.setId("interrupted");
    j.setPositionId("call");
    j.setBrokerId(2L);
    j.setState("CALL_CLAIMED");
    j.setCallClaimedAt(Instant.parse("2026-12-02T04:28:00Z"));
    saved.put(j.getId(), j);
    service.tick();
    assertThat(j.getState()).isEqualTo("NEEDS_REVIEW");
    service.tick();
    verifyNoInteractions(orders);
  }

  @Test
  void unrecordedManualCloseInAnotherAllocationCannotCauseAnExtraBuyback() {
    var other = new CoveredCallPosition();
    other.setId("other");
    other.setKind("SELL_CALL");
    other.setSymbol("POLICYBZR");
    other.setCallCode(22);
    other.setUnits(350);
    other.setUserId(1L);
    other.setBrokerId(2L);
    when(positions.findByBrokerIdOrderByCreatedAtDesc(2L)).thenReturn(List.of(p, buy, other));
    when(trades.findBySourceAndAppUserIdAndBrokerCredentialsId("covered-call:other", 1L, 2L))
        .thenReturn(
            List.of(
                TriggeredTradeSetupEntity.builder()
                    .id(300L)
                    .appUserId(1L)
                    .brokerCredentialsId(2L)
                    .scripCode(22)
                    .status(TriggeredTradeStatus.EXECUTED)
                    .quantity(350L)
                    .build()));
    when(holdings.load(broker))
        .thenReturn(List.of(new CoveredCallHoldings.Holding("POLICYBZR", 0, 700, 1179.1, 700)));
    assertThatThrownBy(() -> start()).hasMessageContaining("Broker no longer");
    verify(orders, never()).place(any(), any(), anyBoolean(), anyLong(), anyDouble());
  }

  @Test
  void oneAcquisitionRecordCannotBeLinkedToTwoInventoryExits() {
    var prior = new CoveredCallCloseJob();
    prior.setId("prior");
    prior.setPositionId("prior-position");
    prior.setBrokerId(2L);
    prior.setStockTradeId(200L);
    prior.setState("CLOSED");
    saved.put(prior.getId(), prior);
    service.confirm("call", limits("1111111111111111", 1185d));
    assertThat(jobs.findByPositionId("call").orElseThrow().getStockTradeId()).isNull();
  }

  @Test
  void evenAnInvalidAdapterFillCannotUnlockStockOrSellExcessQuantity() {
    var j = start();
    when(orders.read(broker, option, true, 350, 50d, "1000", LocalDate.of(2026, 12, 2)))
        .thenReturn(fill("FULLYEXECUTED", 351, 49.5));
    service.tick();
    assertThat(j.getState()).isEqualTo("NEEDS_REVIEW");
    assertThat(j.getCallFilled()).isZero();
    verify(orders, never()).place(eq(broker), eq(stock), anyBoolean(), anyLong(), anyDouble());
  }
}
