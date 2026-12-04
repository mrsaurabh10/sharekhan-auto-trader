package org.com.sharekhan.coveredcall;

import static org.springframework.http.HttpStatus.*;

import java.util.*;
import lombok.RequiredArgsConstructor;
import org.com.sharekhan.auth.TokenStoreService;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.enums.Broker;
import org.com.sharekhan.util.CryptoService;
import org.com.sharekhan.util.SharekhanConsoleSilencer;
import org.json.*;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Holdings capability is account-scoped; missing or malformed data never implies zero holdings. */
@Service
@RequiredArgsConstructor
public class CoveredCallHoldings {
  private final TokenStoreService tokens;
  private final CryptoService crypto;
  private final org.com.sharekhan.repository.ScriptMasterRepository scripts;

  /** Broker-reported categories remain separate: they can overlap current-day positions. */
  public record Settlement(
      long receivable,
      long pool,
      long brokerAvailable,
      long investment,
      long encumbered,
      boolean tradingAllowed) {}

  public record Holding(
      String symbol,
      long settled,
      long eligible,
      Double averagePrice,
      long deliveryPositions,
      Settlement settlement,
      long otherExchangePositions) {
    public Holding(String symbol, long settled, long eligible, Double averagePrice,
        long deliveryPositions, Settlement settlement) {
      this(symbol, settled, eligible, averagePrice, deliveryPositions, settlement, 0);
    }

    public long nseExitEligible() {
      return Math.max(0, eligible - otherExchangePositions);
    }
    public Holding(String symbol, long settled, long eligible, Double averagePrice) {
      this(symbol, settled, eligible, averagePrice, 0, null);
    }

    public Holding(
        String symbol, long settled, long eligible, Double averagePrice, long deliveryPositions) {
      this(symbol, settled, eligible, averagePrice, deliveryPositions, null);
    }
  }

