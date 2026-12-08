package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import jakarta.persistence.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.onboarding.UserTradingAccess;
import org.com.sharekhan.repository.*;
import org.com.sharekhan.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.*;

@DataJpaTest
class CoveredCallClosePersistenceIntegrationTest {
  @Autowired CoveredCallRepository positions;
  @Autowired CoveredCallCloseRepository jobs;
  @Autowired BrokerCredentialsRepository brokers;
  @Autowired TriggerTradeRequestRepository requests;
  @Autowired TriggeredTradeSetupRepository trades;
  @Autowired ScriptMasterRepository scripts;
  @Autowired PlatformTransactionManager manager;
  @Autowired EntityManager em;

  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  void concurrentConfirmationCommitsOneDurableClaimBeforeOneBrokerSubmission() throws Exception {
    var tx = new TransactionTemplate(manager);
    String id = "integrated-" + UUID.randomUUID();
    var account =
        tx.execute(
            s -> {
              var b =
                  brokers.saveAndFlush(
                      BrokerCredentialsEntity.builder()
                          .brokerName("Sharekhan")
                          .active(true)
                          .appUserId(1L)
                          .customerId(123L)
                          .build());
              scripts.saveAndFlush(
                  ScriptMasterEntity.builder()
                      .scripCode(9911)
                      .exchange("NC")
                      .tradingSymbol("POLICYBZR")
                      .tickSize(.05)
                      .build());
              scripts.saveAndFlush(
                  ScriptMasterEntity.builder()
                      .scripCode(9922)
                      .exchange("NF")
                      .instrumentType("OS")
                      .tradingSymbol("POLICYBZR")
                      .optionType("CE")
                      .strikePrice(1200d)
                      .expiry("29/12/2026")
                      .tickSize(.05)
                      .lotSize(350)
                      .build());
              var p = new CoveredCallPosition();
              p.setId(id);
              p.setKind("SELL_CALL");
              p.setBrokerId(b.getId());
              p.setUserId(1L);
              p.setStockCode(9911);
              p.setCallCode(9922);
              p.setCallExpiry("29/12/2026");
              p.setCallStrike(1200d);
              p.setCallLotSize(350);
              p.setUnits(350);
              p.setSymbol("POLICYBZR");
              p.setStockCost(1179.1);
              positions.saveAndFlush(p);
              var r =
                  requests.saveAndFlush(
                      TriggerTradeRequestEntity.builder()
                          .appUserId(1L)
                          .brokerCredentialsId(b.getId())
                          .source("covered-call:" + id)
                          .symbol("POLICYBZR")
                          .status(TriggeredTradeStatus.EXECUTED)
                          .build());
              trades.saveAndFlush(
                  TriggeredTradeSetupEntity.builder()
                      .triggerRequestId(r.getId())
                      .appUserId(1L)
                      .brokerCredentialsId(b.getId())
                      .source("covered-call:" + id)
                      .symbol("POLICYBZR")
                      .quantity(350L)
                      .entryAction("SELL")
                      .intraday(false)
                      .exchange("NF")
                      .optionType("CE")
                      .scripCode(9922)
                      .expiry("29/12/2026")
                      .strikePrice(1200d)
                      .actualEntryPrice(56.65)
                      .orderId("9900")
                      .status(TriggeredTradeStatus.EXECUTED)
                      .build());
              requests.delete(r);
              requests.flush();
              return b;
            });
    assertThat(requests.findBySource("covered-call:" + id)).isEmpty();
    assertThat(trades.findBySourceAndAppUserIdAndBrokerCredentialsId(
        "covered-call:" + id, 1L, account.getId())).hasSize(1);
    assertThat(trades.findBySourceAndAppUserIdAndBrokerCredentialsId(
        "covered-call:" + id, 999L, account.getId())).isEmpty();
    assertThat(trades.findBySourceAndAppUserIdAndBrokerCredentialsId(
        "covered-call:" + id, 1L, -1L)).isEmpty();
    var access = mock(UserTradingAccess.class);
    var accounts = mock(CoveredCallService.class);
    when(accounts.account(account.getId())).thenReturn(account);
    var holdings = mock(CoveredCallHoldings.class);
    when(holdings.load(any()))
        .thenReturn(List.of(new CoveredCallHoldings.Holding("POLICYBZR", 0, 350, 1179.1, 350)));
    var broker = mock(CoveredCallCloseOrders.class);
    when(broker.callNet(any(), any())).thenReturn(-350L);
    when(broker.place(any(), any(), eq(true), eq(350L), eq(50d)))
        .thenAnswer(
            call -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              var persisted = jobs.findByPositionId(id).orElseThrow();
              assertThat(persisted.getCallClaimedAt()).isNotNull();
              assertThat(persisted.getState()).isEqualTo("CALL_CLAIMED");
              assertThat(positions.findById(id).orElseThrow().isCloseStockPending()).isTrue();
              return "991000";
            });
    var service =
        new CoveredCallCloseService(
            accounts,
            positions,
            jobs,
            brokers,
            trades,
            scripts,
            holdings,
            mock(CoveredCallExposure.class),
            mock(CoveredCallQuotes.class),
            broker,
            access,
            tx,
            mock(TradeAuditService.class));
    ReflectionTestUtils.setField(service, "em", em);
    ReflectionTestUtils.setField(
        service, "clock", Clock.fixed(Instant.parse("2026-12-02T04:30:00Z"), ZoneOffset.UTC));
    var preview = service.review(id, new CoveredCallCloseService.Limits(50d, 1185d, null, null));
    var l =
        new CoveredCallCloseService.Limits(
            50d, 1185d, "same-confirmation-123", (String) preview.get("fingerprint"));
    var workers = Executors.newFixedThreadPool(2);
    try {
      var a = workers.submit(() -> service.confirm(id, l));
      var b = workers.submit(() -> service.confirm(id, l));
      a.get(20, TimeUnit.SECONDS);
      b.get(20, TimeUnit.SECONDS);
      verify(broker, times(1)).place(any(), any(), eq(true), eq(350L), eq(50d));
      verify(broker, never()).place(any(), any(), eq(false), anyLong(), anyDouble());
      var job = jobs.findByPositionId(id).orElseThrow();
      assertThat(job.getState()).isEqualTo("CALL_PENDING");
      assertThat(job.getCallOrderId()).isEqualTo("991000");
      assertThat(job.getVersion()).isGreaterThan(0);
    } finally {
      workers.shutdownNow();
      tx.execute(
          s -> {
            jobs.findByPositionId(id).ifPresent(jobs::delete);
            var rs = requests.findBySource("covered-call:" + id);
            for (var r : rs) {
              trades.deleteAll(trades.findByTriggerRequestId(r.getId()));
              requests.delete(r);
            }
            positions.deleteById(id);
            scripts.deleteById(9911);
            scripts.deleteById(9922);
            brokers.deleteById(account.getId());
            return null;
          });
    }
  }
}
