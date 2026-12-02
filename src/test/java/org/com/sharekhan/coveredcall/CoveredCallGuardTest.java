package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.*;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.onboarding.UserTradingAccess;
import org.com.sharekhan.repository.*;
import org.junit.jupiter.api.*;

class CoveredCallGuardTest {
  CoveredCallRepository positions = mock(CoveredCallRepository.class);
  BrokerCredentialsRepository brokers = mock(BrokerCredentialsRepository.class);
  CoveredCallHoldings holdings = mock(CoveredCallHoldings.class);
  UserTradingAccess access = mock(UserTradingAccess.class);
  CoveredCallGuard guard =
      new CoveredCallGuard(positions, brokers, holdings, access, mock(CoveredCallExposure.class));
  CoveredCallPosition p;
  TriggeredTradeSetupEntity t;
  BrokerCredentialsEntity b;

  @BeforeEach
  void setup() {
    p = new CoveredCallPosition();
    p.setId("abc");
    p.setBrokerId(2L);
    p.setUserId(3L);
    p.setCallCode(22);
    p.setCallExpiry("29/12/2026");
    p.setCallStrike(1240d);
    p.setStockCode(11);
    p.setSymbol("POLICYBZR");
    p.setUnits(350);
    p.setLimitPrice(50d);
    p.setKind("SELL_CALL");
    t =
        TriggeredTradeSetupEntity.builder()
            .source("covered-call:abc")
            .brokerCredentialsId(2L)
            .appUserId(3L)
            .scripCode(22)
            .expiry("29/12/2026")
            .strikePrice(1240d)
            .optionType("CE")
            .exchange("NF")
            .symbol("POLICYBZR")
            .quantity(350L)
            .entryAction("SELL")
            .intraday(false)
            .entryPrice(50d)
            .build();
    b = BrokerCredentialsEntity.builder().id(2L).appUserId(3L).build();
    when(positions.findById("abc")).thenReturn(Optional.of(p));
    when(brokers.findById(2L)).thenReturn(Optional.of(b));
    when(positions.findByBrokerIdOrderByCreatedAtDesc(2L)).thenReturn(List.of(p));
    when(holdings.load(b))
        .thenReturn(List.of(new CoveredCallHoldings.Holding("POLICYBZR", 350, 350, 1000d)));
  }

  @Test
  void freshCoverageAllowsExactReservedOrder() {
    assertThat(guard.position(t)).isSameAs(p);
    verify(access).requireReady(3L, 2L);
  }

  @Test
  void externallyReducedHoldingsStopSubmission() {
    when(holdings.load(b))
        .thenReturn(List.of(new CoveredCallHoldings.Holding("POLICYBZR", 349, 349, 1000d)));
    assertThatThrownBy(() -> guard.position(t)).hasMessageContaining("no longer cover");
  }

  @Test
  void everyActiveReservationCounts() {
    var second = new CoveredCallPosition();
    second.setKind("SELL_CALL");
    second.setSymbol("POLICYBZR");
    second.setUnits(350);
    when(positions.findByBrokerIdOrderByCreatedAtDesc(2L)).thenReturn(List.of(p, second));
    assertThatThrownBy(() -> guard.position(t)).hasMessageContaining("no longer cover");
  }

  @Test
  void wrongOwnerContractQuantityAndReleasedReservationAreRejected() {
    t.setAppUserId(9L);
    assertThatThrownBy(() -> guard.position(t)).isInstanceOf(RuntimeException.class);
    t.setAppUserId(3L);
    t.setScripCode(23);
    assertThatThrownBy(() -> guard.position(t)).isInstanceOf(RuntimeException.class);
    t.setScripCode(22);
    t.setQuantity(700L);
    assertThatThrownBy(() -> guard.position(t)).isInstanceOf(RuntimeException.class);
    t.setQuantity(350L);
    p.setReleased(true);
    assertThatThrownBy(() -> guard.position(t)).isInstanceOf(RuntimeException.class);
  }

  @Test
  void verifiedDeliveryPositionsCanCoverButReducedPositionStopsFinalSale() {
    when(holdings.load(b))
        .thenReturn(List.of(new CoveredCallHoldings.Holding("POLICYBZR", 0, 350, 1179.1, 350)));
    assertThat(guard.position(t)).isSameAs(p);
    when(holdings.load(b))
        .thenReturn(List.of(new CoveredCallHoldings.Holding("POLICYBZR", 0, 349, 1179.1, 349)));
    assertThatThrownBy(() -> guard.position(t)).hasMessageContaining("no longer cover");
  }

  @Test
  void genericExitCannotCompeteWithCombinedExitOrSellAllocatedStock() {
    p.setCloseStockPending(true);
    assertThatThrownBy(() -> guard.exitAllowed(t)).hasMessageContaining("Combined exit");
    p.setCloseStockPending(false);
    p.setKind("BUY_STOCK");
    var reservation = new CoveredCallPosition();
    reservation.setKind("SELL_CALL");
    reservation.setSymbol("POLICYBZR");
    reservation.setUnits(350);
    when(positions.findByBrokerIdOrderByCreatedAtDesc(2L)).thenReturn(List.of(p, reservation));
    assertThatThrownBy(() -> guard.exitAllowed(t)).hasMessageContaining("allocated");
    when(positions.findByBrokerIdOrderByCreatedAtDesc(2L)).thenReturn(List.of(p));
    guard.exitAllowed(t);
  }
}
