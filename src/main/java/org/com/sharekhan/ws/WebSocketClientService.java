package org.com.sharekhan.ws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.websocket.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.auth.TokenStoreService;
import org.com.sharekhan.cache.LtpCacheService;
import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.ws.QuotePayloadParser.BidAsk;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.enums.Broker;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.com.sharekhan.service.PriceTriggerService;
import org.com.sharekhan.service.ScripExecutorManager;
import org.com.sharekhan.service.TradeExecutionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@ClientEndpoint
@RequiredArgsConstructor
public class WebSocketClientService  {

    private final TokenStoreService tokenStoreService;
    private final org.com.sharekhan.util.CryptoService cryptoService;
    private final PriceTriggerService priceTriggerService;
    private final TradeExecutionService tradeExecutionService;
    private final WebSocketConnector webSocketConnector;
    private final LtpWebSocketHandler ltpWebSocketHandler;
    private final WebSocketSubscriptionHelper webSocketSubscriptionHelper;
    private final QuoteCacheService quoteCacheService;
    private Session session;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private final Set<String> subscribedScrips = ConcurrentHashMap.newKeySet();
    @Autowired
    private final LtpCacheService ltpCacheService;
    private final ApplicationEventPublisher eventPublisher;

    @Autowired
    private  ScripExecutorManager scripExecutorManager;

    @Autowired
    private org.com.sharekhan.repository.ScriptMasterRepository scriptMasterRepository;

    // Cache for scripCode -> ScriptMasterEntity to avoid DB hits on every tick
    private final Map<Integer, ScriptMasterEntity> scriptMasterCache = new ConcurrentHashMap<>();

    // 🧠 Cache to track active subscriptions (e.g., NC2885, NF42120, etc.)
    private final Set<String> activeLtpSubscriptions = ConcurrentHashMap.newKeySet();

    @Autowired
    private TriggeredTradeSetupRepository triggeredTradeSetupRepository;

    public void connect() {
        try {
            // Prefer the first non-expired token for SHAREKHAN: global, per-customer in-memory, then persisted latest
            TokenStoreService.TokenInfo tokenInfo = tokenStoreService.getFirstNonExpiredTokenInfo(Broker.SHAREKHAN);
            
            if (tokenInfo == null || tokenInfo.getToken() == null || tokenInfo.getToken().isBlank()) {
                log.warn("⚠️ No valid access token available for SHAREKHAN websocket connection. Skipping connect; will retry on scheduled reconnects.");
                return;
            }
            
            String accessToken = tokenInfo.getToken();
            String apiKey = tokenInfo.getApiKey();
            
            if (apiKey == null || apiKey.isBlank()) {
                 log.warn("⚠️ No valid API Key available for SHAREKHAN websocket connection. Skipping connect.");
                 return;
            }

            URI wsUri = connectionUri(accessToken,apiKey,cryptoService);
            WebSocketContainer container = ContainerProvider.getWebSocketContainer();
            container.connectToServer(this, wsUri);

        } catch (Exception e) {
            log.warn("SHAREKHAN_WS_CONNECT_FAILED | type={}", e.getClass().getSimpleName());
        }
    }

    static URI connectionUri(String accessToken,String storedApiKey,org.com.sharekhan.util.CryptoService crypto){
        String apiKey;
        try{apiKey=crypto.decrypt(storedApiKey);}catch(RuntimeException legacyPlaintext){apiKey=storedApiKey;}
        if(apiKey==null||apiKey.isBlank()||accessToken==null||accessToken.isBlank())throw new IllegalArgumentException("Existing Sharekhan stream credentials required");
        return URI.create("wss://stream.sharekhan.com/skstream/api/stream?ACCESS_TOKEN="
                +java.net.URLEncoder.encode(accessToken,java.nio.charset.StandardCharsets.UTF_8)+"&API_KEY="
                +java.net.URLEncoder.encode(apiKey,java.nio.charset.StandardCharsets.UTF_8));
    }

