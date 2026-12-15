package org.com.sharekhan.util;

import com.sharekhan.SharekhanConnect;
import com.sharekhan.http.exceptions.SharekhanAPIException;
import com.sharekhan.model.OrderParams;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.json.JSONObject;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Locale;

public class ShareKhanOrderUtil {

    /** A non-null error payload is not an order-modification acknowledgement. */
    public static boolean isModifyAccepted(JSONObject response, String expectedOrderId) {
        if (response == null || expectedOrderId == null) return false;
        String status = response.optString("status", "").trim();
        if (!status.isEmpty() && !"200".equals(status)) return false;
        if (!response.optString("error", "").isBlank()
                || !response.optString("errormsg", "").isBlank()) return false;
        JSONObject data = response.optJSONObject("data");
        if (data == null || !data.optString("errormsg", "").isBlank()) return false;
        String orderStatus = data.optString("orderStatus", "").toLowerCase(Locale.ROOT);
        if (orderStatus.contains("reject") || orderStatus.contains("cancel")) return false;
        String orderId = data.optString("orderId", data.optString("orsOrderId", ""));
        return expectedOrderId.equals(orderId);
    }

    public static boolean isFullyExecutedStatus(String rawStatus) {
        String normalized = normalizeOrderStatus(rawStatus);
        if (normalized.isBlank() || isPartiallyExecutedStatus(normalized)) {
            return false;
        }
        return normalized.contains("fully") && normalized.contains("executed");
    }

    public static boolean isPartiallyExecutedStatus(String rawStatus) {
        String normalized = normalizeOrderStatus(rawStatus);
        return normalized.contains("partial") && normalized.contains("executed");
    }