  public List<Holding> load(BrokerCredentialsEntity broker) {
    if (!"SHAREKHAN".equalsIgnoreCase(broker.getBrokerName()))
      throw new ResponseStatusException(
          BAD_REQUEST, "Verified holdings are currently available for Sharekhan accounts only");
    var token = tokens.getSavedTokenInfoForBrokerCredentials(Broker.SHAREKHAN, broker.getId());
    if (token == null
        || !Objects.equals(token.getAppUserId(), broker.getAppUserId())
        || !Objects.equals(token.getCustomerId(), broker.getCustomerId()))
      throw new ResponseStatusException(CONFLICT, "Connect this broker account to read holdings");
    try {
      String key = crypto.decrypt(broker.getApiKey());
      var client = createClient(key, token.getToken());
      return mergeDelivery(
          SharekhanConsoleSilencer.call(() -> client.getHolding(broker.getCustomerId())),
          SharekhanConsoleSilencer.call(() -> client.getPosition(broker.getCustomerId())),
          SharekhanConsoleSilencer.call(() -> client.getOrder(broker.getCustomerId())),
          broker.getCustomerId(),
          (exchange, symbol) -> {
            var matches =
                scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase(exchange, symbol).stream()
                    .filter(x -> x.getExpiry() == null || x.getExpiry().isBlank())
                    .toList();
            if (matches.size() != 1)
              throw new IllegalArgumentException("Ambiguous cash stock identity");
            return matches.getFirst().getScripCode();
          },
          java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")));
    } catch (ResponseStatusException ex) {
      throw ex;
    } catch (Exception ex) {
      throw new ResponseStatusException(
          BAD_GATEWAY, "Holdings could not be verified; refresh the broker connection and retry");
    }
  }

  protected com.sharekhan.SharekhanConnect createClient(String key, String token) {
    return SharekhanConsoleSilencer.createClient(null, key, token);
  }

  public List<Holding> settlementReport(BrokerCredentialsEntity broker) {
    var token = tokens.getSavedTokenInfoForBrokerCredentials(Broker.SHAREKHAN, broker.getId());
    if (token == null || !Objects.equals(token.getAppUserId(), broker.getAppUserId())
        || !Objects.equals(token.getCustomerId(), broker.getCustomerId()))
      throw new ResponseStatusException(CONFLICT, "Account session unavailable");
    try {
      var client = createClient(crypto.decrypt(broker.getApiKey()), token.getToken());
      return parse(SharekhanConsoleSilencer.call(() -> client.getHolding(broker.getCustomerId())),
          broker.getCustomerId());
    } catch (ResponseStatusException ex) {
      throw ex;
    } catch (Exception ex) {
      throw new ResponseStatusException(BAD_GATEWAY, "Broker settlement report unavailable");
    }
  }

  public record Exposure(JSONObject positions, JSONObject orders) {}

  public Exposure exposure(BrokerCredentialsEntity broker) {
    var token = tokens.getSavedTokenInfoForBrokerCredentials(Broker.SHAREKHAN, broker.getId());
    if (token == null
        || !Objects.equals(token.getAppUserId(), broker.getAppUserId())
        || !Objects.equals(token.getCustomerId(), broker.getCustomerId()))
      throw new ResponseStatusException(CONFLICT, "Account session unavailable");
    try {
      var client = createClient(crypto.decrypt(broker.getApiKey()), token.getToken());
      return new Exposure(
          SharekhanConsoleSilencer.call(() -> client.getPosition(broker.getCustomerId())),
          SharekhanConsoleSilencer.call(() -> client.getOrder(broker.getCustomerId())));
    } catch (Exception ex) {
      throw new ResponseStatusException(
          BAD_GATEWAY, "Existing positions and sell orders could not be verified");
    }
  }

  static List<Holding> parse(JSONObject response, Long customer) {
    JSONArray data = rows(response);
    Map<String, Holding> result = new LinkedHashMap<>();
    for (int i = 0; i < data.length(); i++) {
      var row = data.getJSONObject(i);
      if (row.getLong("customerId") != customer)
        throw new ResponseStatusException(BAD_GATEWAY, "Holdings account identity mismatch");
      if (!Set.of("NSE", "NC").contains(row.getString("exchange").toUpperCase(Locale.ROOT)))
        continue;
      String symbol = row.getString("tradingSymbol").trim().toUpperCase(Locale.ROOT);
      if (result.containsKey(symbol))
        throw new ResponseStatusException(
            BAD_GATEWAY, "Duplicate holdings identity; coverage unavailable");
      long dp = number(row, "dp"), available = number(row, "aval");
      long encumbered =
          Math.addExact(
              number(row, "pledge"),
              Math.addExact(number(row, "dpmarginQty"), number(row, "marginQty")));
      long financed =
          Math.max(optionalQuantity(row, "dpemfnetQty"), optionalQuantity(row, "emfaval"));
      encumbered = Math.addExact(encumbered, financed);
      long receivable = optionalQuantity(row, "receivable");
      long owned = Math.addExact(dp, receivable);
      long eligible =
          "Y".equalsIgnoreCase(row.optString("tradingAllowed"))
              ? Math.max(0, Math.min(available, Math.subtractExact(owned, encumbered)))
              : 0;
      double cost = row.optDouble("holdPrice", Double.NaN);
      result.put(
          symbol,
          new Holding(
              symbol,
              dp,
              eligible,
              Double.isFinite(cost) && cost > 0 ? cost : null,
              0,
              new Settlement(
                  receivable,
                  optionalQuantity(row, "pool"),
                  available,
                  optionalQuantity(row, "invstQty"),
                  encumbered,
                  "Y".equalsIgnoreCase(row.optString("tradingAllowed")))));
    }
    return List.copyOf(result.values());
  }

  /**
   * Adds verified current-day purchases only to the extent they are not already in holdings.
   * Ambiguous overlap with receivables is conservatively counted once.
   */
  static List<Holding> mergeDelivery(
      JSONObject holdings,
      JSONObject positions,
      JSONObject orders,
      Long customer,
      java.util.function.Function<String, Integer> cashCode,
      java.time.LocalDate today) {
    return mergeDelivery(holdings, positions, orders, customer,
        (exchange, symbol) -> "NC".equals(exchange) ? cashCode.apply(symbol) : -1, today);
  }

  static List<Holding> mergeDelivery(
      JSONObject holdings, JSONObject positions, JSONObject orders, Long customer,
      java.util.function.BiFunction<String, String, Integer> cashCode,
      java.time.LocalDate today) {
    Map<String, Holding> result = new LinkedHashMap<>();
    for (var h : parse(holdings, customer)) result.put(h.symbol(), h);
    Set<String> restricted = new HashSet<>();
    var hs = rows(holdings);
    for (int i = 0; i < hs.length(); i++) {
      var h = hs.getJSONObject(i);
      if (!"Y".equalsIgnoreCase(h.optString("tradingAllowed")))
        restricted.add(h.getString("tradingSymbol").trim().toUpperCase(Locale.ROOT));
    }
    var ps = rows(positions);
    var os = rows(orders);
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < ps.length(); i++) {
      var p = ps.getJSONObject(i);
      if (p.getLong("customerId") != customer)
        throw new IllegalArgumentException("Position account mismatch");
      if (!Set.of("NC", "NSE").contains(p.getString("exchange").toUpperCase(Locale.ROOT))
          || !"INVESTMENT".equalsIgnoreCase(p.getString("productType"))) continue;
      String symbol = p.getString("tradingSymbol").trim().toUpperCase(Locale.ROOT);
      if (!seen.add(symbol)) throw new IllegalArgumentException("Duplicate delivery position");
      if (restricted.contains(symbol)) continue;
      long buys = number(p, "buyQty"), sells = number(p, "sellQty");
      long opening = new java.math.BigDecimal(p.get("openQty").toString()).longValueExact();
      long net = new java.math.BigDecimal(p.get("netQty").toString()).longValueExact();
      long day = Math.subtractExact(buys, sells);
      if (net != Math.addExact(opening, day)
          || number(p, "intradayQty") != 0
          || number(p, "bracketedQty") != 0)
        throw new IllegalArgumentException("Unverified delivery position quantities");
      var base = result.getOrDefault(symbol, new Holding(symbol, 0, 0, null));
      if (day <= 0) {
        // Existing exposure verification also blocks external same-stock sells before placement.
        if (day < 0)
          result.put(
              symbol,
              new Holding(
                  symbol,
                  base.settled(),
                  Math.max(0, Math.addExact(base.eligible(), day)),
                  null,
                  base.deliveryPositions(),
                  base.settlement()));
        continue;
      }
      int code = cashCode.apply("NC", symbol);
      int positionCode = p.getInt("scripCode");
      if (code <= 0 || (positionCode != 0 && positionCode != code))
        throw new IllegalArgumentException("Position stock identity mismatch");
      long orderBuys = 0, orderSells = 0;
      long otherBuys = 0, otherSells = 0;
      double buyValue = 0;
      boolean knownCost = true;
      Set<String> orderIds = new HashSet<>();
      for (int j = 0; j < os.length(); j++) {
        var o = os.getJSONObject(j);
        if (o.getLong("customerId") != customer)
          throw new IllegalArgumentException("Order account mismatch");
        String orderExchange = o.getString("exchange").toUpperCase(Locale.ROOT);
        if (orderExchange.equals("NSE")) orderExchange = "NC";
        if (orderExchange.equals("BSE")) orderExchange = "BC";
        boolean otherExchange = orderExchange.equals("BC");
        // Sharekhan's code-zero cash row aggregates both venues. Retain the venue for exit safety.
        if (!symbol.equalsIgnoreCase(o.getString("tradingSymbol").trim())
            || !(orderExchange.equals("NC") || positionCode == 0 && otherExchange)
            || !"INVESTMENT".equalsIgnoreCase(o.getString("productType"))) continue;
        long filled = number(o, "execQty");
        if (filled == 0) continue;
        if (!orderIds.add(o.getString("orderId"))
            || o.getInt("scripCode") != cashCode.apply(orderExchange, symbol)
            || !java.time.LocalDate.parse(o.getString("orderDateTime").substring(0, 10))
                .equals(today)
            || filled > number(o, "orderQty"))
          throw new IllegalArgumentException("Unverified delivery fill");
        String side = o.getString("buySell");
        if ("B".equalsIgnoreCase(side)) {
          orderBuys = Math.addExact(orderBuys, filled);
          if (otherExchange) otherBuys = Math.addExact(otherBuys, filled);
          double price = o.optDouble("execPrice", Double.NaN);
          if (!Double.isFinite(price) || price <= 0) knownCost = false;
          else buyValue += filled * price;
        } else if ("S".equalsIgnoreCase(side)) {
          orderSells = Math.addExact(orderSells, filled);
          if (otherExchange) otherSells = Math.addExact(otherSells, filled);
        }
        else throw new IllegalArgumentException("Unknown delivery fill side");
      }
      if (orderBuys != buys || orderSells != sells)
        throw new IllegalArgumentException("Delivery position does not match today's fills");
      long added = Math.max(0, Math.min(net, day));
      if (added == 0) continue;
      long overlap = 0;
      if (base.settlement() != null) {
        var settlement = base.settlement();
        long reportedCategories =
            Math.addExact(
                Math.addExact(base.settled(), settlement.receivable()),
                Math.addExact(settlement.pool(), settlement.encumbered()));
        long separatelyReported =
            Math.max(0, Math.subtractExact(settlement.brokerAvailable(), reportedCategories));
        overlap =
            Math.min(
                settlement.receivable(),
                Math.max(0, Math.subtractExact(added, separatelyReported)));
      }
      long incremental = Math.subtractExact(added, overlap);
      long eligible = Math.addExact(base.eligible(), incremental);
      Double cost =
          incremental == 0
              ? base.averagePrice()
              : knownCost && sells == 0 && (base.eligible() == 0 || base.averagePrice() != null)
                  ? ((base.eligible() == 0 ? 0 : base.eligible() * base.averagePrice())
                          + incremental * (buyValue / buys))
                      / eligible
                  : null;
      result.put(
          symbol,
          new Holding(
              symbol,
              base.settled(),
              eligible,
              cost != null && Double.isFinite(cost) ? cost : null,
              added,
              base.settlement(),
              Math.min(eligible, Math.max(0, Math.subtractExact(otherBuys, otherSells)))));
    }
    return List.copyOf(result.values());
  }

  static JSONArray rows(JSONObject response) {
    if (response == null || response.optInt("status") != 200)
      throw new ResponseStatusException(
          BAD_GATEWAY, "Broker returned an invalid portfolio response");
    Object data = response.opt("data");
    if (data instanceof JSONArray array) return array;
    if ("no_records".equals(data)) return new JSONArray();
    throw new ResponseStatusException(BAD_GATEWAY, "Broker returned an invalid portfolio response");
  }

  private static long optionalQuantity(JSONObject row, String key) {
    return row.has(key) ? number(row, key) : 0;
  }

  private static long number(JSONObject row, String key) {
    long n = new java.math.BigDecimal(row.get(key).toString()).longValueExact();
    if (n < 0) throw new IllegalArgumentException("Invalid holdings quantity");
    return n;
  }
}
