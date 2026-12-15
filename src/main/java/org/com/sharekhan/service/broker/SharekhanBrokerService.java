package org.com.sharekhan.service.broker;

import org.com.sharekhan.util.TradeSide;

import com.sharekhan.SharekhanConnect;
import com.sharekhan.http.exceptions.SharekhanAPIException;
import com.sharekhan.model.OrderParams;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.auth.TokenStoreService;
import org.com.sharekhan.dto.BrokerContext;
import org.com.sharekhan.dto.OrderPlacementResult;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.util.SharekhanTickPrices;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.enums.Broker;
import org.com.sharekhan.util.ShareKhanOrderUtil;
import org.com.sharekhan.util.SharekhanConsoleSilencer;
import org.json.JSONObject;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class SharekhanBrokerService implements ModifiableEntryBrokerService, TriggerPriceEntryBrokerService, OrderStatusBrokerService {

    @org.springframework.beans.factory.annotation.Autowired
    private org.com.sharekhan.service.BrokerExitSubmissionStore exitSubmissions;
    private final TokenStoreService tokenStoreService;
    private final ScriptMasterRepository scriptMasterRepository;
    private java.time.Clock orderClock = java.time.Clock.system(java.time.ZoneId.of("Asia/Kolkata"));

    @Override
    public boolean supportsMcxOptions() { return true; }

    @Override
    public Broker getBroker() {
        return Broker.SHAREKHAN;
    }

    @Override
    public java.util.OptionalDouble availableOptionBuyingFunds(TriggeredTradeSetupEntity trade, BrokerContext context) {
        try {
            if (context == null || context.getBrokerCredentialsId() == null || context.getCustomerId() == null) return java.util.OptionalDouble.empty();
            var token = tokenStoreService.getSavedTokenInfoForBrokerCredentials(Broker.SHAREKHAN, context.getBrokerCredentialsId());
            if (token == null || !java.util.Objects.equals(token.getAppUserId(), trade.getAppUserId())
                    || !java.util.Objects.equals(token.getCustomerId(), context.getCustomerId())) return java.util.OptionalDouble.empty();
            var client = createClient(context.getApiKey(), token.getToken());
            var response = SharekhanConsoleSilencer.call(() -> client.getFunds(trade.getExchange(), context.getCustomerId()));
            return OptionBuyingFunds.sharekhan(response, context.getCustomerId(), "awr".equalsIgnoreCase(trade.getSource()));
        } catch (Exception ignored) { return java.util.OptionalDouble.empty(); }
    }

    @Override
    public OrderPlacementResult placeOrder(TriggeredTradeSetupEntity trade, BrokerContext context, double ltp) {
        if (isBigTradePlus(trade)) {
            return placeBigTradePlusBracket(trade, context);
        }
        return executeSharekhanOrder(trade, context, ltp, TradeSide.isShort(trade) ? "S" : "B", "NEW");
    }

    @Override
    public OrderPlacementResult placeTriggerPriceEntryOrder(TriggeredTradeSetupEntity trade,
                                                            BrokerContext context,
                                                            double triggerPrice,
                                                            double limitPrice) {
        if (isBigTradePlus(trade)) {
            return placeBigTradePlusBracket(trade, context, triggerPrice, limitPrice);
        }
        return executeSharekhanOrder(trade, context, limitPrice, TradeSide.isShort(trade) ? "S" : "B", "NEW", triggerPrice);
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private org.com.sharekhan.coveredcall.CoveredCallGuard combinedExitGuard;

    @Override
    public OrderPlacementResult placeExitOrder(TriggeredTradeSetupEntity trade, BrokerContext context, double exitPrice) {
        if(combinedExitGuard!=null && org.com.sharekhan.coveredcall.CoveredCallRules.owns(trade.getSource())) {
            try {combinedExitGuard.exitAllowed(trade);} catch(IllegalStateException blocked) {return rejected(blocked.getMessage(),exitPrice);}
        }

        return executeSharekhanOrder(trade, context, exitPrice, TradeSide.isShort(trade) ? "B" : "S", "NEW");
    }

    @Override
    public JSONObject fetchOrderStatus(TriggeredTradeSetupEntity trade, BrokerContext context, String orderId) {
        try {
            if (trade == null || context == null || orderId == null || orderId.isBlank()) {
                return null;
            }
            if(orderId.startsWith("SK-UNKNOWN-"))return null;
            String accessToken = orderToken(trade, context);
            if (accessToken == null || context.getApiKey() == null || context.getCustomerId() == null) {
                return null;
            }
            SharekhanConnect sharekhanConnect = createClient(context.getApiKey(), accessToken);
            return SharekhanConsoleSilencer.call(() ->
                    sharekhanConnect.orderHistory(trade.getExchange(), context.getCustomerId(), orderId)
            );
        } catch (Exception e) {
            log.debug("Sharekhan order status fetch failed for trade {} order {}: {}",
                    trade != null ? trade.getId() : null, orderId, e.getMessage());
            return null;
        }
    }

    @Override
    public JSONObject fetchDayOrders(BrokerContext context) {
        try {
            if (context == null || context.getCustomerId() == null || !StringUtils.hasText(context.getApiKey())) return null;
            String token = bracketToken(context);
            if (!StringUtils.hasText(token)) return null;
            SharekhanConnect client = SharekhanConsoleSilencer.createClient(null, context.getApiKey(), token);
            return SharekhanConsoleSilencer.call(() -> client.getOrder(context.getCustomerId()));
        } catch (Exception e) {
            log.debug("Sharekhan day order book fetch failed: {}", e.getMessage());
            return null;
        }
    }

    private String orderToken(TriggeredTradeSetupEntity trade, BrokerContext context) {
        if (requiresScopedSession(trade)) {
            var scoped=tokenStoreService.getSavedTokenInfoForBrokerCredentials(Broker.SHAREKHAN,context.getBrokerCredentialsId());
            return scoped!=null && java.util.Objects.equals(scoped.getAppUserId(),trade.getAppUserId())
                    && java.util.Objects.equals(scoped.getCustomerId(),context.getCustomerId()) ? scoped.getToken() : null;
        }
        String token=tokenStoreService.getAccessToken(Broker.SHAREKHAN,context.getCustomerId());
        return token!=null ? token : tokenStoreService.getAccessToken(Broker.SHAREKHAN);
    }

    private String bracketToken(BrokerContext context) {
        if (context == null || context.getBrokerCredentialsId() == null) return null;
        var info = tokenStoreService.getTokenInfoForBrokerCredentials(Broker.SHAREKHAN, context.getBrokerCredentialsId());
        return info != null && java.util.Objects.equals(info.getCustomerId(), context.getCustomerId())
                ? info.getToken() : null;
    }

    /** SKAPI's corrected BKT MODIFY contract addresses the parent; the child is retained for tracking. */
    public boolean modifyBracketStop(BrokerContext context, JSONObject parent, JSONObject child, double stop) {
        long started = System.nanoTime();
        try {
            String token = bracketToken(context);
            if (!StringUtils.hasText(token)) {
                log.warn("BTP child stop modify skipped parent={} child={} reason=missing-scoped-token",
                        parent.optString("orderId"), child.optString("orderId"));
                return false;
            }
            JSONObject payload = bracketStopPayload(context, parent, child, stop,
                    instrumentTickSize(parent.getInt("scripCode"), "NC"));
            String[] secrets = {token, context.getApiKey(), context.getClientCode(), String.valueOf(context.getCustomerId())};
            log.info("BTP child stop modify request parent={} child={} currentStop={} requestedStop={} payload={}",
                    parent.optString("orderId"), child.optString("orderId"), child.opt("triggerPrice"), stop,
                    safeBracketLog(payload.toString(), secrets));
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.sharekhan.com/skapi/services/orders"))
                    .timeout(Duration.ofSeconds(25)).header("Content-Type", "application/json")
                    .header("api-key", context.getApiKey()).header("access-token", token)
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString())).build();
            var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            JSONObject body = null;
            try { body = new JSONObject(response.body()); } catch (org.json.JSONException ignored) { /* Logged safely below. */ }
            boolean accepted = response.statusCode() == 200 && body != null && body.optInt("status") == 200;
            log.info("BTP child stop modify parent={} child={} stop={} accepted={} httpStatus={} elapsedMs={} response={}",
                    parent.optString("orderId"), child.optString("orderId"), stop, accepted, response.statusCode(),
                    (System.nanoTime() - started) / 1_000_000, safeBracketLog(response.body(), secrets));
            return accepted;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            // Exception messages/stack traces can contain request credentials; log only the type.
            log.warn("BTP child stop modification failed parent={} child={} stop={} elapsedMs={} errorType={}",
                    parent.optString("orderId"), child.optString("orderId"), stop,
                    (System.nanoTime() - started) / 1_000_000, e.getClass().getSimpleName());
            return false;
        }
    }

    static String safeBracketLog(String raw, String... secrets) {
        if (raw == null) return "[empty response]";
        final Object json;
        try { json = new JSONObject(raw); }
        catch (org.json.JSONException e) { return "[non-JSON response omitted; length=" + raw.length() + "]"; }
        redactBracketLog(json);
        String safe = json.toString();
        for (String secret : secrets) {
            if (StringUtils.hasText(secret)) {
                // JSONObject escapes embedded quotes/backslashes in string values.
                String quoted = JSONObject.quote(secret);
                safe = safe.replace(quoted.substring(1, quoted.length() - 1), "[REDACTED]");
            }
        }
        return safe.length() > 4000 ? safe.substring(0, 4000) + "[truncated]" : safe;
    }

    private static void redactBracketLog(Object value) {
        if (value instanceof JSONObject object) {
            for (String key : object.keySet()) {
                String normalized = key.replaceAll("[^a-zA-Z]", "").toLowerCase(java.util.Locale.ROOT);
                if (normalized.contains("token") || normalized.contains("password") || normalized.contains("secret")
                        || normalized.contains("apikey") || normalized.contains("authorization")
                        || normalized.contains("customer") || normalized.contains("client") || normalized.contains("channeluser")) {
                    object.put(key, "[REDACTED]");
                } else redactBracketLog(object.opt(key));
            }
        } else if (value instanceof org.json.JSONArray array) {
            for (Object element : array) redactBracketLog(element);
        }
    }

    static JSONObject bracketStopPayload(BrokerContext context, JSONObject parent, JSONObject child, double stop, BigDecimal tickSize) {
        if (!child.optBoolean("childOrder") || !parent.getString("orderId").equals(child.optString("mpCoverOrderId"))
                || parent.getLong("customerId") != context.getCustomerId()
                || child.getLong("customerId") != context.getCustomerId()
                || child.optString("rmsCode").isBlank()) throw new IllegalArgumentException("Invalid BTP child mapping");
        JSONObject order = new JSONObject();
        order.put("orderId", parent.getString("orderId"));
        order.put("customerId", context.getCustomerId());
        order.put("scripCode", parent.getInt("scripCode"));
        order.put("tradingSymbol", parent.getString("tradingSymbol"));
        order.put("exchange", "NC"); order.put("transactionType", parent.optString("buySell").startsWith("S") ? "S" : "B");
        order.put("quantity", child.getLong("orderQty")); order.put("disclosedQty", 0);
        order.put("triggerPrice", 0); order.put("price", parent.getString("orderPrice"));
        order.put("rmsCode", child.getString("rmsCode")); order.put("afterHour", "N");
        order.put("orderType", "BKT"); order.put("channelUser", context.getClientCode());
        order.put("validity", "GFD"); order.put("requestType", "MODIFY");
        order.put("productType", "BIGTRADEPLUS");
        order.put("bookProfitPrice", parent.getString("bookProfitPrice"));
        order.put("childSlPrice", formatOrderPrice(normaliseBigTradePlusPrice(stop, tickSize)));
        return order;
    }

    @Override
    public OrderPlacementResult modifyEntryOrder(TriggeredTradeSetupEntity trade,
                                                 BrokerContext context,
                                                 String orderId,
                                                 double newPrice) {
        if (org.com.sharekhan.coveredcall.CoveredCallRules.owns(trade.getSource())
                && trade.getStatus()!=org.com.sharekhan.enums.TriggeredTradeStatus.EXIT_ORDER_PLACED
                && trade.getStatus()!=org.com.sharekhan.enums.TriggeredTradeStatus.TARGET_ORDER_PLACED)
            return rejected("Covered call entries keep the confirmed limit; cancel and review a new order to change it",newPrice);
        if(combinedExitGuard!=null && org.com.sharekhan.coveredcall.CoveredCallRules.owns(trade.getSource())) {
            try {combinedExitGuard.exitAllowed(trade);} catch(IllegalStateException blocked) {return rejected(blocked.getMessage(),newPrice);}
        }
        try {
            String accessToken = orderToken(trade, context);
            if (!StringUtils.hasText(accessToken) && requiresScopedSession(trade))
                throw new IllegalStateException("Scoped Sharekhan account session unavailable");
            SharekhanConnect sharekhanConnect = createClient(context.getApiKey(), accessToken);

            newPrice = normaliseBigTradePlusPrice(newPrice, instrumentTickSize(trade.getScripCode(), trade.getExchange()));
            JSONObject response = ShareKhanOrderUtil.modifyOrder(sharekhanConnect, trade, newPrice, context.getCustomerId(), context.getClientCode());
            String updatedOrderId = orderId;
            String status = "Pending";
            Double executedPrice = null;

            if (response != null && response.has("data")) {
                JSONObject data = response.getJSONObject("data");
                String respOrderId = data.optString("orderId", data.optString("orsOrderId", null));
                if (isUsableOrderId(respOrderId)) {
                    updatedOrderId = respOrderId;
                }
                String respStatus = data.optString("orderStatus", "");
                if (ShareKhanOrderUtil.isFullyExecutedStatus(respStatus)) {
                    status = "Fully Executed";
                    String avgPrice = data.optString("avgPrice", "").trim();
                    if (!avgPrice.isBlank()) {
                        try {
                            executedPrice = Double.parseDouble(avgPrice);
                        } catch (NumberFormatException ignore) { }
                    }
                }
            }

            return OrderPlacementResult.builder()
                    .success(true)
                    .orderId(updatedOrderId)
                    .status(status)
                    .attemptedPrice(newPrice)
                    .executedPrice(executedPrice)
                    .build();
        } catch (com.sharekhan.http.exceptions.SharekhanAPIException e) {
            log.warn("Sharekhan API rejected entry modify for trade {} orderId {}: {}", trade.getId(), orderId, e.getMessage());
            return OrderPlacementResult.builder()
                    .success(false)
                    .status("Rejected")
                    .attemptedPrice(newPrice)
                    .rejectionReason("ENTRY_MODIFY_REJECTED: " + e.getMessage())
                    .build();
        } catch (Exception e) {
            log.warn("Modify entry order failed for trade {} orderId {}: {}", trade.getId(), orderId, e.getMessage());
            return OrderPlacementResult.builder()
                    .success(false)
                    .status("Rejected")
                    .attemptedPrice(newPrice)
                    .rejectionReason("ENTRY_MODIFY_FAILED: " + e.getMessage())
                    .build();
        }
    }

    @Override
    public void cancelEntryOrder(TriggeredTradeSetupEntity trade,
                                 BrokerContext context,
                                 String orderId) {
        try {
            String accessToken = orderToken(trade, context);
            if (!StringUtils.hasText(accessToken) && requiresScopedSession(trade))
                throw new IllegalStateException("Scoped Sharekhan account session unavailable");
            SharekhanConnect sharekhanConnect = createClient(context.getApiKey(), accessToken);
            ShareKhanOrderUtil.cancelOrder(sharekhanConnect, trade, orderId, context.getCustomerId(), context.getClientCode());
            log.info("🚫 Cancelled entry order {} for trade {}", orderId, trade.getId());
        } catch (com.sharekhan.http.exceptions.SharekhanAPIException e) {
            log.warn("Sharekhan API rejected entry cancel for trade {} orderId {}: {}", trade.getId(), orderId, e.getMessage());
        } catch (Exception e) {
            log.warn("Failed to cancel entry order {} for trade {}: {}", orderId, trade.getId(), e.getMessage());
        }
    }

    public boolean cancelAppNgLimit(TriggeredTradeSetupEntity trade, BrokerContext context, String orderId)
            throws SharekhanAPIException, IOException {
        if (!org.com.sharekhan.appng.AppNgTrading.brokerLimit(trade)
                || trade.getAppNgLimitPrice() == null
                || !org.com.sharekhan.appng.AppNgTrading.confirmedBrokerOrderId(orderId)
                || !java.util.Objects.equals(orderId, trade.getExitOrderId())
                || trade.getBrokerCredentialsId() == null
                || !trade.getBrokerCredentialsId().equals(context.getBrokerCredentialsId())
                || !"MX".equalsIgnoreCase(trade.getExchange())
                || !org.com.sharekhan.strategy.mcx.NaturalGasSession.appMarketOpen(java.time.LocalDateTime.now(orderClock)))
            return false;
        String token = orderToken(trade, context);
        if (!StringUtils.hasText(token) || !StringUtils.hasText(context.getApiKey()) || context.getCustomerId() == null)
            return false;
        JSONObject response = ShareKhanOrderUtil.cancelOrder(createClient(context.getApiKey(), token), trade, orderId,
                context.getCustomerId(), context.getClientCode(), trade.getAppNgLimitPrice());
        // A rejected cancel leaves the sell active. An uncertain response is reconciled through history.
        return response == null || !Set.of(400, 401, 403, 422).contains(response.optInt("status"));
    }

    private OrderPlacementResult executeSharekhanOrder(TriggeredTradeSetupEntity trade,
                                                       BrokerContext context,
                                                       double price,
                                                       String transactionType,
                                                       String requestType) {
        return executeSharekhanOrder(trade, context, price, transactionType, requestType, null);
    }

    /**
     * BIGTRADE+ is a Sharekhan application-level bracket, not a normal SDK
     * order.  The published SDK model omits bookProfitPrice and childSlPrice,
     * so submit the documented BKT JSON directly rather than silently dropping
     * the protective child legs.
     */
    private OrderPlacementResult placeBigTradePlusBracket(TriggeredTradeSetupEntity trade, BrokerContext context) {
        return placeBigTradePlusBracket(trade, context, null, null);
    }

    /**
     * Submit a BTP bracket with an optional broker-side buy stop-limit parent.
     * A non-null trigger keeps the BTP parent pending until the breakout price
     * is reached; the target and stop-loss children remain broker-managed.
     */
    private OrderPlacementResult placeBigTradePlusBracket(TriggeredTradeSetupEntity trade,
                                                           BrokerContext context,
                                                           Double triggerPrice,
                                                           Double limitPrice) {
        final BigDecimal tickSize;
        try {
            tickSize = instrumentTickSize(trade != null ? trade.getScripCode() : null, trade != null ? trade.getExchange() : null);
            normaliseBigTradePlusPrices(trade, tickSize);
            if (triggerPrice != null && validPrice(triggerPrice)) {
                trade.setEntryPrice(alignBigTradePlusTrigger(triggerPrice, tickSize,
                        org.com.sharekhan.strategy.SpotAtrPreviousDayBigTradePlusSellStrategy.isSell(trade.getSource())));
            }
        } catch (IllegalArgumentException e) {
            return rejected("BTP_INVALID_TICK_SIZE: " + e.getMessage(), trade != null ? trade.getEntryPrice() : null);
        }
        String validationError = validateBigTradePlus(trade, context);
        if (validationError != null) {
            return rejected(validationError, trade != null ? trade.getEntryPrice() : null);
        }
        try {
            String accessToken = tokenStoreService.getAccessToken(Broker.SHAREKHAN, context.getCustomerId());
            if (!StringUtils.hasText(accessToken)) {
                accessToken = tokenStoreService.getAccessToken(Broker.SHAREKHAN);
            }
            if (!StringUtils.hasText(accessToken)) {
                return rejected("Sharekhan access token is unavailable", trade.getEntryPrice());
            }

            JSONObject order = bigTradePlusPayload(trade, context, triggerPrice, limitPrice, tickSize);
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.sharekhan.com/skapi/services/orders"))
                    .timeout(Duration.ofSeconds(25))
                    .header("Content-Type", "application/json")
                    .header("api-key", context.getApiKey())
                    .header("access-token", accessToken)
                    .POST(HttpRequest.BodyPublishers.ofString(order.toString()))
                    .build();
            HttpResponse<String> response = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .build()
                    .send(request, HttpResponse.BodyHandlers.ofString());
            JSONObject body = new JSONObject(response.body());
            JSONObject data = body.optJSONObject("data");
            String orderId = data != null ? data.optString("orderId", "") : "";
            if (response.statusCode() / 100 != 2 || !isUsableOrderId(orderId)) {
                String message = body.optString("message", body.optString("errormsg", "Sharekhan did not return an order id"));
                if (data != null && StringUtils.hasText(data.optString("errormsg"))) {
                    message = data.optString("errormsg");
                }
                return rejected("BTP_REJECTED: " + message, order.getDouble("price"));
            }
            log.info("BTP_BRACKET_ACCEPTED | tradeId={} | orderId={} | symbol={} | quantity={} | entry={} | trigger={} | target={} | stopLoss={}",
                    trade.getId(), orderId, trade.getSymbol(), trade.getQuantity(), trade.getEntryPrice(),
                    order.getDouble("triggerPrice"), trade.getTarget1(), trade.getStopLoss());
            return OrderPlacementResult.builder().success(true).orderId(orderId).status("Pending")
                    .attemptedPrice(order.getDouble("price")).build();
        } catch (Exception e) {
            log.warn("BTP bracket placement failed for trade {}: {}", trade != null ? trade.getId() : null, e.getMessage());
            return rejected("BTP_REQUEST_FAILED: " + e.getMessage(), trade != null ? trade.getEntryPrice() : null);
        }
    }

    static JSONObject bigTradePlusPayload(TriggeredTradeSetupEntity trade, BrokerContext context, BigDecimal tickSize) {
        return bigTradePlusPayload(trade, context, null, null, tickSize);
    }

    static JSONObject bigTradePlusPayload(TriggeredTradeSetupEntity trade,
                                          BrokerContext context,
                                          Double triggerPrice,
                                          Double limitPrice, BigDecimal tickSize) {
        JSONObject order = new JSONObject();
        order.put("orderId", "");
        order.put("customerId", context.getCustomerId());
        order.put("scripCode", trade.getScripCode());
        order.put("tradingSymbol", trade.getSymbol());
        order.put("exchange", trade.getExchange());
        order.put("transactionType", org.com.sharekhan.strategy.SpotAtrPreviousDayBigTradePlusSellStrategy.isSell(trade.getSource()) ? "S" : "B");
        order.put("quantity", trade.getQuantity());
        order.put("disclosedQty", 0);
        // Sharekhan's documented BTP schema uses a numeric triggerPrice,
        // while the limit and child prices are strings.
        boolean sell = org.com.sharekhan.strategy.SpotAtrPreviousDayBigTradePlusSellStrategy.isSell(trade.getSource());
        Double alignedTrigger = triggerPrice == null ? null : alignBigTradePlusTrigger(triggerPrice, tickSize, sell);
        double alignedLimit = normaliseBigTradePlusPrice(
                limitPrice != null ? limitPrice : trade.getEntryPrice(), tickSize);
        if (alignedTrigger != null) {
            double minimumLimit = BigDecimal.valueOf(alignedTrigger)
                    .add(sell ? tickSize.negate() : tickSize).doubleValue();
            alignedLimit = sell ? Math.min(alignedLimit, minimumLimit) : Math.max(alignedLimit, minimumLimit);
        }
        order.put("triggerPrice", alignedTrigger == null ? 0 : alignedTrigger);
        order.put("price", formatOrderPrice(alignedLimit));
        order.put("rmsCode", "ANY");
        order.put("afterHour", "N");
        order.put("orderType", "BKT");
        order.put("channelUser", context.getClientCode());
        order.put("validity", "GFD");
        order.put("requestType", "NEW");
        order.put("productType", "BIGTRADEPLUS");
        order.put("bookProfitPrice", formatOrderPrice(normaliseBigTradePlusPrice(trade.getTarget1(), tickSize)));
        order.put("childSlPrice", formatOrderPrice(normaliseBigTradePlusPrice(trade.getStopLoss(), tickSize)));
        return order;
    }

    /**
     * Apply the instrument-master tick to every bracket leg at the broker boundary.
     * NSE cash ticks vary by instrument; a universal 0.05 tick rejects MAXHEALTH.
     */
    private static void normaliseBigTradePlusPrices(TriggeredTradeSetupEntity trade, BigDecimal tickSize) {
        if (trade == null) {
            return;
        }
        if (validPrice(trade.getEntryPrice())) trade.setEntryPrice(normaliseBigTradePlusPrice(trade.getEntryPrice(), tickSize));
        if (validPrice(trade.getStopLoss())) trade.setStopLoss(normaliseBigTradePlusPrice(trade.getStopLoss(), tickSize));
        if (validPrice(trade.getTarget1())) trade.setTarget1(normaliseBigTradePlusPrice(trade.getTarget1(), tickSize));
    }

    private static double alignBigTradePlusTrigger(double price, BigDecimal tickSize, boolean sell) {
        return BigDecimal.valueOf(price)
                .divide(tickSize, 0, sell ? RoundingMode.FLOOR : RoundingMode.CEILING)
                .multiply(tickSize).doubleValue();
    }

    private static double normaliseBigTradePlusPrice(Double value, BigDecimal tickSize) {
        return SharekhanTickPrices.round(value, tickSize);
    }

    BigDecimal instrumentTickSize(Integer scripCode, String exchange) {
        return SharekhanTickPrices.tickSize(scriptMasterRepository, scripCode, exchange);
    }

    SharekhanConnect createClient(String apiKey, String accessToken) {
        return SharekhanConsoleSilencer.createClient(null, apiKey, accessToken);
    }

    private static String formatOrderPrice(Double value) {
        return String.format(java.util.Locale.ROOT, "%.2f", value);
    }

    private boolean isBigTradePlus(TriggeredTradeSetupEntity trade) {
        return trade != null && "BIGTRADEPLUS".equalsIgnoreCase(trade.getBrokerProductType());
    }

    private String validateBigTradePlus(TriggeredTradeSetupEntity trade, BrokerContext context) {
        if (trade == null || context == null || context.getCustomerId() == null || !StringUtils.hasText(context.getApiKey())) return "BTP requires Sharekhan credentials";
        if (!"NC".equalsIgnoreCase(trade.getExchange())) return "BTP is currently limited to NSE cash equities";
        if (trade.getScripCode() == null || !StringUtils.hasText(trade.getSymbol()) || trade.getQuantity() == null || trade.getQuantity() <= 0) return "BTP requires a valid cash-equity instrument and quantity";
        if (!validPrice(trade.getEntryPrice()) || !validPrice(trade.getStopLoss()) || !validPrice(trade.getTarget1())) return "BTP requires entry, stop loss, and target 1";
        if (org.com.sharekhan.strategy.SpotAtrPreviousDayBigTradePlusSellStrategy.isSell(trade.getSource())) {
            if (!Boolean.TRUE.equals(trade.getIntraday())) return "BTP cash shorts must be intraday";
            if (!(trade.getTarget1() < trade.getEntryPrice() && trade.getEntryPrice() < trade.getStopLoss())) return "BTP sell geometry must be target1 < entryPrice < stopLoss";
        } else if (!(trade.getStopLoss() < trade.getEntryPrice() && trade.getEntryPrice() < trade.getTarget1())) return "BTP buy geometry must be stopLoss < entryPrice < target1";
        return null;
    }

    private static boolean validPrice(Double value) { return value != null && Double.isFinite(value) && value > 0d; }

    private OrderPlacementResult rejected(String reason, Double attemptedPrice) {
        return OrderPlacementResult.builder().success(false).status("Rejected").attemptedPrice(attemptedPrice).rejectionReason(reason).build();
    }

    private OrderPlacementResult executeSharekhanOrder(TriggeredTradeSetupEntity trade,
                                                       BrokerContext context,
                                                       double price,
                                                       String transactionType,
                                                       String requestType,
                                                       Double triggerPrice) {
        boolean exitOrder = transactionType.equals(TradeSide.isShort(trade) ? "B" : "S");
        boolean covered = org.com.sharekhan.coveredcall.CoveredCallRules.owns(trade.getSource());
        boolean appNg = org.com.sharekhan.appng.AppNgTrading.owns(trade.getSource());
        var now = java.time.LocalDateTime.now(orderClock);
        if (appNg && (!"MX".equalsIgnoreCase(trade.getExchange())
                || !org.com.sharekhan.strategy.mcx.NaturalGasSession.appMarketOpen(now)))
            return rejected("app_ng orders require an open MCX session", price);
        if (TradeSide.isShort(trade) && !covered && (!Boolean.TRUE.equals(trade.getIntraday()) || !java.util.Set.of("NC", "BC").contains(trade.getExchange())))
            return rejected("Cash shorts must be intraday", price);
        if (!exitOrder && org.com.sharekhan.strategy.mcx.NaturalGasSession.owns(trade.getSource())
                && !org.com.sharekhan.strategy.mcx.NaturalGasSession.entryAllowed(java.time.LocalDateTime.now(orderClock)))
            return rejected("MCX Natural Gas entry window has closed", price);
        try {
            String accessToken = orderToken(trade, context);
            if (requiresScopedSession(trade) && !StringUtils.hasText(accessToken))
                return rejected("Scoped Sharekhan account session unavailable", price);
            SharekhanConnect sharekhanConnect = createClient(context.getApiKey(), accessToken);

            BigDecimal tickSize = instrumentTickSize(trade.getScripCode(), trade.getExchange());
            price = normaliseBigTradePlusPrice(price, tickSize);
            if (triggerPrice != null && triggerPrice > 0d) {
                boolean sell = "S".equalsIgnoreCase(transactionType);
                triggerPrice = alignBigTradePlusTrigger(triggerPrice, tickSize, sell);
                price = sell ? Math.min(price, triggerPrice) : Math.max(price, triggerPrice);
            }
            OrderParams order = new OrderParams();
            order.customerId = context.getCustomerId();
            order.scripCode = trade.getScripCode();
            order.tradingSymbol = trade.getSymbol();
            order.exchange = trade.getExchange();
            order.transactionType = transactionType;
            order.quantity = trade.getQuantity();
            order.price = String.valueOf(price);
            if (triggerPrice != null) {
                order.triggerPrice = String.valueOf(triggerPrice);
            }
            order.orderType = "NORMAL";
            order.productType = covered ? "INVESTMENT" : TradeSide.isShort(trade) ? "BIGTRADE" : "INVESTMENT";
            if (!exitOrder) trade.setBrokerExecutionProduct(order.productType);
            else if (trade.getBrokerExecutionProduct() != null) order.productType = trade.getBrokerExecutionProduct();
            order.instrumentType = trade.getInstrumentType();
            
            if (trade.getStrikePrice() != null) {
                order.strikePrice = String.valueOf(trade.getStrikePrice());
            } else {
                order.strikePrice = null;
            }
            
            order.optionType = (trade.getOptionType() != null && !trade.getOptionType().isBlank()) ? trade.getOptionType() : null;
            order.expiry = (trade.getExpiry() != null && !trade.getExpiry().isBlank()) ? trade.getExpiry() : null;
            order.requestType = requestType;
            order.afterHour = ShareKhanOrderUtil.isAfterHours(trade, now) ? "Y" : "N";
            order.validity = "GFD";
            order.rmsCode = "ANY";
            order.disclosedQty = 0L;
            order.channelUser = context.getClientCode();

            String unknownHandle="SK-UNKNOWN-"+context.getBrokerCredentialsId()+"-"+trade.getId()+"-1";
            if(exitOrder) {
                if(trade.getId()==null || context.getBrokerCredentialsId()==null)throw new IllegalArgumentException("Persist owned exit before submission");
                if(exitSubmissions!=null) {
                    org.com.sharekhan.service.BrokerExitSubmissionStore.Claim claim;
                    try { claim=exitSubmissions.claim(trade.getId(),context.getBrokerCredentialsId()); }
                    catch(Exception contention) {
                        try {return unknownExit(exitSubmissions.existing(trade.getId(),context.getBrokerCredentialsId()).map(c->c.handle()).orElse(unknownHandle),price);}
                        catch(Exception unavailable) {return unknownExit(unknownHandle,price);}
                    }
                    unknownHandle=claim.handle();
                    if(!claim.send())return unknownExit(unknownHandle,price);
                }
            }
            // A lost exit acknowledgement is ambiguous delivery, never permission for another exit order.
            JSONObject response = null;
            String orderId = null;
            final int maxAttempts = appNg || covered || exitOrder || TradeSide.isShort(trade) ? 1 : 3;
            long[] backoffMs = new long[]{300L, 700L, 1500L};
            String stage = exitOrder
                    ? "EXIT"
                    : triggerPrice != null ? "ENTRY_TRIGGER" : "ENTRY";

            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                long attemptStartedAt = System.nanoTime();
                try {
                    log.info("{}_BROKER_ATTEMPT | tradeId={} | symbol={} | attempt={} | requestType={} | transactionType={} | attemptedPrice={} | triggerPrice={} | afterHour={}",
                            stage, trade.getId(), trade.getSymbol(), attempt, requestType, transactionType, price, order.triggerPrice, order.afterHour);
                    response = SharekhanConsoleSilencer.call(() -> sharekhanConnect.placeOrder(order));
                } catch (Exception e) {
                    log.warn("{}_BROKER_ATTEMPT_FAILED | tradeId={} | attempt={} | attemptedPrice={} | triggerPrice={} | elapsedMs={} | reason={}",
                            stage, trade.getId(), attempt, price, order.triggerPrice, elapsedMillis(attemptStartedAt), e.getMessage());
                }

                JSONObject d = response == null ? null : response.optJSONObject("data");
                if (d != null) {
                    String respOrderId = d.optString("orderId", d.optString("orsOrderId", null));
                    if (isUsableOrderId(respOrderId)) {
                        orderId = respOrderId;
                        long sdkHttpMs = elapsedMillis(attemptStartedAt);
                        log.info("{}_BROKER_ATTEMPT_ACCEPTED | tradeId={} | attempt={} | attemptedPrice={} | orderId={} | sdkHttpMs={} | totalMs={}",
                                stage, trade.getId(), attempt, price, orderId, sdkHttpMs, sdkHttpMs);
                        break;
                    }
                }

                log.warn("{}_BROKER_ATTEMPT_NO_ORDER_ID | tradeId={} | attempt={} | attemptedPrice={} | elapsedMs={}",
                        stage, trade.getId(), attempt, price, elapsedMillis(attemptStartedAt));

                if (attempt < maxAttempts) {
                    try { Thread.sleep(backoffMs[Math.min(attempt-1, backoffMs.length-1)]); } catch (InterruptedException ignored) {}
                }
            }

            if (orderId == null) {
                if (appNg) {
                    log.warn("APP_NG_SHAREKHAN_NO_ORDER_ID | requestId={} | tradeId={} | response={}", trade.getTriggerRequestId(), trade.getId(),
                            safeBracketLog(response == null ? null : response.toString(), accessToken, context.getApiKey(),
                                    context.getClientCode(), String.valueOf(context.getCustomerId())));
                    if (exitOrder) return unknownExit(unknownHandle, price);
                    return appNgMissingOrderId(response, price, accessToken, context.getApiKey(),
                            context.getClientCode(), String.valueOf(context.getCustomerId()));
                }
                if(exitOrder)return unknownExit(unknownHandle,price);
                String reason = "Broker did not return orderId after retries";
                if (response != null) {
                    String msg = response.optString("message", "");
                    if (!msg.isBlank()) reason = msg;
                }
                return OrderPlacementResult.builder()
                        .success(false)
                        .rejectionReason(reason)
                        .attemptedPrice(price)
                        .status("Rejected")
                        .build();
            }

            if(exitOrder && exitSubmissions!=null) {
                try { exitSubmissions.accepted(unknownHandle,orderId); }
                catch(Exception bookkeeping) {log.warn("Exit acknowledged; submission metadata requires reconciliation for trade {}",trade.getId());}
            }
            // Check for immediate execution details
            String status = "Pending";
            Double executedPrice = null;
            Double pnl = null;
            
            if (response.has("data")) {
                JSONObject d = response.getJSONObject("data");
                String respStatus = d.optString("orderStatus", "");
                if (ShareKhanOrderUtil.isFullyExecutedStatus(respStatus)) {
                    status = "Fully Executed";
                    String avgPrice = d.optString("avgPrice", "").trim();
                    if (!avgPrice.isBlank()) {
                        try { executedPrice = Double.parseDouble(avgPrice); } catch (Exception ignored) {}
                    }
                    
                    // Calculate signed P&L only for a confirmed exit fill.
                    if (exitOrder && executedPrice != null) {
                        Double entryPriceForPnl = resolveEntryPriceForPnl(trade);
                        if (entryPriceForPnl != null) {
                            pnl = TradeSide.sign(trade) * (executedPrice - entryPriceForPnl) * trade.getQuantity();
                        }
                    }
                }
            }

            return OrderPlacementResult.builder()
                    .success(true)
                    .orderId(orderId)
                    .status(status)
                    .attemptedPrice(price)
                    .executedPrice(executedPrice)
                    .pnl(pnl)
                    .build();

        } catch (Exception e) {
            log.error("Error executing Sharekhan order", e);
            return OrderPlacementResult.builder()
                    .success(false)
                    .rejectionReason("Exception: " + e.getMessage())
                    .attemptedPrice(price)
                    .status("Rejected")
                    .build();
        }
    }

    private static boolean requiresScopedSession(TriggeredTradeSetupEntity trade) {
        return org.com.sharekhan.coveredcall.CoveredCallRules.owns(trade.getSource())
                || org.com.sharekhan.appng.AppNgTrading.owns(trade.getSource());
    }

    private static OrderPlacementResult appNgMissingOrderId(JSONObject response, double price, String... secrets) {
        var data = response == null ? null : response.optJSONObject("data");
        int status = response == null ? 0 : response.optInt("status");
        String orderStatus = data == null ? "" : data.optString("orderStatus");
        String detail = data == null ? "" : data.optString("rejectReason", data.optString("errormsg", ""));
        if (!StringUtils.hasText(detail) && response != null) detail = response.optString("errormsg", response.optString("message"));
        if (orderStatus.toLowerCase(java.util.Locale.ROOT).contains("reject")
                || (Set.of(400, 401, 403, 422).contains(status) && StringUtils.hasText(detail)
                    && !"Failed To Place Order".equalsIgnoreCase(detail.trim()))) {
            String safe = detail.replaceAll("[\r\n\t]+", " ").strip();
            for (String secret : secrets) {
                if (StringUtils.hasText(secret) && secret.length() > 3) safe = safe.replace(secret, "[redacted]");
            }
            if (safe.length() > 190) safe = safe.substring(0, 190);
            return OrderPlacementResult.builder().success(false).status("Rejected").attemptedPrice(price)
                    .rejectionReason(safe.isBlank() ? "Sharekhan rejected the order" : safe)
                    .definitiveBrokerRejection(true).build();
        }
        return OrderPlacementResult.builder().success(false).status("Pending").attemptedPrice(price)
                .reconciliationRequired(true)
                .rejectionReason("Sharekhan returned no order ID; review the broker order book before resubmitting.").build();
    }

    private static OrderPlacementResult unknownExit(String handle,double price) {
        return OrderPlacementResult.builder().success(true).orderId(handle).status("Pending").attemptedPrice(price)
                .rejectionReason("Sharekhan exit delivery requires reconciliation; no replacement submitted").build();
    }

    private long elapsedMillis(long startedAtNanos) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
    }

    private boolean isUsableOrderId(String orderId) {
        if (orderId == null || orderId.isBlank()) {
            return false;
        }
        String normalized = orderId.trim();
        return !"0".equals(normalized)
                && !"NA".equalsIgnoreCase(normalized)
                && !"null".equalsIgnoreCase(normalized);
    }

    private Double resolveEntryPriceForPnl(TriggeredTradeSetupEntity trade) {
        if (trade == null) {
            return null;
        }
        if (trade.getActualEntryPrice() != null) {
            return trade.getActualEntryPrice();
        }
        if (usesSpotReference(trade)) {
            log.warn("Cannot compute PnL for spot-referenced trade {} because actualEntryPrice is missing. entryPrice={} is a reference price.",
                    trade.getId(), trade.getEntryPrice());
            return null;
        }
        return trade.getEntryPrice();
    }

    private boolean usesSpotReference(TriggeredTradeSetupEntity trade) {
        return Boolean.TRUE.equals(trade.getUseSpotForEntry())
                || Boolean.TRUE.equals(trade.getUseSpotForSl())
                || Boolean.TRUE.equals(trade.getUseSpotForTarget())
                || Boolean.TRUE.equals(trade.getUseSpotPrice());
    }
}
