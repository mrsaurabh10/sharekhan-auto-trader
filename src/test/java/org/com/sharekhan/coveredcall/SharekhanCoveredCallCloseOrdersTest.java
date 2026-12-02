package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.*;
import java.util.*;
import org.com.sharekhan.auth.TokenStoreService;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.enums.Broker;
import org.com.sharekhan.util.CryptoService;
import org.json.*;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;

class SharekhanCoveredCallCloseOrdersTest {
  TokenStoreService tokens = mock(TokenStoreService.class);
  CryptoService crypto = mock(CryptoService.class);
  CoveredCallHoldings holdings = mock(CoveredCallHoldings.class);
  com.sharekhan.SharekhanConnect sdk = mock(com.sharekhan.SharekhanConnect.class);
  SharekhanCoveredCallCloseOrders orders =
      spy(new SharekhanCoveredCallCloseOrders(tokens, crypto, holdings));
  BrokerCredentialsEntity account =
      BrokerCredentialsEntity.builder()
          .id(2L)
          .appUserId(1L)
          .customerId(123L)
          .brokerName("Sharekhan")
          .apiKey("key")
          .clientCode("client")
          .build();
  ScriptMasterEntity option =
      ScriptMasterEntity.builder()
          .scripCode(22)
          .exchange("NF")
          .instrumentType("OS")
          .tradingSymbol("POLICYBZR")
          .optionType("CE")
          .strikePrice(1200d)
          .expiry("29/12/2026")
          .tickSize(.05)
          .build();
  ScriptMasterEntity stock =
      ScriptMasterEntity.builder()
          .scripCode(11)
          .exchange("NC")
          .tradingSymbol("POLICYBZR")
          .tickSize(.05)
          .build();

  @BeforeEach
  void setup() {
    ReflectionTestUtils.setField(
        orders, "clock", Clock.fixed(Instant.parse("2026-12-02T04:30:00Z"), ZoneOffset.UTC));
  }

  JSONObject response(JSONObject... rows) {
    return new JSONObject().put("status", 200).put("data", new JSONArray(rows));
  }

  JSONObject call() {
    return new JSONObject()
        .put("customerId", 123)
        .put("orderId", "1000")
        .put("scripCode", 22)
        .put("exchange", "NF")
        .put("tradingSymbol", "POLICYBZR 29Dec2026 CE 1200")
        .put("productType", "INVESTMENT")
        .put("buySell", "B")
        .put("orderQty", 350)
        .put("execQty", 100)
        .put("orderPrice", "50.00")
        .put("execPrice", "49.50")
        .put("orderStatus", "Partially Executed")
        .put("orderDateTime", "2026-12-02 10:05:00");
  }

  @Test
  void sdkReceivesExactlyReviewedLimitsSideAndAllocatedQuantityWithoutAfterHours()
      throws Throwable {
    doReturn(sdk).when(orders).client(account);
    when(crypto.decrypt("client")).thenReturn("CLIENT");
    when(sdk.placeOrder(any()))
        .thenReturn(
            new JSONObject()
                .put("status", 200)
                .put("data", new JSONObject().put("orderId", "1000")),
            new JSONObject()
                .put("status", 200)
                .put("data", new JSONObject().put("orderId", "2000")));
    assertThat(orders.place(account, option, true, 350, 50)).isEqualTo("1000");
    assertThat(orders.place(account, stock, false, 350, 1185)).isEqualTo("2000");
    var captured = org.mockito.ArgumentCaptor.forClass(com.sharekhan.model.OrderParams.class);
    verify(sdk, times(2)).placeOrder(captured.capture());
    var values = captured.getAllValues();
    assertThat(values).extracting(x -> x.transactionType).containsExactly("B", "S");
    assertThat(values).extracting(x -> x.price).containsExactly("50.0", "1185.0");
    assertThat(values)
        .allSatisfy(
            o -> {
              assertThat(o.quantity).isEqualTo(350L);
              assertThat(o.customerId).isEqualTo(123L);
              assertThat(o.orderType).isEqualTo("NORMAL");
              assertThat(o.productType).isEqualTo("INVESTMENT");
              assertThat(o.validity).isEqualTo("GFD");
              assertThat(o.afterHour).isEqualTo("N");
              assertThat(o.requestType).isEqualTo("NEW");
            });
    verifyNoInteractions(holdings);
  }

  @Test
  void lostAckIsOneSdkAttemptAndIsNeverInterpretedAsRejectionWithoutOrder() throws Throwable {
    doReturn(sdk).when(orders).client(account);
    when(sdk.placeOrder(any())).thenThrow(new RuntimeException("timeout"));
    assertThatThrownBy(() -> orders.place(account, option, true, 350, 50))
        .hasMessageContaining("review");
    verify(sdk, times(1)).placeOrder(any());
  }

