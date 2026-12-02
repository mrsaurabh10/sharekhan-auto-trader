package org.com.sharekhan.coveredcall;

import java.math.BigDecimal;
import java.time.*;
import java.time.format.*;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.com.sharekhan.auth.TokenStoreService;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.enums.Broker;
import org.com.sharekhan.util.*;
import org.json.*;
import org.springframework.stereotype.Service;

/** One scoped SDK placement per durable leg claim. Lost acknowledgements are never retried. */
@Service
@RequiredArgsConstructor
public class SharekhanCoveredCallCloseOrders implements CoveredCallCloseOrders {
  private final TokenStoreService tokens;
  private final CryptoService crypto;
  private final CoveredCallHoldings holdings;
  private Clock clock = Clock.systemUTC();

  protected com.sharekhan.SharekhanConnect client(BrokerCredentialsEntity b) {
    if (!"SHAREKHAN".equalsIgnoreCase(b.getBrokerName()))
      throw new IllegalArgumentException("Combined exit is unavailable for this broker");
    var t = tokens.getSavedTokenInfoForBrokerCredentials(Broker.SHAREKHAN, b.getId());
    if (t == null
        || !Objects.equals(t.getAppUserId(), b.getAppUserId())
        || !Objects.equals(t.getCustomerId(), b.getCustomerId()))
      throw new IllegalStateException("Selected account session unavailable");
    return SharekhanConsoleSilencer.createClient(null, crypto.decrypt(b.getApiKey()), t.getToken());
  }

  @Override
  public String place(
      BrokerCredentialsEntity b, ScriptMasterEntity c, boolean buy, long units, double limit) {
    if (!CoveredCallCloseSession.open(clock.instant()))
      throw new CoveredCallCloseOrders.NotSent(
          "Cash continuous session closed; no after-market order");
    CoveredCallCloseSession.price(limit, c.getTickSize());
    if (units <= 0
        || !Set.of("NC", "NF").contains(c.getExchange())
        || buy != "NF".equals(c.getExchange()))
      throw new IllegalArgumentException("Invalid closing leg");
    com.sharekhan.SharekhanConnect sdk;
    try {
      sdk = client(b);
    } catch (RuntimeException unavailable) {
      throw new CoveredCallCloseOrders.NotSent(
          "Scoped account session unavailable; no broker order sent");
    }
    var o = new com.sharekhan.model.OrderParams();
    o.customerId = b.getCustomerId();
    o.channelUser = crypto.decrypt(b.getClientCode());
    o.scripCode = c.getScripCode();
    o.tradingSymbol = c.getTradingSymbol();
    o.exchange = c.getExchange();
    o.transactionType = buy ? "B" : "S";
    o.quantity = units;
    o.disclosedQty = 0L;
    o.price = BigDecimal.valueOf(limit).toPlainString();
    o.triggerPrice = "0";
    o.orderType = "NORMAL";
    o.productType = "INVESTMENT";
    o.validity = "GFD";
    o.afterHour = "N";
    o.requestType = "NEW";
    o.rmsCode = "ANY";
    o.instrumentType = c.getInstrumentType();
    if (buy) {
      o.optionType = c.getOptionType();
      o.strikePrice = String.valueOf(c.getStrikePrice());
      o.expiry = c.getExpiry();
    }
    try {
      var r = SharekhanConsoleSilencer.call(() -> sdk.placeOrder(o));
      var data = r == null ? null : r.optJSONObject("data");
      String id =
          data == null ? null : data.optString("orderId", data.optString("orsOrderId", null));
      if (r == null || r.optInt("status") != 200 || id == null || !id.matches("[1-9][0-9]*"))
        throw new IllegalStateException(
            "Order acknowledgement requires broker review; no resubmission");
      return id;
    } catch (Exception e) {
      throw new IllegalStateException(
          "Order delivery requires broker review; no automatic resubmission");
    }
  }

