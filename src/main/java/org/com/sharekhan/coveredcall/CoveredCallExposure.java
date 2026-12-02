package org.com.sharekhan.coveredcall;

import static org.springframework.http.HttpStatus.CONFLICT;

import java.util.*;
import lombok.RequiredArgsConstructor;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.repository.*;
import org.json.*;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** External same-stock sells must be reconciled before allocating shares to a new call. */
@Service
@RequiredArgsConstructor
public class CoveredCallExposure {
  private final CoveredCallHoldings holdings;
  private final CoveredCallRepository positions;
  private final TriggerTradeRequestRepository requests;
  private final TriggeredTradeSetupRepository trades;
  private final ScriptMasterRepository scripts;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  private CoveredCallCloseRepository closes;

  public void verify(BrokerCredentialsEntity broker, String symbol) {
    Set<String> ownOrders = new HashSet<>();
    Map<Integer, Long> ownShorts = new HashMap<>();
    for (var p : positions.findByBrokerIdOrderByCreatedAtDesc(broker.getId())) {
      if (!p.getSymbol().equals(symbol)) continue;
      for (var request : requests.findBySource(CoveredCallRules.PREFIX + p.getId()))
        for (var trade : trades.findByTriggerRequestId(request.getId())) {
          if (trade.getOrderId() != null) ownOrders.add(trade.getOrderId());
          if ("SELL_CALL".equals(p.getKind())
              && Set.of(
                      TriggeredTradeStatus.EXECUTED,
                      TriggeredTradeStatus.EXIT_ORDER_PLACED,
                      TriggeredTradeStatus.TARGET_ORDER_PLACED,
                      TriggeredTradeStatus.EXIT_TRIGGERED)
                  .contains(trade.getStatus())
              && trade.getActualEntryPrice() != null
              && trade.getQuantity() != null)
            ownShorts.merge(trade.getScripCode(), trade.getQuantity(), Long::sum);
        }
    }
    if (closes != null)
      for (var j : closes.findByBrokerId(broker.getId())) {
        var p = positions.findById(j.getPositionId()).orElseThrow();
        if (symbol.equals(p.getSymbol()) && j.getStockOrderId() != null)
          ownOrders.add(j.getStockOrderId());
      }
    var snapshot = holdings.exposure(broker);
    verify(snapshot, broker.getCustomerId(), symbol, ownOrders, ownShorts);
  }

  void verify(
      CoveredCallHoldings.Exposure snapshot,
      Long customer,
      String symbol,
      Set<String> ownOrders,
      Map<Integer, Long> ownShorts) {
    try {
      var ps = rows(snapshot.positions());
      Set<Integer> seen = new HashSet<>();
      for (int i = 0; i < ps.length(); i++) {
        var row = ps.getJSONObject(i);
        identity(row, customer);
        String display = row.getString("tradingSymbol").trim();
        if (!symbol.equalsIgnoreCase(display)) {
          if (!display.toUpperCase(Locale.ROOT).startsWith(symbol.toUpperCase(Locale.ROOT) + " "))
            continue;
          var identity =
              scripts.findById(row.getInt("scripCode")).orElseThrow(CoveredCallExposure::conflict);
          if (!symbol.equalsIgnoreCase(identity.getTradingSymbol())) throw conflict();
        }
        String exchange = row.getString("exchange").toUpperCase(Locale.ROOT);
        long net = new java.math.BigDecimal(row.get("netQty").toString()).longValueExact();
        if (net >= 0) continue;
        int code = row.getInt("scripCode");
        if (!seen.add(code)) throw conflict();
        var script = scripts.findById(code).orElseThrow(CoveredCallExposure::conflict);
        if (Set.of("NC", "NSE").contains(exchange)) throw conflict();
        if (Set.of("NF", "NFO").contains(exchange)
            && "CE".equals(script.getOptionType())
            && -net > ownShorts.getOrDefault(code, 0L)) throw conflict();
      }
      var os = rows(snapshot.orders());
      for (int i = 0; i < os.length(); i++) {
        var row = os.getJSONObject(i);
        identity(row, customer);
        String display = row.getString("tradingSymbol").trim();
        if ((!symbol.equalsIgnoreCase(display)
                && !display
                    .toUpperCase(Locale.ROOT)
                    .startsWith(symbol.toUpperCase(Locale.ROOT) + " "))
            || !"S".equalsIgnoreCase(row.getString("buySell"))) continue;
        if (ownOrders.contains(row.getString("orderId"))) continue;
        long filled = row.getLong("execQty");
        String status =
            row.getString("orderStatus").replaceAll("[^A-Za-z]", "").toUpperCase(Locale.ROOT);
        if (filled > 0 || !Set.of("CANCELLED", "CANCELED", "REJECTED", "EXPIRED").contains(status))
          throw conflict();
      }
    } catch (ResponseStatusException ex) {
      throw ex;
    } catch (Exception ex) {
      throw new ResponseStatusException(
          CONFLICT, "Broker exposure format could not be verified; call sale blocked");
    }
  }

  private static JSONArray rows(JSONObject value) {
    return CoveredCallHoldings.rows(value);
  }

  private static void identity(JSONObject row, Long customer) {
    if (row.getLong("customerId") != customer) throw conflict();
  }

  private static ResponseStatusException conflict() {
    return new ResponseStatusException(
        CONFLICT,
        "Existing same-stock sell exposure needs reconciliation before another covered call can be"
            + " sold");
  }
}