    @OnOpen
    public void onOpen(Session session) {
        log.info("✅ Connected to Sharekhan WebSocket");
        eventPublisher.publishEvent(new org.com.sharekhan.strategy.mcx.NaturalGasLiveCandles.StreamInterrupted());
        webSocketSubscriptionHelper.connectionLost();
        this.session = session;
        webSocketConnector.setSession(session);
        
        // Reset subscription helper state on new connection to ensure we re-subscribe correctly
        webSocketSubscriptionHelper.reset();

        if(!sendSubscribeMessage()) {
            webSocketConnector.clearSession(session);
            try {session.close();}catch(Exception failure){log.warn("Unable to close uninitialized websocket: {}",failure.getClass().getSimpleName());}
            return;
        }
        webSocketSubscriptionHelper.restoreOwnedLtpFeeds();
        tradeExecutionService.subscribeForOpenTrades();
        eventPublisher.publishEvent(new org.com.sharekhan.monitoring.BrokerOrderHintEvent("Sharekhan",null));
    }



    private boolean sendSubscribeMessage() {
        String subscribeMsg = "{\"action\":\"subscribe\",\"key\":[\"feed\",\"ack\"],\"value\":[\"\"]}";
        boolean sent=webSocketConnector.trySend(subscribeMsg);
        // NOTE: Per-customer ACK subscriptions will be created when trades are placed.
        log.info("Initial websocket subscription frame sent={}",sent);
        return sent;
    }


    public void subscribeLTP(String scripCode) {
        if (!isConnected()) return;
        if (subscribedScrips.contains(scripCode)) return;

        String feedMsg = String.format("{\"action\":\"feed\",\"key\":[\"ltp\"],\"value\":[\"%s\"]}", scripCode);
        webSocketConnector.send(feedMsg);
        subscribedScrips.add(scripCode);
        log.info("📡 Subscribed to LTP for {}", scripCode);
    }

    @OnMessage
    public void onMessage(String message) {
        if ("heartbeat".equalsIgnoreCase(message)) {
            log.debug("💓 Heartbeat received");
            return;
        } else {
            // keep a lightweight debug entry; avoid printing full raw message which is noisy
            log.debug("WebSocket message received (type will be inspected)");
        }
        try {
            JsonNode json = OBJECT_MAPPER.readTree(message);
            if (json.has("message") && "feed".equalsIgnoreCase(json.get("message").asText())) {
                for(JsonNode row:feedRows(json.get("data")))processFeed(row,json.path("timestamp").asText(null));
            } else if ("indices".equalsIgnoreCase(json.path("message").asText())) {
                // Sharekhan sends the initial snapshot as "feed" and ongoing index updates as "indices".
                for (JsonNode row : feedRows(json.get("data"))) {
                    if (validIndexUpdate(row)) processFeed(row, json.path("timestamp").asText(null));
                }
            } else if (json.has("message")  && "ack".equalsIgnoreCase(json.get("message").asText()) ) {
                JsonNode data = json.get("data");
                if (data == null) {
                    log.debug("ACK received with empty data");
                } else {
                    String orderId = data.has("SharekhanOrderID") ? data.get("SharekhanOrderID").asText() : "";
                    String ackState = data.has("AckState") ? data.get("AckState").asText() : "";
                    if(!orderId.isBlank())eventPublisher.publishEvent(
                        new org.com.sharekhan.monitoring.BrokerOrderHintEvent("Sharekhan",orderId));

                }
             }
         } catch (Exception e) {
            log.error("❌ Failed to parse WebSocket message", e);
         }
    }

    private static boolean validIndexUpdate(JsonNode row) {
        int code = row.path("scripCode").asInt(-1);
        String exchange = QuotePayloadParser.exchange(row);
        if (!row.path("scripCode").asText().equals(Integer.toString(code))
                || exchange == null || !org.com.sharekhan.appng.AppInstrument.indexFeed(code, exchange)
                || (row.has("idxCode") && !row.path("idxCode").asText().equals(Integer.toString(code)))) return false;
        double price = row.path("ltp").asDouble(Double.NaN);
        if (!Double.isFinite(price) || price <= 0) return false;
        if (row.has("lastUpdTime")) {
            long now = java.time.Instant.now().getEpochSecond();
            long updated = row.path("lastUpdTime").asLong(-1);
            if (updated < now - 15 || updated > now + 2) return false;
        }
        return true;
    }

    static java.util.List<JsonNode> feedRows(JsonNode data){
        if(data==null)return java.util.List.of();
        if(data.isObject())return java.util.List.of(data);
        java.util.List<JsonNode> rows=new java.util.ArrayList<>();
        if(data.isArray())for(JsonNode row:data)if(row.isObject())rows.add(row);
        return rows;
    }