  @Override
  public Fill read(
      BrokerCredentialsEntity b,
      ScriptMasterEntity c,
      boolean buy,
      long units,
      double limit,
      String id,
      LocalDate approvedDate) {
    var snapshot = holdings.exposure(b);
    var rows = CoveredCallHoldings.rows(snapshot.orders());
    JSONObject match = null;
    for (int i = 0; i < rows.length(); i++) {
      var o = rows.getJSONObject(i);
      identity(o, b);
      if (!id.equals(o.getString("orderId"))) continue;
      if (match != null) throw new IllegalStateException("Duplicate closing order identity");
      match = o;
    }
    if (match == null) return new Fill("UNKNOWN", 0, null, null);
    var date = LocalDate.parse(match.getString("orderDateTime").substring(0, 10));
    if (!date.equals(approvedDate))
      throw new IllegalStateException("Closing order date differs from approval");
    return parse(match, b, c, buy, units, limit);
  }

  static Fill parse(
      JSONObject o,
      BrokerCredentialsEntity b,
      ScriptMasterEntity c,
      boolean buy,
      long units,
      double limit) {
    identity(o, b);
    contract(o, c);
    if (!"INVESTMENT".equalsIgnoreCase(o.getString("productType"))
        || !(buy ? "B" : "S").equalsIgnoreCase(o.getString("buySell"))
        || qty(o, "orderQty") != units
        || new BigDecimal(o.get("orderPrice").toString()).compareTo(BigDecimal.valueOf(limit)) != 0)
      throw new IllegalStateException(
          "Closing order differs from approved side, quantity or limit");
    long filled = qty(o, "execQty");
    if (filled < 0 || filled > units)
      throw new IllegalStateException("Invalid closing filled quantity");
    String status = o.getString("orderStatus").replaceAll("[^A-Za-z]", "").toUpperCase(Locale.ROOT);
    Double price = filled > 0 ? o.getDouble("execPrice") : null;
    if (filled > 0
        && (!Double.isFinite(price)
            || price <= 0
            || (buy ? price > limit + 1e-7 : price < limit - 1e-7)))
      throw new IllegalStateException("Closing fill violated the approved limit");
    LocalDateTime time =
        filled > 0
            ? LocalDateTime.parse(
                o.getString("orderDateTime"), DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
            : null;
    if (status.equals("FULLYEXECUTED") && filled != units)
      throw new IllegalStateException("Incomplete closing fill");
    return new Fill(status, filled, price, time);
  }

  @Override
  public long callNet(BrokerCredentialsEntity b, ScriptMasterEntity c) {
    var rows = CoveredCallHoldings.rows(holdings.exposure(b).positions());
    Long net = null;
    for (int i = 0; i < rows.length(); i++) {
      var r = rows.getJSONObject(i);
      identity(r, b);
      if (!"NF".equalsIgnoreCase(r.getString("exchange"))
          || r.getInt("scripCode") != c.getScripCode()) continue;
      contract(r, c);
      if (!"INVESTMENT".equalsIgnoreCase(r.getString("productType")) || net != null)
        throw new IllegalStateException("Ambiguous option exposure");
      net = qty(r, "netQty");
    }
    return net == null ? 0 : net;
  }

  static void identity(JSONObject r, BrokerCredentialsEntity b) {
    if (r.getLong("customerId") != b.getCustomerId())
      throw new IllegalStateException("Closing account identity mismatch");
  }

  static void contract(JSONObject r, ScriptMasterEntity c) {
    if (r.getInt("scripCode") != c.getScripCode()
        || !r.getString("exchange").equalsIgnoreCase(c.getExchange()))
      throw new IllegalStateException("Closing contract identity mismatch");
    String symbol = r.getString("tradingSymbol").trim().replaceAll("\\s+", " ");
    String expected = c.getTradingSymbol();
    if ("NF".equals(c.getExchange())) {
      var d =
          LocalDate.parse(
              c.getExpiry(),
              DateTimeFormatter.ofPattern("dd/MM/uuuu")
                  .withResolverStyle(java.time.format.ResolverStyle.STRICT));
      expected +=
          " "
              + d.format(DateTimeFormatter.ofPattern("ddMMMyyyy", Locale.ENGLISH))
              + " "
              + c.getOptionType()
              + " "
              + BigDecimal.valueOf(c.getStrikePrice()).stripTrailingZeros().toPlainString();
    }
    if (!expected.equalsIgnoreCase(symbol))
      throw new IllegalStateException("Closing display contract mismatch");
  }

  static long qty(JSONObject o, String key) {
    return new BigDecimal(o.get(key).toString()).longValueExact();
  }
}
