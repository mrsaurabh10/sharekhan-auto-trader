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
  void unencumberedSettledAndBrokerAvailableReceivablesCount() {
    var h = CoveredCallHoldings.parse(response(row()), 123L).getFirst();
    assertThat(h.eligible()).isEqualTo(850);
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
        .isEqualTo(450);
  }

  JSONObject delivery() {
    return new JSONObject()
        .put("customerId", 123)
        .put("exchange", "NC")
        .put("productType", "INVESTMENT")
        .put("tradingSymbol", "POLICYBZR")
        .put("scripCode", 0)
        .put("buyQty", 350)
        .put("sellQty", 0)
        .put("netQty", 350)
        .put("openQty", 0)
        .put("dpQty", 0)
        .put("intradayQty", 0)
        .put("bracketedQty", 0);
  }

  JSONObject fill() {
    return new JSONObject()
        .put("customerId", 123)
        .put("exchange", "NC")
        .put("productType", "INVESTMENT")
        .put("tradingSymbol", "POLICYBZR")
        .put("scripCode", 6656)
        .put("orderId", "301559557")
        .put("buySell", "B")
        .put("execQty", 350)
        .put("orderQty", 350)
        .put("execPrice", "1179.10")
        .put("orderDateTime", "2026-12-02 14:24:40");
  }

  java.util.List<CoveredCallHoldings.Holding> merge(JSONObject hs, JSONObject ps, JSONObject os) {
    return CoveredCallHoldings.mergeDelivery(
        hs, ps, os, 123L, symbol -> 6656, java.time.LocalDate.of(2026, 12, 2));
  }

  @Test
  void aggregatedCashPositionCountsExactBseFillsForCoverageButNotForNseExit() {
    var base = row().put("dp", 18).put("aval", 18).put("receivable", 0)
        .put("pledge", 0).put("dpmarginQty", 0).put("holdPrice", 1180);
    var pos = delivery().put("buyQty", 332).put("netQty", 332);
    var nse = fill().put("execQty", 10).put("orderQty", 10).put("execPrice", 1176.5);
    var bse = fill().put("orderId", "302163506").put("exchange", "BC")
        .put("scripCode", 543390).put("execQty", 322).put("orderQty", 322).put("execPrice", 1178);
    var h = CoveredCallHoldings.mergeDelivery(response(base), response(pos), response(nse, bse),
        123L, (exchange, symbol) -> "NC".equals(exchange) ? 6656 : 543390,
        java.time.LocalDate.of(2026, 12, 2)).getFirst();
    assertThat(h.eligible()).isEqualTo(350);
    assertThat(h.otherExchangePositions()).isEqualTo(322);
    assertThat(h.nseExitEligible()).isEqualTo(28);
    assertThat(h.averagePrice()).isCloseTo((18 * 1180d + 10 * 1176.5 + 322 * 1178d) / 350,
        within(0.000001));
    var settled = CoveredCallHoldings.mergeDelivery(
        response(base.put("dp", 350).put("aval", 350)), response(), response(), 123L,
        (exchange, symbol) -> "NC".equals(exchange) ? 6656 : 543390,
        java.time.LocalDate.of(2026, 12, 3)).getFirst();
    assertThat(settled.nseExitEligible()).isEqualTo(350);
  }

  @Test
  void crossExchangeCoverageRequiresExactMasterAndAggregatePositionProof() {
    var pos = delivery();
    var bse = fill().put("exchange", "BC").put("scripCode", 543390);
    assertThatThrownBy(() -> CoveredCallHoldings.mergeDelivery(response(), response(pos),
        response(bse), 123L, (exchange, symbol) -> 6656,
        java.time.LocalDate.of(2026, 12, 2))).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> CoveredCallHoldings.mergeDelivery(response(),
        response(pos.put("scripCode", 6656)), response(bse), 123L,
        (exchange, symbol) -> "NC".equals(exchange) ? 6656 : 543390,
        java.time.LocalDate.of(2026, 12, 2))).isInstanceOf(RuntimeException.class);
  }

  @Test
  void verifiedDeliveryFillCountsEvenBeforeItAppearsInHoldings() {
    var h = merge(response(), response(delivery()), response(fill())).getFirst();
    assertThat(h.settled()).isZero();
    assertThat(h.deliveryPositions()).isEqualTo(350);
    assertThat(h.eligible()).isEqualTo(350);
    assertThat(h.averagePrice()).isEqualTo(1179.1);
  }

  @Test
  void carryForwardAndReceivableAreNotAddedToTodaysBuysAgain() {
    var base =
        row()
            .put("dp", 350)
            .put("aval", 700)
            .put("pledge", 0)
            .put("dpmarginQty", 0)
            .put("marginQty", 0)
            .put("receivable", 350)
            .put("holdPrice", 1000);
    var pos = delivery().put("openQty", 350).put("dpQty", 350).put("netQty", 700);
    var h = merge(response(base), response(pos), response(fill())).getFirst();
    assertThat(h.eligible()).isEqualTo(700);
    assertThat(h.deliveryPositions()).isEqualTo(350);
    var nextDay =
        delivery().put("buyQty", 0).put("netQty", 350).put("openQty", 350).put("dpQty", 350);
    assertThat(merge(response(base), response(nextDay), response()).getFirst().eligible())
        .isEqualTo(700);
  }

  @Test
  void intradayFinancedAndUnfilledPurchasesDoNotProvideDeliveryCoverage() {
    for (String product : java.util.List.of("BIGTRADE", "BIGTRADEPLUS", "EMF"))
      assertThat(
              merge(response(), response(delivery().put("productType", product)), response(fill())))
          .isEmpty();
    assertThatThrownBy(
            () -> merge(response(), response(delivery()), response(fill().put("execQty", 0))))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () -> merge(response(), response(delivery().put("intradayQty", 350)), response(fill())))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void mismatchedStaleDuplicateOrWrongAccountFillsNeverIncreaseCoverage() {
    for (var f :
        java.util.List.of(
            fill().put("scripCode", 99),
            fill().put("customerId", 999),
            fill().put("orderDateTime", "2026-12-01 14:24:40"),
            fill().put("execQty", 349)))
      assertThatThrownBy(() -> merge(response(), response(delivery()), response(f)))
          .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> merge(response(), response(delivery()), response(fill(), fill())))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> merge(response(), response(delivery(), delivery()), response(fill())))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () -> merge(response(), response(delivery().put("customerId", 999)), response(fill())))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () -> merge(response(), response(delivery().put("netQty", 700)), response(fill())))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void onlyConfirmedPartialFillQuantityCanBeAllocated() {
    var p = delivery().put("buyQty", 100).put("netQty", 100);
    var f = fill().put("execQty", 100);
    assertThat(merge(response(), response(p), response(f)).getFirst().eligible()).isEqualTo(100);
  }

  @Test
  void closingAnOpeningShortCannotCountTheWholeBuyAsOwnedShares() {
    var p = delivery().put("buyQty", 450).put("openQty", -100);
    var f = fill().put("orderQty", 450).put("execQty", 450);
    assertThat(merge(response(), response(p), response(f)).getFirst().eligible()).isEqualTo(350);
  }

  @Test
  void disabledHoldingCannotBeMadeEligibleThroughDeliveryPosition() {
    assertThat(
            merge(
                    response(row().put("tradingAllowed", "N")),
                    response(delivery()),
                    response(fill()))
                .getFirst()
                .eligible())
        .isZero();
  }

  @Test
  void brokerAvailableReceivablesCoverWithoutBeingReportedAsSettled() {
    var pending =
        row()
            .put("dp", 0)
            .put("aval", 350)
            .put("pledge", 0)
            .put("dpmarginQty", 0)
            .put("receivable", 350)
            .put("pool", 0)
            .put("invstQty", 0);
    var h = CoveredCallHoldings.parse(response(pending), 123L).getFirst();
    assertThat(h.settled()).isZero();
    assertThat(h.eligible()).isEqualTo(350);
    assertThat(h.settlement().receivable()).isEqualTo(350);
    assertThat(h.settlement().brokerAvailable()).isEqualTo(350);
    assertThat(h.settlement().pool()).isZero();
    var nextDay = delivery().put("buyQty", 0).put("netQty", 350).put("openQty", 350);
    var merged = merge(response(pending), response(nextDay), response()).getFirst();
    assertThat(merged.eligible()).isEqualTo(350);
    assertThat(merged.settlement()).isEqualTo(h.settlement());
  }

  @Test
  void deliveryMergePreservesBrokerBreakdownWithoutAddingReceivablesTwice() {
    var base =
        row()
            .put("dp", 0)
            .put("aval", 350)
            .put("pledge", 0)
            .put("dpmarginQty", 0)
            .put("receivable", 350)
            .put("pool", 0)
            .put("invstQty", 350);
    var h = merge(response(base), response(delivery()), response(fill())).getFirst();
    assertThat(h.eligible()).isEqualTo(350);
    assertThat(h.deliveryPositions()).isEqualTo(350);
    assertThat(h.settlement().receivable()).isEqualTo(350);
    assertThat(h.settlement().investment()).isEqualTo(350);
  }

  @Test
  void receivableCoverageIsCappedAndPoolFinancingAndPledgesDoNotCount() {
    var base =
        row()
            .put("dp", 0)
            .put("aval", 100)
            .put("receivable", 350)
            .put("pool", 350)
            .put("pledge", 0)
            .put("dpmarginQty", 0)
            .put("marginQty", 0);
    assertThat(CoveredCallHoldings.parse(response(base), 123L).getFirst().eligible())
        .isEqualTo(100);
    assertThat(
            CoveredCallHoldings.parse(
                    response(new JSONObject(base.toString()).put("aval", 350).put("receivable", 0)),
                    123L)
                .getFirst()
                .eligible())
        .isZero();
    for (String restriction : java.util.List.of("pledge", "dpmarginQty", "marginQty", "emfaval")) {
      var blocked = new JSONObject(base.toString()).put("aval", 350).put(restriction, 350);
      assertThat(CoveredCallHoldings.parse(response(blocked), 123L).getFirst().eligible()).isZero();
    }
    assertThat(
            CoveredCallHoldings.parse(
                    response(new JSONObject(base.toString()).put("tradingAllowed", "N")), 123L)
                .getFirst()
                .eligible())
        .isZero();
  }

  @Test
  void additionalConfirmedBuysCountWhenBrokerQuantitySeparatelyReportsThem() {
    var base =
        row()
            .put("dp", 0)
            .put("aval", 700)
            .put("receivable", 350)
            .put("pledge", 0)
            .put("dpmarginQty", 0)
            .put("pool", 0);
    var p = delivery().put("openQty", 350).put("netQty", 700);
    assertThat(merge(response(base), response(p), response(fill())).getFirst().eligible())
        .isEqualTo(700);
    // Without a separate broker quantity, pending holdings may overlap today's position.
    base.put("aval", 350);
    assertThat(merge(response(base), response(p), response(fill())).getFirst().eligible())
        .isEqualTo(350);
    base.put("dp", 700).put("receivable", 0).put("aval", 700);
    assertThat(merge(response(base), response(delivery()), response(fill())).getFirst().eligible())
        .isEqualTo(1050);
  }

  @Test
  void overlappingDayPositionCannotBypassReceivableAvailabilityOrFinancing() {
    var base =
        row()
            .put("dp", 0)
            .put("aval", 100)
            .put("receivable", 350)
            .put("pool", 0)
            .put("pledge", 0)
            .put("dpmarginQty", 0)
            .put("marginQty", 0);
    assertThat(merge(response(base), response(delivery()), response(fill())).getFirst().eligible())
        .isEqualTo(100);
    base.put("aval", 350).put("emfaval", 350);
    assertThat(merge(response(base), response(delivery()), response(fill())).getFirst().eligible())
        .isZero();
    base.put("emfaval", 0).put("receivable", 0).put("dp", 350);
    var carry = delivery().put("buyQty", 0).put("openQty", 350);
    assertThat(merge(response(base), response(carry), response()).getFirst().eligible())
        .isEqualTo(350);
  }
}
