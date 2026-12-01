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

  public record Holding(String symbol, long settled, long eligible, Double averagePrice) {}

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
      return parse(
          SharekhanConsoleSilencer.call(() -> client.getHolding(broker.getCustomerId())),
          broker.getCustomerId());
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
      long eligible =
          "Y".equalsIgnoreCase(row.optString("tradingAllowed"))
              ? Math.max(0, Math.min(available, dp - encumbered))
              : 0;
      double cost = row.optDouble("holdPrice", Double.NaN);
      result.put(
          symbol,
          new Holding(symbol, dp, eligible, Double.isFinite(cost) && cost > 0 ? cost : null));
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