    private void processFeed(JsonNode data,String providerTimestamp){
        // Try various common field names for scripCode and ltp.
        Integer scripCode = extractFirstInt(data,
                "scripCode", "ScripCode", "scripcode", "scrip_code",
                "scrip", "token", "instrumentToken", "instrument_token");

        // ltp may be number or string under 'ltp' or 'last_price' or 'lastPrice'
        Double ltp = extractFirstDouble(data, "ltp", "LTP", "last_price", "lastPrice", "lastTradedPrice");
        BidAsk bidAsk = QuotePayloadParser.extractBestBidAsk(data);
        Double bestBid = bidAsk.bid();
        Double bestAsk = bidAsk.ask();

        if (scripCode == null || scripCode == 0) {
            log.debug("Feed message missing scripCode");
        } else if (ltp == null && bestBid == null && bestAsk == null) {
            log.debug("Feed message for {} missing price fields", scripCode);
        } else {
            boolean depthLogged = false;
            JsonNode depthNode = data.get("depth");
            if (depthNode != null && !depthNode.isNull()) {
                depthLogged = logDepthPayload(scripCode, bestBid, bestAsk, depthNode);
            }
            if ((bestBid == null || bestAsk == null) && !depthLogged) {
                logQuotePayload(scripCode, bestBid, bestAsk, data);
            }
            if ((bestBid != null || bestAsk != null) && log.isDebugEnabled()) {
                log.debug("Depth update - scripCode={} bid={} ask={} ltp={}",
                        scripCode,
                        bestBid != null ? bestBid : "NA",
                        bestAsk != null ? bestAsk : "NA",
                        ltp != null ? ltp : "NA");
            }
            // Independent collector; quote ingestion/order monitoring must survive a persistence error.
            try {
                eventPublisher.publishEvent(new org.com.sharekhan.strategy.mcx.NaturalGasLiveCandles.Tick(data,java.time.Instant.now(),providerTimestamp));
            } catch (Exception collectorError) {
                log.warn("MCX live candle observation failed for scrip {} ({})",scripCode,collectorError.getClass().getSimpleName());
            }
            var quantities=QuotePayloadParser.extractQuantities(data,bidAsk);
            String exchange = QuotePayloadParser.exchange(data);
            processLtpUpdate(scripCode, ltp, bestBid, bestAsk, exchange, quantities.bid(), quantities.ask());
            if (ltp != null && org.com.sharekhan.appng.AppInstrument.indexFeed(scripCode, exchange)) {
                eventPublisher.publishEvent(new org.com.sharekhan.appng.AppChartData.Tick(scripCode, ltp, java.time.Instant.now()));
            }
            eventPublisher.publishEvent(new org.com.sharekhan.appng.AppNgStream.QuoteChanged(scripCode));
        }
    }

    private boolean logDepthPayload(Integer scripCode,
                                    Double bestBid,
                                    Double bestAsk,
                                    JsonNode depthNode) {
        if (depthNode == null || depthNode.isNull()) {
            return false;
        }

        String reason;
        if (bestBid == null && bestAsk == null) {
            reason = "BID_AND_ASK_MISSING";
        } else if (bestBid == null) {
            reason = "BID_MISSING";
        } else if (bestAsk == null) {
            reason = "ASK_MISSING";
        } else {
            // Both sides present – avoid noisy logs unless debug is enabled.
            if (log.isDebugEnabled()) {
                log.debug("Depth payload for {}: {}", scripCode, depthNode);
            }
            return false;
        }

        log.debug("Depth raw payload - scripCode={} reason={} depth={}",
                scripCode,
                reason,
                depthNode);
        return true;
    }

    private void logQuotePayload(Integer scripCode,
                                 Double bestBid,
                                 Double bestAsk,
                                 JsonNode payload) {
        if (payload == null || payload.isNull()) {
            return;
        }

        String reason;
        if (bestBid == null && bestAsk == null) {
            reason = "BID_AND_ASK_MISSING";
        } else if (bestBid == null) {
            reason = "BID_MISSING";
        } else if (bestAsk == null) {
            reason = "ASK_MISSING";
        } else {
            return;
        }

        log.debug("Quote raw payload - scripCode={} reason={} payload={}",
                scripCode,
                reason,
                payload);
    }

