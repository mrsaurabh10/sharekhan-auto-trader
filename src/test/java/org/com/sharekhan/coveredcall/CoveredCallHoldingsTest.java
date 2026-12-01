package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;

import org.json.*;
import org.junit.jupiter.api.Test;

class CoveredCallHoldingsTest {
  JSONObject row() {
    return new JSONObject()
        .put("customerId", 123)
        .put("exchange", "NSE")
        .put("tradingSymbol", "POLICYBZR")
        .put("dp", "700")
        .put("aval", "1000")
        .put("pledge", "100")
        .put("dpmarginQty", 50)
        .put("marginQty", 0)
        .put("holdPrice", 1190)
        .put("tradingAllowed", "Y")
        .put("receivable", 300);
  }

  JSONObject response(JSONObject... rows) {
    return new JSONObject().put("status", 200).put("data", new JSONArray(rows));
  }

  @Test
  void onlySettledUnencumberedAvailableSharesCount() {
    var h = CoveredCallHoldings.parse(response(row()), 123L).getFirst();
    assertThat(h.eligible()).isEqualTo(550);
    assertThat(h.settled()).isEqualTo(700);
    assertThat(h.averagePrice()).isEqualTo(1190);
  }

  @Test
  void disabledStockCannotCover() {
    assertThat(
            CoveredCallHoldings.parse(response(row().put("tradingAllowed", "N")), 123L)
                .getFirst()
                .eligible())
        .isZero();
  }

  @Test
  void wrongCustomerFailsClosed() {
    assertThatThrownBy(
            () -> CoveredCallHoldings.parse(response(row().put("customerId", 999)), 123L))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void malformedQuantitiesNeverBecomeZeroHoldings() {
    var row = row();
    row.remove("dp");
    assertThatThrownBy(() -> CoveredCallHoldings.parse(response(row), 123L))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> CoveredCallHoldings.parse(response(row().put("dp", "1.5")), 123L))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void missingCostWithholdsPnlButPreservesCoverage() {
    assertThat(
            CoveredCallHoldings.parse(response(row().put("holdPrice", 0)), 123L)
                .getFirst()
                .averagePrice())
        .isNull();
  }

  @Test
  void duplicatesAndErrorResponsesAreNotEmptyAccounts() {
    assertThatThrownBy(() -> CoveredCallHoldings.parse(response(row(), row()), 123L))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> CoveredCallHoldings.parse(new JSONObject().put("status", 403), 123L))
        .isInstanceOf(RuntimeException.class);
    assertThat(CoveredCallHoldings.parse(response(), 123L)).isEmpty();
  }

  @Test
  void exactLiveEmptySentinelAllowsAnEmptyAccountButNotUnknownPayloads() {
    assertThat(
            CoveredCallHoldings.parse(
                new JSONObject().put("status", 200).put("data", "no_records"), 123L))
        .isEmpty();
    assertThatThrownBy(
            () ->
                CoveredCallHoldings.parse(
                    new JSONObject().put("status", 200).put("data", "unknown"), 123L))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () ->
                CoveredCallHoldings.parse(
                    new JSONObject().put("status", 403).put("data", "no_records"), 123L))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void financedSharesCannotCoverCalls() {
    assertThat(
            CoveredCallHoldings.parse(
                    response(row().put("dpemfnetQty", 400).put("emfaval", 400)), 123L)
                .getFirst()
                .eligible())
        .isEqualTo(150);
  }
}