  @Test
  void closedCashWindowNeverCallsSdkOrRefreshesLogin() {
    ReflectionTestUtils.setField(
        orders, "clock", Clock.fixed(Instant.parse("2026-12-02T09:45:00Z"), ZoneOffset.UTC));
    assertThatThrownBy(() -> orders.place(account, option, true, 350, 50))
        .isInstanceOf(CoveredCallCloseOrders.NotSent.class);
    verifyNoInteractions(sdk, tokens, crypto, holdings);
  }

  @Test
  void wrongScopedSessionCannotCreateClient() {
    when(tokens.getSavedTokenInfoForBrokerCredentials(Broker.SHAREKHAN, 2L))
        .thenReturn(new TokenStoreService.TokenInfo("secret", "key", 123L, 99L, 2L));
    assertThatThrownBy(() -> orders.client(account)).hasMessageContaining("session");
    verifyNoInteractions(crypto, sdk);
    verify(tokens, never()).getAccessToken(any(Broker.class));
  }

  @Test
  void exactPartialFillIsPreservedAndFullStatusRequiresFullQuantity() {
    var f = SharekhanCoveredCallCloseOrders.parse(call(), account, option, true, 350, 50);
    assertThat(f.filled()).isEqualTo(100);
    assertThat(f.price()).isEqualTo(49.5);
    assertThatThrownBy(
            () ->
                SharekhanCoveredCallCloseOrders.parse(
                    call().put("orderStatus", "Fully Executed"), account, option, true, 350, 50))
        .hasMessageContaining("Incomplete");
  }

  @Test
  void wrongAccountContractSideQuantityLimitOrFillPriceCannotCloseLeg() {
    for (var row :
        List.of(
            call().put("customerId", 999),
            call().put("scripCode", 99),
            call().put("tradingSymbol", "POLICYBZR 29Dec2026 CE 1240"),
            call().put("productType", "BIGTRADE"),
            call().put("buySell", "S"),
            call().put("orderQty", 700),
            call().put("orderPrice", "51"),
            call().put("execPrice", "50.05"),
            call().put("execQty", 351),
            call().put("execQty", "1.5")))
      assertThatThrownBy(
              () -> SharekhanCoveredCallCloseOrders.parse(row, account, option, true, 350, 50))
          .isInstanceOf(RuntimeException.class);
    var sell =
        call()
            .put("scripCode", 11)
            .put("exchange", "NC")
            .put("tradingSymbol", "POLICYBZR")
            .put("buySell", "S")
            .put("orderPrice", 1185)
            .put("execPrice", 1184.95);
    assertThatThrownBy(
            () -> SharekhanCoveredCallCloseOrders.parse(sell, account, stock, false, 350, 1185))
        .hasMessageContaining("violated");
  }

  @Test
  void missingDuplicateOrWrongDayOrderCannotBeAssumedFilled() {
    when(holdings.exposure(account))
        .thenReturn(new CoveredCallHoldings.Exposure(response(), response()));
    assertThat(
            orders.read(account, option, true, 350, 50, "1000", LocalDate.of(2026, 12, 2)).status())
        .isEqualTo("UNKNOWN");
    when(holdings.exposure(account))
        .thenReturn(new CoveredCallHoldings.Exposure(response(), response(call(), call())));
    assertThatThrownBy(
            () -> orders.read(account, option, true, 350, 50, "1000", LocalDate.of(2026, 12, 2)))
        .hasMessageContaining("Duplicate");
    when(holdings.exposure(account))
        .thenReturn(
            new CoveredCallHoldings.Exposure(
                response(), response(call().put("orderDateTime", "2026-12-01 10:05:00"))));
    assertThatThrownBy(
            () -> orders.read(account, option, true, 350, 50, "1000", LocalDate.of(2026, 12, 2)))
        .hasMessageContaining("date");
  }

  @Test
  void exactShortPositionIsDistinctFromAlreadyFlatCall() {
    var row = call().put("netQty", -350);
    when(holdings.exposure(account))
        .thenReturn(new CoveredCallHoldings.Exposure(response(row), response()));
    assertThat(orders.callNet(account, option)).isEqualTo(-350);
    row.put("netQty", 0);
    assertThat(orders.callNet(account, option)).isZero();
    row.put("tradingSymbol", "POLICYBZR 29Dec2026 CE 1240");
    assertThatThrownBy(() -> orders.callNet(account, option)).hasMessageContaining("display");
  }
}