    private Double extractFirstDouble(JsonNode data, String... fields) {
        if (data == null) {
            return null;
        }
        for (String field : fields) {
            if (!data.has(field)) {
                continue;
            }
            JsonNode node = data.get(field);
            if (node == null || node.isNull()) {
                continue;
            }
            if (node.isNumber()) {
                return node.asDouble();
            }
            if (node.isTextual()) {
                try {
                    return Double.parseDouble(node.asText());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    private Integer extractFirstInt(JsonNode data, String... fields) {
        if (data == null) {
            return null;
        }
        for (String field : fields) {
            if (!data.has(field)) {
                continue;
            }
            JsonNode node = data.get(field);
            if (node == null || node.isNull()) {
                continue;
            }
            if (node.canConvertToInt()) {
                return node.asInt();
            }
            if (node.isTextual()) {
                String value = node.asText();
                if (value != null) {
                    value = value.replaceAll("[^0-9]", "");
                }
                if (value == null || value.isBlank()) {
                    continue;
                }
                try {
                    return Integer.parseInt(value);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    public void processLtpUpdate(Integer scripCode, Double ltp) {
        processLtpUpdate(scripCode, ltp, null, null);
    }

    public void processLtpUpdate(Integer scripCode, Double ltp, Double bestBid, Double bestAsk) {
        processLtpUpdate(scripCode, ltp, bestBid, bestAsk, null);
    }

    private void processLtpUpdate(Integer scripCode, Double ltp, Double bestBid, Double bestAsk, String feedExchange) {
        processLtpUpdate(scripCode,ltp,bestBid,bestAsk,feedExchange,null,null);
    }
    private void processLtpUpdate(Integer scripCode, Double ltp, Double bestBid, Double bestAsk, String feedExchange,Double bidQuantity,Double askQuantity) {
        final int sc = scripCode;
        final Double lv = ltp;

        if (lv != null) {
            log.debug("LTP tick received - scripCode={}, ltp={}", sc, lv);
            try {
                ltpCacheService.updateSharekhanWebSocketLtp(sc, lv);
            } catch (Exception e) {
                log.warn("Failed to update LTP cache for {}: {}", sc, e.getMessage());
            }
        }

        try {
            quoteCacheService.recordQuote(sc, bestBid, bestAsk, lv,"SHAREKHAN_WS",feedExchange,"scrip:"+sc,bidQuantity,askQuantity);
            if(lv!=null&&Double.isFinite(lv)&&lv>0) {
                String exchange=switch(java.util.Objects.toString(feedExchange,"").toUpperCase(java.util.Locale.ROOT)) {
                    case "NSE" -> "NC";case "BSE" -> "BC";case "NFO" -> "NF";case "BFO" -> "BF";default -> feedExchange;
                };
                if(exchange!=null)webSocketSubscriptionHelper.recordLtpReceived(exchange+sc,java.time.Instant.now());
            }
        } catch (Exception e) {
            log.warn("Failed to record quote snapshot for {}: {}", sc, e.getMessage());
        }

        double callbackPrice = lv != null ? lv
                : bestAsk != null ? bestAsk
                : bestBid != null ? bestBid
                : 0d;

        if (callbackPrice > 0) {
            try {
                scripExecutorManager.submitTriggerTask(sc, () -> priceTriggerService.evaluatePriceTrigger(sc, callbackPrice));
            } catch (Exception e) {
                log.error("Failed to submit trigger task for scrip {}: {}", sc, e.getMessage(), e);
            }

            try {
                scripExecutorManager.submitMonitorTask(sc, () -> priceTriggerService.monitorOpenTrades(sc, callbackPrice));
            } catch (Exception e) {
                log.error("Failed to submit monitor task for scrip {}: {}", sc, e.getMessage(), e);
            }
        }

        Double broadcastPrice = lv != null ? lv : callbackPrice;

        try {
            ScriptMasterEntity script = scriptMasterCache.get(sc);
            if (script == null && !scriptMasterCache.containsKey(sc)) {
                script = scriptMasterRepository.findByScripCode(sc);
                if (script != null) {
                    scriptMasterCache.put(sc, script);
                }
            }

            String instrument = null;
            String exchange = null;
            if (script != null) {
                instrument = script.getTradingSymbol();
                exchange = script.getExchange();

                if ("NC".equalsIgnoreCase(exchange)) exchange = "NSE";
                else if ("BC".equalsIgnoreCase(exchange)) exchange = "BSE";
                else if ("NF".equalsIgnoreCase(exchange)) exchange = "NFO";
                else if ("BF".equalsIgnoreCase(exchange)) exchange = "BFO";
            }
            if (broadcastPrice != null) {
                ltpWebSocketHandler.broadcastLtp(sc, broadcastPrice, instrument, exchange);
            }
        } catch (Exception e) {
            log.warn("Failed to broadcast quote to frontend for {}: {}", sc, e.getMessage());
        }
    }

    public void close() {
        try {
            Session closing=this.session;
            if(closing!=null && webSocketConnector.clearSession(closing))webSocketSubscriptionHelper.connectionLost();
            if (closing != null && closing.isOpen()) {
                closing.close();
                log.info("🔌 WebSocket session closed.");
            }
        } catch (IOException e) {
            log.warn("SHAREKHAN_WS_CLOSE_FAILED | type={}",e.getClass().getSimpleName());
        }
    }

//    @Override
//    public void subscribeToScrip(String feedKey) {
//        if (session == null || !session.isOpen()) return;
//
//        if (activeLtpSubscriptions.contains(feedKey)) {
//            log.debug("⚠️ Already subscribed to feed: {}", feedKey);
//            return;
//        }
//
//        ObjectNode payload = OBJECT_MAPPER.createObjectNode();
//        payload.put("action", "feed");
//        payload.putArray("key").add("ltp");
//        payload.putArray("value").add(feedKey);
//
//        session.getAsyncRemote().sendText(payload.toString());
//        activeLtpSubscriptions.add(feedKey);
//        log.info("📡 Subscribed to LTP for scrip: {}", feedKey);
//    }
//
//    @Override
//    public void unsubscribeFromScrip(String feedKey) {
//        if (session == null || !session.isOpen()) return;
//
//        if (!activeLtpSubscriptions.contains(feedKey)) {
//            log.debug("⚠️ Not currently subscribed to feed: {}", feedKey);
//            return;
//        }
//
//        ObjectNode payload = OBJECT_MAPPER.createObjectNode();
//        payload.put("action", "unsubscribe");
//        payload.putArray("key").add("ltp");
//        payload.putArray("value").add(feedKey);
//
//        session.getAsyncRemote().sendText(payload.toString());
//        activeLtpSubscriptions.remove(feedKey);
//        log.info("🔌 Unsubscribed from LTP feed: {}", feedKey);
//    }

    public boolean isSubscribed(String feedKey) {
        return activeLtpSubscriptions.contains(feedKey);
    }

//    @Override
//    public void subscribeToAck(String customerId) {
//        if (session == null || !session.isOpen()) return;
//
//        ObjectNode payload = OBJECT_MAPPER.createObjectNode();
//        payload.put("action", "ack");
//        payload.putArray("key").add("");
//        payload.putArray("value").add(customerId);
//
//        session.getAsyncRemote().sendText(payload.toString());
//        log.info("📡 Subscribed to ACK for customer {}", customerId);
//    }



    @OnError
    public void onError(Session session, Throwable thr) {
        if(session!=null&&session!=this.session)return;
        if(session!=null&&webSocketConnector.clearSession(session)) {
            webSocketSubscriptionHelper.connectionLost();
            try {session.close();}catch(Exception failure){log.warn("Unable to close failed websocket: {}",failure.getClass().getSimpleName());}
        }
        eventPublisher.publishEvent(new org.com.sharekhan.strategy.mcx.NaturalGasLiveCandles.StreamInterrupted());
        log.warn("SHAREKHAN_WS_ERROR | type={}",thr.getClass().getSimpleName());
    }


    public boolean isConnected() {
        return webSocketConnector.isConnected();
    }

    @OnClose
    public void onClose(Session session, CloseReason closeReason) {
        if(session!=this.session)return;
        if(webSocketConnector.clearSession(session))webSocketSubscriptionHelper.connectionLost();
        eventPublisher.publishEvent(new org.com.sharekhan.strategy.mcx.NaturalGasLiveCandles.StreamInterrupted());
        log.warn("SHAREKHAN_WS_CLOSED | code={}",closeReason.getCloseCode().getCode());

        LocalTime now = LocalTime.now(ZoneId.of("Asia/Kolkata"));
        if (!now.isBefore(LocalTime.of(9, 10)) && !now.isAfter(LocalTime.of(15, 35))) {
            log.info("🔁 Within trading hours. Attempting immediate reconnect...");
            try {
                Thread.sleep(5000); // brief pause before reconnecting
                this.connect();
            } catch (Exception e) {
                log.warn("SHAREKHAN_WS_RECONNECT_FAILED | type={}",e.getClass().getSimpleName());
            }
        }
    }
}
