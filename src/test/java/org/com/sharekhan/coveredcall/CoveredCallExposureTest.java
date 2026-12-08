package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.*;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.repository.*;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.json.*;
import org.junit.jupiter.api.Test;

class CoveredCallExposureTest {
  org.com.sharekhan.repository.ScriptMasterRepository scripts =
      mock(org.com.sharekhan.repository.ScriptMasterRepository.class);
  CoveredCallExposure service = new CoveredCallExposure(null, null, null, scripts);

  @Test
  void permanentFillRecognizesOwnExposureAfterRequestCleanup() {
    var holdings = mock(CoveredCallHoldings.class);
    var positions = mock(CoveredCallRepository.class);
    var trades = mock(TriggeredTradeSetupRepository.class);
    var broker = BrokerCredentialsEntity.builder().id(2L).appUserId(1L).customerId(123L).build();
    var p = new CoveredCallPosition();
    p.setId("retained");
    p.setUserId(1L);
    p.setBrokerId(2L);
    p.setSymbol("POLICYBZR");
    p.setKind("SELL_CALL");
    when(positions.findByBrokerIdOrderByCreatedAtDesc(2L)).thenReturn(List.of(p));
    when(trades.findBySourceAndAppUserIdAndBrokerCredentialsId("covered-call:retained", 1L, 2L))
        .thenReturn(List.of(TriggeredTradeSetupEntity.builder().id(1L).orderId("EXT-1")
            .scripCode(22).quantity(350L).actualEntryPrice(53d)
            .status(TriggeredTradeStatus.EXECUTED).build()));
    when(scripts.findById(22)).thenReturn(Optional.of(
        ScriptMasterEntity.builder().scripCode(22).optionType("CE").build()));
    when(holdings.exposure(broker)).thenReturn(snapshot(response(new JSONObject()
        .put("customerId", 123).put("tradingSymbol", "POLICYBZR").put("exchange", "NF")
        .put("netQty", -350).put("scripCode", 22)), response(order())));
    var retained = new CoveredCallExposure(holdings, positions, trades, scripts);
    retained.verify(broker, "POLICYBZR");
    when(trades.findBySourceAndAppUserIdAndBrokerCredentialsId("covered-call:retained", 1L, 2L))
        .thenReturn(List.of());
    assertThatThrownBy(() -> retained.verify(broker, "POLICYBZR"))
        .hasMessageContaining("reconciliation");
  }

  JSONObject response(JSONObject... rows) {
    return new JSONObject().put("status", 200).put("data", new JSONArray(rows));
  }

  CoveredCallHoldings.Exposure snapshot(JSONObject positions, JSONObject orders) {
    return new CoveredCallHoldings.Exposure(positions, orders);
  }

  JSONObject order() {
    return new JSONObject()
        .put("customerId", 123)
        .put("tradingSymbol", "POLICYBZR")
        .put("buySell", "S")
        .put("orderId", "EXT-1")
        .put("execQty", 0)
        .put("orderStatus", "Pending");
  }

  @Test
  void emptyAccountPassesAndExternalWorkingSellBlocks() {
    service.verify(snapshot(response(), response()), 123L, "POLICYBZR", Set.of(), Map.of());
    assertThatThrownBy(
            () ->
                service.verify(
                    snapshot(response(), response(order())), 123L, "POLICYBZR", Set.of(), Map.of()))
        .hasMessageContaining("reconciliation");
  }

  @Test
  void confirmedOwnSellDoesNotDoubleCountButUnknownFillBlocks() {
    service.verify(
        snapshot(response(), response(order())), 123L, "POLICYBZR", Set.of("EXT-1"), Map.of());
    assertThatThrownBy(
            () ->
                service.verify(
                    snapshot(
                        response(),
                        response(order().put("execQty", 350).put("orderStatus", "Cancelled"))),
                    123L,
                    "POLICYBZR",
                    Set.of(),
                    Map.of()))
        .hasMessageContaining("reconciliation");
  }

  @Test
  void cancelledUnfilledExternalSellDoesNotReserve() {
    service.verify(
        snapshot(response(), response(order().put("orderStatus", "Cancelled"))),
        123L,
        "POLICYBZR",
        Set.of(),
        Map.of());
  }

  @Test
  void extraShortCallPositionBlocks() {
    var script =
        org.com.sharekhan.entity.ScriptMasterEntity.builder()
            .scripCode(22)
            .optionType("CE")
            .build();
    when(scripts.findById(22)).thenReturn(Optional.of(script));
    var position =
        new JSONObject()
            .put("customerId", 123)
            .put("tradingSymbol", "POLICYBZR")
            .put("exchange", "NF")
            .put("netQty", -700)
            .put("scripCode", 22);
    assertThatThrownBy(
            () ->
                service.verify(
                    snapshot(response(position), response()),
                    123L,
                    "POLICYBZR",
                    Set.of(),
                    Map.of(22, 350L)))
        .hasMessageContaining("reconciliation");
    position.put("netQty", -350);
    service.verify(
        snapshot(response(position), response()), 123L, "POLICYBZR", Set.of(), Map.of(22, 350L));
  }

  @Test
  void unrecognizedOrWrongAccountDataFailsClosed() {
    assertThatThrownBy(
            () ->
                service.verify(
                    snapshot(new JSONObject(), response()), 123L, "POLICYBZR", Set.of(), Map.of()))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () ->
                service.verify(
                    snapshot(response(), response(order().put("customerId", 999))),
                    123L,
                    "POLICYBZR",
                    Set.of(),
                    Map.of()))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void liveNoRecordsPositionsAndOrdersAreAnEmptyAccount() {
    var empty = new JSONObject().put("status", 200).put("data", "no_records");
    service.verify(snapshot(empty, empty), 123L, "POLICYBZR", Set.of(), Map.of());
  }

  @Test
  void fullSharekhanDisplaySymbolCannotHideAnExternalShortCall() {
    when(scripts.findById(22))
        .thenReturn(
            Optional.of(
                org.com.sharekhan.entity.ScriptMasterEntity.builder()
                    .scripCode(22)
                    .tradingSymbol("POLICYBZR")
                    .optionType("CE")
                    .build()));
    var p =
        new JSONObject()
            .put("customerId", 123)
            .put("tradingSymbol", "POLICYBZR 29Dec2026 CE 1200")
            .put("exchange", "NF")
            .put("netQty", -350)
            .put("scripCode", 22);
    assertThatThrownBy(
            () ->
                service.verify(
                    snapshot(response(p), response()), 123L, "POLICYBZR", Set.of(), Map.of()))
        .hasMessageContaining("reconciliation");
    service.verify(
        snapshot(response(p), response()), 123L, "POLICYBZR", Set.of(), Map.of(22, 350L));
  }
}