    private static String normalizeOrderStatus(String rawStatus) {
        if (rawStatus == null) {
            return "";
        }
        return rawStatus.trim()
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    public static boolean isAfterHours() {
        return isAfterHours(LocalTime.now(ZoneId.of("Asia/Kolkata")));
    }

    private static boolean isAfterHours(LocalTime now) {
        // 5 PM to 9 PM
        boolean evening = !now.isBefore(LocalTime.of(17, 0)) && !now.isAfter(LocalTime.of(21, 0));
        // 11 PM to 8:58 AM
        boolean night = !now.isBefore(LocalTime.of(23, 0));
        boolean morning = !now.isAfter(LocalTime.of(8, 58));

        return evening || night || morning;
    }

    /** Natural Gas orders must never silently turn into next-session AMO orders. */
    public static boolean isAfterHours(TriggeredTradeSetupEntity trade) {
        return isAfterHours(trade, java.time.LocalDateTime.now(ZoneId.of("Asia/Kolkata")));
    }

    public static boolean isAfterHours(TriggeredTradeSetupEntity trade, LocalDateTime now) {
        if (trade != null && org.com.sharekhan.appng.AppNgTrading.owns(trade.getSource())) {
            if (!"MX".equalsIgnoreCase(trade.getExchange()) || !org.com.sharekhan.strategy.mcx.NaturalGasSession.appMarketOpen(now))
                throw new IllegalStateException("app_ng orders require an open MCX session");
            return false;
        }
        if (trade != null && org.com.sharekhan.strategy.mcx.NaturalGasSession.owns(trade.getSource())) {
            if (!"MX".equalsIgnoreCase(trade.getExchange()) || !org.com.sharekhan.strategy.mcx.NaturalGasSession.marketOpen(now))
                throw new IllegalStateException("Natural Gas orders require the 09:00-23:30 IST MCX session");
            return false;
        }
        return isAfterHours(now.toLocalTime());
    }

    public static JSONObject modifyOrder(SharekhanConnect sharekhanConnect,
                                         TriggeredTradeSetupEntity tradeSetupEntity,
                                         Double orderPrice,
                                         Long customerId,
                                         String channelUser) throws SharekhanAPIException, IOException {
        OrderParams orderParams = new OrderParams();
        if ((TriggeredTradeStatus.EXIT_ORDER_PLACED.equals(tradeSetupEntity.getStatus())
                || TriggeredTradeStatus.TARGET_ORDER_PLACED.equals(tradeSetupEntity.getStatus())
                || TriggeredTradeStatus.EXIT_TRIGGERED.equals(tradeSetupEntity.getStatus()))
                && tradeSetupEntity.getExitOrderId() != null && !tradeSetupEntity.getExitOrderId().isBlank()) {
            orderParams.orderId = tradeSetupEntity.getExitOrderId();
        } else {
            orderParams.orderId = tradeSetupEntity.getOrderId();
        }
        orderParams.customerId = customerId;
        orderParams.scripCode = tradeSetupEntity.getScripCode();
        orderParams.disclosedQty = (long) 0;
        orderParams.validity = "GFD";
        orderParams.quantity = tradeSetupEntity.getQuantity() != null ? tradeSetupEntity.getQuantity().longValue() : 0L;
        orderParams.symbolToken = "1660";
        orderParams.exchange = tradeSetupEntity.getExchange();
        orderParams.orderType ="NORMAL";
        orderParams.tradingSymbol = tradeSetupEntity.getSymbol();
        orderParams.productType = tradeSetupEntity.getBrokerExecutionProduct() != null ? tradeSetupEntity.getBrokerExecutionProduct() : "INVESTMENT"; //(INVESTMENT or (INV), BIGTRADE or (BT), BIGTRADEPLUS or (BT+))
        // Transaction type should match the intent: entry orders are Buys (B), exit modifications must be Sell (S)
        if (TriggeredTradeStatus.EXIT_ORDER_PLACED.equals(tradeSetupEntity.getStatus())
                || TriggeredTradeStatus.TARGET_ORDER_PLACED.equals(tradeSetupEntity.getStatus())) {
            orderParams.transactionType = TradeSide.isShort(tradeSetupEntity) ? "B" : "S";
        } else {
            orderParams.transactionType = TradeSide.isShort(tradeSetupEntity) ? "S" : "B";
        }
        orderParams.price = String.valueOf(orderPrice);
        orderParams.triggerPrice = "0";
        orderParams.rmsCode= "ANY";
        orderParams.afterHour= isAfterHours(tradeSetupEntity) ? "Y" : "N";
        orderParams.channelUser=channelUser; // client/user code from broker credentials
        orderParams.requestType="MODIFY"; //
        orderParams.instrumentType=tradeSetupEntity.getInstrumentType(); //(Future Stocks(FS)/ Future Index(FI)/ Option Index(OI)/ Option Stocks(OS)/ Future Currency(FUTCUR)/ Option Currency(OPTCUR))
        // For NC/BC (equities) these may be null — set only when present to avoid sending the literal "null"
        if (tradeSetupEntity.getStrikePrice() != null) {
            orderParams.strikePrice = String.valueOf(tradeSetupEntity.getStrikePrice());
        } else {
            orderParams.strikePrice = null;
        }
        orderParams.optionType = (tradeSetupEntity.getOptionType() != null && !tradeSetupEntity.getOptionType().isBlank()) ? tradeSetupEntity.getOptionType() : null;
        orderParams.expiry = (tradeSetupEntity.getExpiry() != null && !tradeSetupEntity.getExpiry().isBlank()) ? tradeSetupEntity.getExpiry() : null;
        try {
            return SharekhanConsoleSilencer.call(() -> sharekhanConnect.modifyorder(orderParams));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Sharekhan modifyorder interrupted: " + e.getMessage(), e);
        }
    }

    public static JSONObject cancelOrder(SharekhanConnect sharekhanConnect,
                                         TriggeredTradeSetupEntity tradeSetupEntity,
                                         String orderId,
                                         Long customerId,
                                         String channelUser) throws SharekhanAPIException, IOException {
        return cancelOrder(sharekhanConnect, tradeSetupEntity, orderId, customerId, channelUser, null);
    }

    public static JSONObject cancelOrder(SharekhanConnect sharekhanConnect,
                                         TriggeredTradeSetupEntity tradeSetupEntity,
                                         String orderId, Long customerId, String channelUser,
                                         Double exitLimitPrice) throws SharekhanAPIException, IOException {
        OrderParams orderParams = new OrderParams();
        orderParams.orderId = orderId;
        orderParams.customerId = customerId;
        orderParams.scripCode = tradeSetupEntity.getScripCode();
        orderParams.exchange = tradeSetupEntity.getExchange();
        orderParams.quantity = tradeSetupEntity.getQuantity() != null ? tradeSetupEntity.getQuantity().longValue() : 0L;
        orderParams.tradingSymbol = tradeSetupEntity.getSymbol();
        orderParams.productType = tradeSetupEntity.getBrokerExecutionProduct() != null ? tradeSetupEntity.getBrokerExecutionProduct() : "INVESTMENT";
        if (exitLimitPrice == null) {
            orderParams.transactionType = TradeSide.isShort(tradeSetupEntity) ? "S" : "B";
        } else {
            orderParams.transactionType = TradeSide.isShort(tradeSetupEntity) ? "B" : "S";
            orderParams.price = String.valueOf(exitLimitPrice);
            orderParams.triggerPrice = "0";
            orderParams.disclosedQty = 0L;
            orderParams.rmsCode = "ANY";
        }
        orderParams.orderType = "NORMAL";
        orderParams.validity = "GFD";
        orderParams.afterHour = exitLimitPrice == null && isAfterHours(tradeSetupEntity) ? "Y" : "N";
        orderParams.channelUser = channelUser;
        orderParams.requestType = "CANCEL";
        orderParams.instrumentType = tradeSetupEntity.getInstrumentType();
        if (tradeSetupEntity.getStrikePrice() != null) {
            orderParams.strikePrice = String.valueOf(tradeSetupEntity.getStrikePrice());
        }
        orderParams.optionType = (tradeSetupEntity.getOptionType() != null && !tradeSetupEntity.getOptionType().isBlank())
                ? tradeSetupEntity.getOptionType()
                : null;
        orderParams.expiry = (tradeSetupEntity.getExpiry() != null && !tradeSetupEntity.getExpiry().isBlank())
                ? tradeSetupEntity.getExpiry()
                : null;
        try {
            return SharekhanConsoleSilencer.call(() -> sharekhanConnect.cancelOrder(orderParams));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Sharekhan cancelOrder interrupted: " + e.getMessage(), e);
        }
    }
}
