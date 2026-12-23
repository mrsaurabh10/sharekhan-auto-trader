package org.com.sharekhan.service;

import org.com.sharekhan.util.TradeSide;

import org.com.sharekhan.exception.EntryNotReadyException;
import com.sharekhan.http.exceptions.SharekhanAPIException;
import org.com.sharekhan.appng.AppNgLimitGroup;
import org.com.sharekhan.appng.AppNgTrading;
import org.com.sharekhan.service.broker.SharekhanBrokerService;
import com.sharekhan.model.OrderParams;
import com.sharekhan.SharekhanConnect;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.auth.TokenStoreService;
import org.com.sharekhan.cache.LtpCacheService;
import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.entity.TradeAuditEventEntity;
import org.com.sharekhan.entity.EntryChaseControl;
import org.com.sharekhan.repository.EntryChaseControlRepository;
import org.com.sharekhan.dto.BrokerContext;
import org.com.sharekhan.dto.OrderPlacementResult;
import org.com.sharekhan.dto.TriggerRequest;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.entity.TriggerTradeRequestEntity;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.enums.Broker;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.exception.InvalidTradeRequestException;
import org.com.sharekhan.logging.TradeEventLogger;
import org.com.sharekhan.monitoring.OrderPlacedEvent;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.repository.TriggerTradeRequestRepository;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.service.broker.BrokerService;
import org.com.sharekhan.service.broker.RefusedExitRecovery;
import org.com.sharekhan.service.broker.BrokerServiceFactory;
import org.com.sharekhan.service.broker.ModifiableEntryBrokerService;
import org.com.sharekhan.service.broker.OrderStatusBrokerService;
import org.com.sharekhan.service.broker.TriggerPriceEntryBrokerService;
import org.com.sharekhan.util.CryptoService;
import org.com.sharekhan.util.ShareKhanOrderUtil;
import org.com.sharekhan.util.SharekhanConsoleSilencer;
import org.com.sharekhan.ws.WebSocketSubscriptionHelper;
import org.com.sharekhan.ws.WebSocketSubscriptionService;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.io.IOException;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;


@Service
@RequiredArgsConstructor
@Slf4j
public class TradeExecutionService {
    @Autowired
    private org.com.sharekhan.strategy.nifty.NiftyThreeCandlePaperBroker niftyThreeCandlePaper;
    @Autowired
    private org.com.sharekhan.strategy.adxdmi.AdxDmiPaperBroker adxDmiPaper;

    private static final Duration ORDER_LOCK_TIMEOUT = Duration.ofSeconds(8);
    private static final List<TriggeredTradeStatus> OPTION_FEED_ACTIVE_TRADE_STATUSES = List.of(
            TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION,
            TriggeredTradeStatus.ENTRY_SUBMITTING,
            TriggeredTradeStatus.EXECUTED,
            TriggeredTradeStatus.TARGET_ORDER_PLACED,
            TriggeredTradeStatus.EXIT_TRIGGERED,
            TriggeredTradeStatus.EXIT_ORDER_PLACED,
            TriggeredTradeStatus.EXIT_FAILED);
    private static final List<TriggeredTradeStatus> OPTION_FEED_ACTIVE_REQUEST_STATUSES = List.of(
            TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION,
            TriggeredTradeStatus.ENTRY_SUBMITTING,
            TriggeredTradeStatus.TRIGGERED);
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    private static final LocalTime INTRADAY_ENTRY_CUTOFF = LocalTime.of(15, 20);
    private static final Map<String, String> INDEX_FUTURE_EXCHANGES = Map.of(
            "NIFTY", "NF",
            "BANKNIFTY", "NF",
            "FINNIFTY", "NF",
            "MIDCPNIFTY", "NF",
            "SENSEX", "BF"
    );
    private static final List<DateTimeFormatter> FUTURE_EXPIRY_FORMATS = List.of(
            DateTimeFormatter.ofPattern("dd/MM/uuuu"),
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("dd-MMM-uuuu", Locale.ROOT)
    );
    private static final LocalTime DEFAULT_OPTION_EXPIRY_CUTOFF = LocalTime.of(15, 30);
    private static final LocalTime MCX_OPTION_EXPIRY_CUTOFF = LocalTime.MAX;
    private static final Set<String> MCX_SYMBOLS = Set.of(
            "ALUMINIUM",
            "COPPER",
            "CRUDEOIL",
            "CRUDEOILM",
            "GOLD",
            "GOLDM",
            "LEAD",
            "NATGASMINI",
            "NATURALGAS",
            "SILVER",
            "SILVERM",
            "ZINC"
    );
    private static final int DEFAULT_MAX_ENTRY_ATTEMPTS = 5;
    private static final long DEFAULT_ENTRY_RETRY_DELAY_MS = 2000L;
    private static final double DEFAULT_ENTRY_MAX_SLIPPAGE_PERCENT = 2.0d;
    private static final double ATR_PREVIOUS_DAY_MAX_SPREAD_PERCENT = 3.5d;
    /** The first ten minutes have slightly wider but still executable F&O books. */
    private static final double ATR_PREVIOUS_DAY_OPENING_MAX_SPREAD_PERCENT = 4.5d;
    private static final LocalTime ATR_PREVIOUS_DAY_OPENING_SPREAD_CUTOFF = LocalTime.of(9, 30);
    private static final double ATR_PREVIOUS_DAY_MAX_SLIPPAGE_PERCENT = 3.0d;
    private static final double DEFAULT_ENTRY_HARD_SPREAD_PERCENT = 2.5d;
    private static final int DEFAULT_ENTRY_WIDE_SPREAD_CONFIRMATIONS = 2;
    private static final int MANUAL_ENTRY_CHASE_MAX_ATTEMPT_INDEX = 2;
    private static final double ENTRY_TICK_SIZE = 0.05d;
    private static final int DEFAULT_BROKER_TRIGGER_ENTRY_LIMIT_TICKS = 2;
    private static final double[] ENTRY_SPREAD_FRACTIONS = {0.0d, 0.25d, 0.50d, 0.75d, 1.0d};

    public static class ModifyExitOrderResult {
        private final boolean success;
        private final String message;

        public ModifyExitOrderResult(boolean success, String message) {
            this.success = success;
            this.message = message;
        }

        public boolean isSuccess() {
            return success;
        }

        public String getMessage() {
            return message;
        }
    }

    private final TriggeredTradeSetupRepository triggeredTradeRepo;
    private final TriggerTradeRequestRepository triggerTradeRequestRepo;
    private final TokenStoreService tokenStoreService; // ✅ holds current token
    private final LtpCacheService ltpCacheService;
    private final QuoteCacheService quoteCacheService;
    @Autowired(required = false)
    private TradeAuditService tradeAuditService;
    @Autowired
    private ExitChaseControlService exitControls;
    @Autowired
    private BrokerExitSubmissionStore exitSubmissions;
    @org.springframework.beans.factory.annotation.Autowired
    private AppNgLimitGroup appNgLimitGroup;


    private final ApplicationEventPublisher eventPublisher;

    private final WebSocketSubscriptionService webSocketSubscriptionService;

    private final WebSocketSubscriptionHelper webSocketSubscriptionHelper;
    private final ScriptMasterRepository scriptMasterRepository;
    private final MStockInstrumentResolver mStockInstrumentResolver;
    private final MStockLtpService mStockLtpService;
    @Autowired(required = false)
    private ShoonyaQuoteService shoonyaQuoteService;
    private final TriggerTradeRequestRepository triggerTradeRequestRepository;
    private final BrokerCredentialsRepository brokerCredentialsRepository;
    private final BrokerServiceFactory brokerServiceFactory;
    private final OrderPlacementGuard orderPlacementGuard;

    private final ScheduledExecutorService exitChaseScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "exit-chase-scheduler");
        t.setDaemon(true);
        return t;
    });
    private final Set<Long> brokerTriggerEntriesInFlight = ConcurrentHashMap.newKeySet();
    // Includes queued siblings: recovery must not confuse batch preparation with an interrupted submission.
    private final Set<Long> preparedStrategyEntriesInFlight = ConcurrentHashMap.newKeySet();

    public boolean isBrokerTriggerEntryInFlight(Long requestId) {
        return requestId != null && (brokerTriggerEntriesInFlight.contains(requestId) || preparedStrategyEntriesInFlight.contains(requestId));
    }

    private final ConcurrentMap<Long, ScheduledFuture<?>> exitChaseFutures = new ConcurrentHashMap<>();
    private final ScheduledExecutorService entryChaseScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "entry-chase-scheduler");
        t.setDaemon(true);
        return t;
    });
    @Autowired
    private EntryChaseControlRepository entryChaseControlRepository;
    // Stable stripes serialize each trade without blocking unrelated trades or leaking lock entries.
    private final Object[] entryDecisionLocks = java.util.stream.IntStream.range(0, 64)
            .mapToObj(i -> new Object()).toArray();

    private Object entryDecisionLock(Long tradeId) {
        return entryDecisionLocks[Math.floorMod(Objects.hashCode(tradeId), entryDecisionLocks.length)];
    }
    private static final String ENTRY_AWAITING_ACTION = "ENTRY_ATTEMPTS_EXHAUSTED_AWAITING_ACTION";

    private final ConcurrentMap<Long, ScheduledFuture<?>> entryChaseFutures = new ConcurrentHashMap<>();

    private static final class ExitChaseState {
        private Double lastPrice;
        private Instant startedAt;
    }

    private java.time.Clock exitChaseClock = java.time.Clock.systemUTC();

    private final ConcurrentMap<Long, ExitChaseState> exitChaseStates = new ConcurrentHashMap<>();

    private static final class EntryChaseState {
        private int modifyAttempts;
        private Double lastPrice;
        private boolean triggerActivated;
    }

    private final ConcurrentMap<Long, EntryChaseState> entryChaseStates = new ConcurrentHashMap<>();

    @Autowired
    private UserConfigService userConfigService;

    @Autowired(required = false)
    private StockAtrTradeService stockAtrTradeService;

    private final CryptoService cryptoService;

    @Autowired
    private TelegramNotificationService telegramNotificationService;

    @PersistenceContext
    private EntityManager entityManager;

    @Value("${app.trading.entry.max-spread-percent:1.5}")
    private double entryMaxSpreadPercent;

    @Value("${app.trading.entry.quote-stale-ms:5000}")
    private long entryQuoteStaleMillis;

    @Value("${app.trading.entry.max-attempts:5}")
    private int entryMaxAttempts;

    @Value("${app.trading.entry.retry-delay-ms:2000}")
    private long entryRetryDelayMillis;

    @Value("${app.trading.entry.max-slippage-percent:2.0}")
    private double entryMaxSlippagePercent;

    /**
     * A broker stop-limit buy must have a limit above its trigger, otherwise a
     * fast option move can trigger it and immediately leave it behind the ask.
     */
    @Value("${app.trading.entry.broker-trigger-limit-ticks:2}")
    private int brokerTriggerEntryLimitTicks;

    /**
     * Only pre-arm a BIGTRADEPLUS bracket when its breakout is nearby.  Until
     * then it remains a local trigger and consumes no broker margin.
     */
    @Value("${app.trading.bigtradeplus.prearm-percent:0.20}")
    private double bigTradePlusPrearmPercent;

    @Value("${app.trading.entry.hard-spread-percent:3.5}")
    private double entryHardSpreadPercent;

    @Value("${app.trading.entry.wide-spread-confirmations:2}")
    private int entryWideSpreadConfirmations;

    @Value("${app.trading.entry.simulator-ltp-fallback-enabled:true}")
    private boolean simulatorLtpFallbackEnabled = true;

    private static final Duration DEFAULT_QUOTE_STALENESS = Duration.ofSeconds(5);

    private record EntryDiagnostics(boolean shouldPlace,
                                    String reason,
                                    Double spreadPercent,
                                    Double recommendedLimit,
                                    Double bestBid,
                                    Double bestAsk,
                                    Instant quoteTimestamp) { }

    private record ExitDiagnostics(String exitReason,
                                   Double recommendedLimit,
                                   Double triggerPrice) { }

    private record EntryOrderSnapshot(TradeStatus status,
                                      long filledQuantity,
                                      long pendingQuantity,
                                      Double averagePrice) {
        boolean hasFill() {
            return filledQuantity > 0L;
        }

        boolean isPartial(long requestedQuantity) {
            return hasFill() && requestedQuantity > 0L && filledQuantity < requestedQuantity;
        }
    }

    private EntryDiagnostics analyseEntry(TriggeredTradeSetupEntity trigger, Double ltp) {
        if (trigger == null || trigger.getScripCode() == null) {
            return new EntryDiagnostics(true, "NO_SCRIP_CODE", null, null, null, null, null);
        }
        if (quoteCacheService == null) {
            return new EntryDiagnostics(true, "NO_QUOTE_CACHE", null, ltp, null, null, null);
        }

        Optional<QuoteCacheService.QuoteSnapshot> snapshotOpt = quoteCacheService.getSnapshot(trigger.getScripCode());
        if (snapshotOpt.isEmpty()) {
            return new EntryDiagnostics(true, "NO_QUOTE", null, null, null, null, null);
        }

        QuoteCacheService.QuoteSnapshot snapshot = snapshotOpt.get();
        if (!snapshot.hasBook()) {
            return new EntryDiagnostics(true, "BOOK_UNVERIFIED", null,
                    null, null, null, snapshot.getLastBookAt());
        }
        boolean stale = quoteCacheService.isBookStale(snapshot, entryQuoteMaxAge());
        if (stale) {
            return new EntryDiagnostics(true, "STALE_BOOK", snapshot.getSpreadPercent(),
                    snapshot.getMidPrice(), snapshot.getBestBid(), snapshot.getBestAsk(), snapshot.getLastBookAt());
        }

        Double spreadPercent = snapshot.getSpreadPercent();
        boolean shouldPlace = spreadPercent == null || spreadPercent <= maxEntrySpreadPercent(trigger);
        String reason = shouldPlace ? "SPREAD_OK" : "SPREAD_THRESHOLD_EXCEEDED";
        return new EntryDiagnostics(shouldPlace, reason, spreadPercent,
                snapshot.getMidPrice(), snapshot.getBestBid(), snapshot.getBestAsk(), snapshot.getLastBookAt());
    }

    private Duration entryQuoteMaxAge() {
        long staleMs = entryQuoteStaleMillis > 0 ? entryQuoteStaleMillis : DEFAULT_QUOTE_STALENESS.toMillis();
        return Duration.ofMillis(staleMs);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.com.sharekhan.strategy.SharedMarketDecisions sharedDecisions;

    @Autowired(required=false)
    private org.com.sharekhan.shadow.MoverShadowRecorder moverShadowRecorder;
    private boolean sharedDecisionExecutable() { return sharedDecisions == null || sharedDecisions.executionFresh(); }

    @Autowired
    private SpotQuoteService spotQuotes;

    private Double resolveEntryReferencePrice(Integer scripCode, String context) {
        return resolveEntryReferencePrice(scripCode, context, () -> true);
    }

    private Double resolveEntryReferencePrice(Integer scripCode, String context,
                                               java.util.function.BooleanSupplier quoteWindowOpen) {
        ScriptMasterEntity script = scripCode == null ? null : scriptMasterRepository.findByScripCode(scripCode);
        if (isFnoOption(script) && !"strategyOptionWarmup".equals(context)) {
            boolean entryRead = Set.of("expiryStraddlePreflight", "executeTriggeredTrade", "executeTradeFromEntity").contains(context);
            if (!quoteWindowOpen.getAsBoolean()) return null;
            Double sharekhanPrice = freshSharekhanOptionPrice(script);
            if (isUsableMarketPrice(sharekhanPrice)) return quoteWindowOpen.getAsBoolean() ? sharekhanPrice : null;
            long started = System.nanoTime();
            for (int attempt = 1; attempt <= (entryRead ? 3 : 1); attempt++) {
                if (!quoteWindowOpen.getAsBoolean()) return null;
                if (attempt > 1 && System.nanoTime() - started >= Duration.ofSeconds(2).toNanos()) break;
                Double shoonyaPrice = fetchShoonyaOptionQuote(script, context);
                if (!quoteWindowOpen.getAsBoolean()) return null;
                if (isUsableMarketPrice(shoonyaPrice)) return shoonyaPrice;
                if (entryRead) log.warn("OPTION_QUOTE_READ_UNAVAILABLE | context={} | scrip={} | attempt={}/3 | read-only; no order submitted",
                        context, scripCode, attempt);
            }
            if (!quoteWindowOpen.getAsBoolean()) return null;
            sharekhanPrice = freshSharekhanOptionPrice(script);
            if (isUsableMarketPrice(sharekhanPrice)) return quoteWindowOpen.getAsBoolean() ? sharekhanPrice : null;
            log.warn("[{}] Shoonya option quote unavailable for scrip {}. Falling back to MStock LTP.", context, scripCode);
            Double fallback = fetchLtpViaMStockFallback(scripCode, context);
            return quoteWindowOpen.getAsBoolean() ? fallback : null;
        }
        if (spotQuotes != null && script != null && Set.of("NC","BC").contains(script.getExchange())
                && !hasOptionType(script.getOptionType())) {
            if (!quoteWindowOpen.getAsBoolean()) return null;
            var spot = spotQuotes.spot(scripCode,script.getExchange());
            return quoteWindowOpen.getAsBoolean() && spotQuotes.fresh(spot,Instant.now(),scripCode,script.getExchange())
                    ? spot.getLastTradedPrice() : null;
        }
        Double sharekhanQuotePrice = resolveFreshSharekhanReferencePrice(scripCode, context);
        if (isUsableMarketPrice(sharekhanQuotePrice)) {
            return sharekhanQuotePrice;
        }

        Double cachedLtp = null;
        if (ltpCacheService != null && scripCode != null) {
            try {
                cachedLtp = ltpCacheService.getLtp(scripCode);
            } catch (Exception e) {
                log.debug("[{}] Unable to read cached LTP for scrip {}: {}", context, scripCode, e.getMessage());
            }
        }
        if (isUsableMarketPrice(cachedLtp)) {
            log.debug("[{}] Using cached LTP {} for scrip {} after Sharekhan quote was unavailable/stale.",
                    context, cachedLtp, scripCode);
            return cachedLtp;
        }

        log.debug("[{}] No fresh Sharekhan quote/cache LTP for scrip {}. Trying MStock fallback.", context, scripCode);
        return fetchLtpViaMStockFallback(scripCode, context);
    }

    private Double freshSharekhanOptionPrice(ScriptMasterEntity script) {
        if (quoteCacheService == null) return null;
        var quote = quoteCacheService.getSnapshot(script.getScripCode()).orElse(null);
        if (quote == null || !script.getScripCode().equals(quote.getScripCode())) return null;
        String identity = "scrip:" + script.getScripCode();
        Instant now = Instant.now();
        if ("SHAREKHAN_WS".equals(quote.getLtpSource()) && identity.equals(quote.getLtpProviderIdentity())
                && sameOptionExchange(script.getExchange(), quote.getLtpExchange())
                && freshOptionTimestamp(quote.getLastLtpAt(), now) && isUsableMarketPrice(quote.getLastTradedPrice())) {
            log.info("OPTION_QUOTE_FALLBACK_ACCEPTED | provider=SHAREKHAN_WS | scrip={}", script.getScripCode());
            return quote.getLastTradedPrice();
        }
        if ("SHAREKHAN_WS".equals(quote.getBookSource()) && identity.equals(quote.getBookProviderIdentity())
                && sameOptionExchange(script.getExchange(), quote.getBookExchange()) && quote.isCoherentBook()
                && freshOptionTimestamp(quote.getLastBookAt(), now) && quote.hasBook()
                && quote.getBestAsk() >= quote.getBestBid()) {
            return (quote.getBestAsk() + quote.getBestBid()) / 2d;
        }
        return null;
    }

    private boolean freshOptionTimestamp(Instant received, Instant now) {
        return received != null && !received.isAfter(now) && !received.isBefore(now.minus(entryQuoteMaxAge()));
    }

    private boolean sameOptionExchange(String expected, String actual) {
        if (expected == null || actual == null) return false;
        String a = expected.toUpperCase(Locale.ROOT), b = actual.toUpperCase(Locale.ROOT);
        return (Set.of("NF", "NFO").contains(a) && Set.of("NF", "NFO").contains(b))
                || (Set.of("BF", "BFO").contains(a) && Set.of("BF", "BFO").contains(b));
    }

    private boolean isFnoOption(ScriptMasterEntity script) {
        if (script == null || !hasOptionType(script.getOptionType())) return false;
        String exchange = script.getExchange() == null ? "" : script.getExchange().trim().toUpperCase(Locale.ROOT);
        return "NF".equals(exchange) || "NFO".equals(exchange) || "BF".equals(exchange) || "BFO".equals(exchange);
    }

    private Double fetchShoonyaOptionQuote(ScriptMasterEntity script, String context) {
        if (shoonyaQuoteService == null) return null;
        try {
            Optional<ShoonyaQuoteService.LiveQuote> quoteOpt = shoonyaQuoteService.getOptionQuote(script);
            if (quoteOpt.isEmpty()) return null;
            ShoonyaQuoteService.LiveQuote quote = quoteOpt.get();
            if (!quote.hasConfirmedIdentity()) {
                String details = String.format(Locale.ROOT,
                        "provider=SHOONYA; requestedSymbol=%s; requestedToken=%s; returnedSymbol=%s; returnedToken=%s; ltp=%s",
                        quote.tradingSymbol(), quote.token(), quote.returnedTradingSymbol(), quote.returnedToken(),
                        formatPrice(quote.referencePrice()));
                log.error("OPTION_QUOTE_IDENTITY_MISMATCH | context={} | scrip={} | {}",
                        context, script.getScripCode(), details);
                recordOptionQuoteAudit(script, context, "REJECTED", "OPTION_QUOTE_IDENTITY_MISMATCH", quote, details);
                return null;
            }
            double price = quote.referencePrice();
            ltpCacheService.updateLtp(script.getScripCode(), price);
            if (quoteCacheService != null) quoteCacheService.recordQuote(script.getScripCode(), quote.bestBid(), quote.bestAsk(), quote.lastPrice());
            log.info("[{}] Using Shoonya option quote for {} token={}: ltp={} bid={} ask={}", context,
                    quote.tradingSymbol(), quote.token(), quote.lastPrice(), quote.bestBid(), quote.bestAsk());
            recordOptionQuoteAudit(script, context, "ACCEPTED", "OPTION_QUOTE_IDENTITY_VERIFIED", quote,
                    String.format(Locale.ROOT, "provider=SHOONYA; requestedSymbol=%s; requestedToken=%s; returnedSymbol=%s; returnedToken=%s",
                            quote.tradingSymbol(), quote.token(), quote.returnedTradingSymbol(), quote.returnedToken()));
            return price;
        } catch (Exception e) {
            log.warn("[{}] Shoonya option quote failed for scrip {}: {}", context, script.getScripCode(), e.getMessage());
            return null;
        }
    }

    private void recordOptionQuoteAudit(ScriptMasterEntity script,
                                        String context,
                                        String outcome,
                                        String reason,
                                        ShoonyaQuoteService.LiveQuote quote,
                                        String details) {
        if (tradeAuditService == null || script == null) return;
        tradeAuditService.record(TradeAuditEventEntity.builder()
                .source(context).symbol(script.getTradingSymbol()).eventType("OPTION_QUOTE_VALIDATION")
                .outcome(outcome).reason(reason).optionType(script.getOptionType()).expiry(script.getExpiry())
                .strikePrice(script.getStrikePrice()).optionLtp(quote != null ? quote.referencePrice() : null)
                .bestBid(quote != null ? quote.bestBid() : null).bestAsk(quote != null ? quote.bestAsk() : null)
                .details(details).build());
    }

    private Double resolveFreshSharekhanReferencePrice(Integer scripCode, String context) {
        Optional<QuoteCacheService.QuoteSnapshot> snapshotOpt = freshSharekhanQuoteSnapshot(scripCode, context);
        if (snapshotOpt.isEmpty()) {
            return null;
        }

        QuoteCacheService.QuoteSnapshot snapshot = snapshotOpt.get();
        Double price = quoteReferencePrice(snapshot);
        if (!isUsableMarketPrice(price)) {
            log.debug("[{}] Fresh Sharekhan quote for scrip {} had no usable price. bid={} ask={} ltp={} mid={}",
                    context, scripCode, snapshot.getBestBid(), snapshot.getBestAsk(),
                    snapshot.getLastTradedPrice(), snapshot.getMidPrice());
            return null;
        }

        log.debug("[{}] Using Sharekhan quote price {} for scrip {} (bid={} ask={} ltp={} updatedAt={}).",
                context, price, scripCode, snapshot.getBestBid(), snapshot.getBestAsk(),
                snapshot.getLastTradedPrice(), snapshot.getUpdatedAt());
        return price;
    }

    private Optional<QuoteCacheService.QuoteSnapshot> freshSharekhanQuoteSnapshot(Integer scripCode, String context) {
        if (quoteCacheService == null || scripCode == null) {
            return Optional.empty();
        }
        try {
            Optional<QuoteCacheService.QuoteSnapshot> snapshotOpt = quoteCacheService.getSnapshot(scripCode);
            if (snapshotOpt == null || snapshotOpt.isEmpty()) {
                return Optional.empty();
            }
            QuoteCacheService.QuoteSnapshot snapshot = snapshotOpt.get();
            if (quoteCacheService.isStale(snapshot, entryQuoteMaxAge())) {
                log.debug("[{}] Sharekhan quote for scrip {} is stale (updatedAt={}).",
                        context, scripCode, snapshot.getUpdatedAt());
                return Optional.empty();
            }
            return snapshotOpt;
        } catch (Exception e) {
            log.debug("[{}] Unable to read Sharekhan quote for scrip {}: {}", context, scripCode, e.getMessage());
            return Optional.empty();
        }
    }

    private Double quoteReferencePrice(QuoteCacheService.QuoteSnapshot snapshot) {
        if (snapshot == null) {
            return null;
        }
        if (isUsableMarketPrice(snapshot.getLastTradedPrice())) {
            return snapshot.getLastTradedPrice();
        }
        if (isUsableMarketPrice(snapshot.getMidPrice())) {
            return snapshot.getMidPrice();
        }
        if (isUsableMarketPrice(snapshot.getBestAsk())) {
            return snapshot.getBestAsk();
        }
        if (isUsableMarketPrice(snapshot.getBestBid())) {
            return snapshot.getBestBid();
        }
        return null;
    }

    private boolean isUsableMarketPrice(Double price) {
        return price != null && Double.isFinite(price) && price > 0d;
    }

    private void logEntryDiagnostics(TriggeredTradeSetupEntity trigger,
                                     EntryDiagnostics diagnostics,
                                     Double ltp) {
        if (trigger == null || diagnostics == null) {
            return;
        }
        String spread = formatPercent(diagnostics.spreadPercent());
        String bid = formatPrice(diagnostics.bestBid());
        String ask = formatPrice(diagnostics.bestAsk());
        String mid = formatPrice(diagnostics.recommendedLimit());
        String quoteTime = diagnostics.quoteTimestamp() != null ? diagnostics.quoteTimestamp().toString() : "NA";
        String ltpStr = formatPrice(ltp);
        String quoteAgeMillis = diagnostics.quoteTimestamp() == null ? "NA"
                : Long.toString(java.time.Duration.between(diagnostics.quoteTimestamp(), java.time.Instant.now()).toMillis());
        log.info("ENTRY_QUOTE_TIMING | triggerId={} | checkedAt={} | quoteTime={} | quoteAgeMs={}",
                triggerLogId(trigger), java.time.Instant.now(), quoteTime, quoteAgeMillis);

        if (diagnostics.shouldPlace()) {
            log.info("📋 Entry diagnostics trade {} decision=PLACE reason={} spread={} bid={} ask={} mid={} ltp={} quoteTime={}",
                    triggerLogId(trigger), diagnostics.reason(), spread, bid, ask, mid, ltpStr, quoteTime);
        } else {
            log.info("📋 Entry diagnostics trade {} decision=SKIP reason={} spread={} bid={} ask={} mid={} ltp={} quoteTime={}",
                    triggerLogId(trigger), diagnostics.reason(), spread, bid, ask, mid, ltpStr, quoteTime);
        }
    }

    private ExitDiagnostics analyseExit(TriggeredTradeSetupEntity trade,
                                        Double referencePrice,
                                        String exitReason) {
        if (trade == null) {
            return new ExitDiagnostics(exitReason, null, null);
        }
        String reasonKey = exitReason != null ? exitReason.toUpperCase(Locale.ROOT) : "";
        Double recommended = referencePrice;
        Double trigger = null;

        if ("STOP_LOSS_HIT".equals(reasonKey)) {
            trigger = trade.getStopLoss();
            if (!isSpotStopLoss(trade) && trigger != null) {
                recommended = trigger;
            }
        } else if (reasonKey.contains("TARGET")) {
            trigger = pickTargetPrice(trade);
            if (!isSpotTarget(trade) && trigger != null) {
                recommended = trigger;
            }
        } else if (reasonKey.contains("INTRADAY") || reasonKey.contains("FORCE")) {
            recommended = referencePrice;
        }

        return new ExitDiagnostics(exitReason, recommended, trigger);
    }

    private void logExitDiagnostics(TriggeredTradeSetupEntity trade,
                                    ExitDiagnostics diagnostics,
                                    Double actualExitPrice) {
        if (trade == null || diagnostics == null) {
            return;
        }
        String limit = formatPrice(diagnostics.recommendedLimit());
        String trigger = formatPrice(diagnostics.triggerPrice());
        String actual = formatPrice(actualExitPrice);

        log.info("📋 Exit diagnostics trade {} reason='{}' recommendedLimit={} trigger={} actualReference={}",
                trade.getId(), diagnostics.exitReason(), limit, trigger, actual);
    }

    private String formatPrice(Double value) {
        if (value == null || !Double.isFinite(value)) {
            return "NA";
        }
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private String formatPercent(Double value) {
        if (value == null || !Double.isFinite(value)) {
            return "NA";
        }
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private Long triggerLogId(TriggeredTradeSetupEntity trigger) {
        if (trigger == null) {
            return null;
        }
        return trigger.getTriggerRequestId() != null ? trigger.getTriggerRequestId() : trigger.getId();
    }

    private void adjustTargetsForEntryPrice(TriggeredTradeSetupEntity trade, double diff) {
        // These sources publish absolute targets that remain valid regardless of the fill price.
        if ("awr".equalsIgnoreCase(trade.getSource())
                || "StockBazaari".equalsIgnoreCase(trade.getSource())) {
            return;
        }
        if (trade.getTarget1() != null) {
            trade.setTarget1(trade.getTarget1() + diff);
        }
        if (trade.getTarget2() != null) {
            trade.setTarget2(trade.getTarget2() + diff);
        }
        if (trade.getTarget3() != null) {
            trade.setTarget3(trade.getTarget3() + diff);
        }
    }

    private boolean isSharekhanSource(String source) {
        return "Sharekhan".equalsIgnoreCase(source);
    }



    // Backwards compatible public API - by default allow service to compute quantity if missing
    public TriggerTradeRequestEntity executeTrade(TriggerRequest request) {
        return executeTrade(request, false);
    }

    // New overload: if requireQuantity==true, throw an exception and send telegram when quantity is null
    public TriggerTradeRequestEntity executeTrade(TriggerRequest request, boolean requireQuantity) {
        return executeTrade(request, requireQuantity, true);
    }

    private TriggerTradeRequestEntity executeTrade(TriggerRequest request,
                                                   boolean requireQuantity,
                                                   boolean attemptBrokerSideEntryOrder) {

        rejectAppNgSource(request);
        if (org.com.sharekhan.strategy.FnoBtstRules.SOURCE.equalsIgnoreCase(request.getSource())
                && (runCoordinator == null || !runCoordinator.ownsBtstEntry(request)))
            throw new InvalidTradeRequestException("BTST entries require a scheduled strategy run");
        if(runCoordinator!=null) runCoordinator.attach(request);
        if(org.com.sharekhan.strategy.mcx.NaturalGasAveragingStrategy.SOURCE.equalsIgnoreCase(request.getSource()) && request.getStrategyRunId()==null)
            throw new InvalidTradeRequestException("NG averaging entries require a server-owned strategy basket");
        requireStrategyEntryAccount(request.getUserId(), request.getBrokerCredentialsId(), request.getSource());
        // Determine exchange and whether it's a no-strike exchange (NC/BC)
        normalizeCashEquityExchange(request);
        normalizedEntryAction(request);
        final String exch = request.getExchange() == null ? null : request.getExchange().toUpperCase();
        final boolean isNoStrikeExchange = isCashEquityExchange(exch);

        ScriptMasterEntity script = resolveScriptForRequest(request, isNoStrikeExchange);

        TriggerTradeRequestEntity sameDaySourceEntry = findDailySingleEntryDuplicate(request, script.getScripCode());
        if (sameDaySourceEntry != null) {
            log.warn("Skipping duplicate daily source entry: source={} user={} scripCode={} existingRequest={} existingStatus={}",
                    request.getSource(), request.getUserId(), script.getScripCode(),
                    sameDaySourceEntry.getId(), sameDaySourceEntry.getStatus());
            return sameDaySourceEntry;
        }

        // Logic for Lot Size configuration
        Long appUserId = request.getUserId();
        
        // 1. If explicit quantity provided, try to use it as number of lots if < 100 (assuming lots) or if "lots" field explicitly set?
        // Wait, request.getQuantity() comes from parser. Parser puts lot count into quantity if "Lots X" is found.
        // So if request.getQuantity() is small (e.g. 1, 2, 5), it is likely lots. If it's 50, 100, etc, it might be quantity.
        // But for options, usually we trade in lots. Let's assume request.getQuantity() IS the number of lots if it comes from the parser as "Lots 2".
        // However, existing logic treats request.getQuantity() as number of lots IF we multiply by lotSize later.
        // Let's see: `finalQuantity = (long) request.getQuantity() * lotSize;`
        // This implies request.getQuantity() IS ALREADY treated as number of LOTS for options (non-NC/BC).
        // Correct.
        
        // So if "Lots 2" was parsed into request.quantity = 2, then `finalQuantity = 2 * lotSize`. This is correct.
        
        // But we have logic that OVERRIDES request.getQuantity() if it's null.
        if (request.getQuantity() == null) {
            // Check for option_stock_lot_size override
            try {
                String lotSizeStr = userConfigService.getConfig(appUserId, "option_stock_lot_size", null);
                if (lotSizeStr != null && !lotSizeStr.trim().isEmpty()) {
                    int lotSize = Integer.parseInt(lotSizeStr.trim());
                    if (lotSize > 0) {
                        request.setQuantity(lotSize);
                    }
                }
            } catch (Exception ignore) { }

            if (request.getQuantity() == null) {
                int maxAmtPerTrade;
                int maxLossPerTrade;
                try {
                    String amtStr = userConfigService.getConfig(appUserId, "max_amount_per_trade", "25000");
                    String lossStr = userConfigService.getConfig(appUserId, "max_loss_per_trade", "8000");
                    maxAmtPerTrade = Integer.parseInt(amtStr);
                    maxLossPerTrade = Integer.parseInt(lossStr);
                } catch (Exception e) {
                    // In case of bad/missing config values, use safe defaults
                    maxAmtPerTrade = 25000;
                    maxLossPerTrade = 8000;
                }

                Double stopLoss = request.getStopLoss();
                if (stopLoss == null) {
                    // keep existing behavior: fallback stopLoss set to entryPrice (and keep trailing default marker)
                    stopLoss = request.getEntryPrice();
                    request.setStopLoss(0.05);
                }

                double lossPerShare = Math.abs(request.getEntryPrice() - stopLoss);
                if (lossPerShare == 0) {
                    request.setQuantity(0);
                } else {
                    // If this is a no-strike exchange (NC/BC) we compute quantity directly per-share (no lot-size)
                    if (isNoStrikeExchange) {
                        int quantityAsPerLoss = (int) (maxLossPerTrade / lossPerShare);
                        int quantityAsPerMaxAmt = (int) (maxAmtPerTrade / request.getEntryPrice());
                        int quantity = Math.min(quantityAsPerLoss, quantityAsPerMaxAmt);
                        if (quantity < 0) quantity = 0;
                        request.setQuantity(quantity);
                    } else {
                        int lotSizeForCalc = script.getLotSize() != null ? script.getLotSize() : 1;
                        int lossPerLot = (int) (lossPerShare * lotSizeForCalc);
                        if (lossPerLot == 0) {  // avoid division by zero
                            request.setQuantity(0);
                        } else {
                            int quantityAsPerLoss = maxLossPerTrade / lossPerLot;
                            int quantityAsPerMaxAmt = (int) (maxAmtPerTrade / (request.getEntryPrice() * lotSizeForCalc));
                            int quantity = Math.min(quantityAsPerLoss, quantityAsPerMaxAmt);
                            if (quantity < 0) quantity = 0;
                            request.setQuantity(quantity);
                        }
                    }
                }
            }
        }

        if (requireQuantity &&  (request.getQuantity() == null || request.getQuantity() <= 0)) {
            try {
                String title = "Invalid Trade Request: Missing Quantity";
                StringBuilder body = new StringBuilder();
                body.append("Instrument: ").append(request.getInstrument()).append("\n");
                body.append("Exchange: ").append(request.getExchange()).append("\n");
                body.append("EntryPrice: ").append(request.getEntryPrice()).append("\n");
                body.append("StopLoss: ").append(request.getStopLoss()).append("\n");
                body.append("Targets: ").append(request.getTarget1()).append(",").append(request.getTarget2()).append(",").append(request.getTarget3()).append("\n");
                body.append("Note: quantity was null and request rejected by server (requireQuantity=true)");
                telegramNotificationService.sendTradeMessageForBroker(request.getUserId(), request.getBrokerCredentialsId(), title, body.toString());
            } catch (Exception e) {
                log.warn("Failed to send telegram alert for missing quantity: {}", e.getMessage());
            }
            throw new InvalidTradeRequestException("Quantity is required and cannot be null");
        }
        int lotSize = script.getLotSize() != null ? script.getLotSize() : 1;
        long finalQuantity;
        if (isNoStrikeExchange) {
            // For NC/BC quantity is per-share (no lot multiplication)
            finalQuantity = request.getQuantity() != null ? request.getQuantity().longValue() : 0L;
        } else {
            finalQuantity = (long) request.getQuantity() * lotSize;
        }

        // Hard stop: never place or persist a trade with zero/negative quantity
        if (finalQuantity <= 0L) {
            try {
                String title = "Invalid Trade Request: Quantity <= 0 (blocked)";
                StringBuilder body = new StringBuilder();
                body.append("Instrument: ").append(request.getInstrument()).append("\n");
                body.append("Exchange: ").append(request.getExchange()).append("\n");
                body.append("EntryPrice: ").append(request.getEntryPrice()).append("\n");
                body.append("StopLoss: ").append(request.getStopLoss()).append("\n");
                body.append("Computed Qty (lots->shares): ").append(finalQuantity).append("\n");
                body.append("Reason: Quantity must be greater than zero. Request rejected and not persisted.");
                telegramNotificationService.sendTradeMessageForBroker(request.getUserId(), request.getBrokerCredentialsId(), title, body.toString());
            } catch (Exception e) {
                log.warn("Failed to send telegram alert for zero quantity block: {}", e.getMessage());
            }
            throw new InvalidTradeRequestException("Quantity must be greater than zero");
        }
        
        // Resolve spot scrip code if needed
        Integer spotScripCode = request.getSpotScripCode();
        boolean useSpotForEntry = Boolean.TRUE.equals(request.getUseSpotForEntry());
        boolean useSpotForSl = Boolean.TRUE.equals(request.getUseSpotForSl());
        boolean useSpotForTarget = Boolean.TRUE.equals(request.getUseSpotForTarget());
        
        // If the legacy useSpotPrice flag is set, enable all granular flags
        if (Boolean.TRUE.equals(request.getUseSpotPrice())) {
            useSpotForEntry = true;
            useSpotForSl = true;
            useSpotForTarget = true;
        }

        // If it's an option (has an option type), always try to resolve spot scrip code.
        if (hasOptionType(request.getOptionType()) && spotScripCode == null) {
            spotScripCode = resolveSpotScripCodeForOption(request.getInstrument());
        }

        TriggerTradeRequestEntity entity = TriggerTradeRequestEntity.builder()
                .entryAction(normalizedEntryAction(request))
                .symbol(request.getInstrument())
                .scripCode(script.getScripCode())
                .exchange(script.getExchange())
                .instrumentType(script.getInstrumentType())
                .strikePrice(request.getStrikePrice())
                .optionType(request.getOptionType())
                .expiry(request.getExpiry())
                .entryPrice(request.getEntryPrice())
                .stopLoss(request.getStopLoss())
                .target1(request.getTarget1())
                .target2(request.getTarget2())
                .target3(request.getTarget3())
                .trailingSl(request.getTrailingSl())
                .quantity(finalQuantity)
                .lots(isNoStrikeExchange ? null : request.getQuantity()) // Equities use a share quantity, not lots
                .tslEnabled(resolveTslEnabled(request.getTslEnabled(), request.getSource(), request.getQuantity(),
                        request.getTarget2(), request.getTarget3()))
                .status(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION)
                .createdAt(LocalDateTime.now())
                .intraday(request.getIntraday())
                .brokerCredentialsId(request.getBrokerCredentialsId())
                .appUserId(request.getUserId())
                .useSpotForEntry(useSpotForEntry)
                .useSpotForSl(useSpotForSl)
                .useSpotForTarget(useSpotForTarget)
                .useSpotPrice(request.getUseSpotPrice()) // Store legacy flag
                .spotScripCode(spotScripCode)
                .executionSettings(org.com.sharekhan.execution.TradeExecutionSettings.prepare(request.getExecutionSettings(), spotScripCode, request.getBrokerProductType()))
                .source(request.getSource()).strategyRunId(request.getStrategyRunId())
                .comment(FnoMoverEntryRiskPolicy.SOURCE.equals(request.getSource()) ? null : request.getStrategyDecision())
                .strategyDecision(request.getStrategyDecision())
                .brokerProductType(request.getBrokerProductType())
                .openingRuleReset(Boolean.FALSE)
                .gapReentryCount(0)
                .build();

        // Persist request entity (no more storing legacy customerId on the request)
        TriggerTradeRequestEntity saved = triggerTradeRequestRepository.save(entity);
        String key = entity.getExchange() + entity.getScripCode();
        webSocketSubscriptionService.subscribeToScrip(key);
        
        // Always subscribe to spot scrip if it exists for an option trade
        if (entity.getSpotScripCode() != null) {
            ScriptMasterEntity spotScript = scriptMasterRepository.findByScripCode(entity.getSpotScripCode());
            if (spotScript != null) {
                subscribeToSpotFeed(spotScript);
            }
        }

        if (attemptBrokerSideEntryOrder) {
            tryPlaceBrokerSideEntryOrder(saved);
        }
        
        return saved;
    }

    /**
     * StockBazaari and Sharekhan calls are daily-single-entry sources.  Their
     * signal may be repeated after a rejection or exit, but that must never
     * create another entry for the same user and Sharekhan master scrip code
     * on that IST day.
     */
    private TriggerTradeRequestEntity findDailySingleEntryDuplicate(TriggerRequest request, Integer scripCode) {
        if (request == null
                || request.getUserId() == null
                || request.getSource() == null
                || request.getSource().isBlank()
                || scripCode == null
                || !isDailySingleEntrySource(request.getSource())) {
            return null;
        }
        LocalDate day = LocalDate.now(MARKET_ZONE);
        List<TriggerTradeRequestEntity> existing = triggerTradeRequestRepository.findDailySourceInstrumentRequests(
                request.getSource().trim(), scripCode, request.getUserId(),
                day.atStartOfDay(), day.plusDays(1).atStartOfDay());
        return existing == null || existing.isEmpty() ? null : existing.get(0);
    }

    private boolean isDailySingleEntrySource(String source) {
        return "StockBazaari".equalsIgnoreCase(source)
                || "Sharekhan".equalsIgnoreCase(source);
    }

    private java.time.Clock entryClock = java.time.Clock.system(MARKET_ZONE);
    private final Object[] optionFundsLocks = java.util.stream.IntStream.range(0, 128)
            .mapToObj(i -> new Object()).toArray();
    private record RecentOptionAdmission(double amount, java.time.Instant until) {}
    private final java.util.concurrent.ConcurrentMap<Long, java.util.List<RecentOptionAdmission>> recentOptionAdmissions = new java.util.concurrent.ConcurrentHashMap<>();
    private double recentOptionCommitments(Long account) {
        var entries = recentOptionAdmissions.get(account);
        if (entries == null) return 0d;
        entries.removeIf(entry -> !entryClock.instant().isBefore(entry.until()));
        if (entries.isEmpty()) recentOptionAdmissions.remove(account);
        return entries.stream().mapToDouble(RecentOptionAdmission::amount).sum();
    }

    private final java.util.concurrent.ConcurrentMap<Long, java.time.Instant> optionFundsNextAttempt = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<Long> optionFundsReleasedAccounts = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** True only for queued live long options whose three levels use option premiums. */
    public boolean isFundsManagedOptionRequest(TriggerTradeRequestEntity request) {
        if (request == null || !hasOptionType(request.getOptionType()) || usesSpotForEntry(request)
                || spotFlag(request.getUseSpotForSl(), request.getUseSpotPrice())
                || spotFlag(request.getUseSpotForTarget(), request.getUseSpotPrice())
                || TradeSide.isShort(request) || isBigTradePlusRequest(request)
                || request.getBrokerCredentialsId() == null
                || org.com.sharekhan.strategy.mcx.NaturalGasSession.owns(request.getSource())
                || org.com.sharekhan.strategy.straddle.ExpiryLongStraddleStrategy.owns(request.getSource())) return false;
        return brokerCredentialsRepository.findById(request.getBrokerCredentialsId())
                .map(b -> java.util.Set.of("sharekhan", "dhan", "mstock").contains(
                        Objects.toString(b.getBrokerName(), "").toLowerCase(java.util.Locale.ROOT))).orElse(false);
    }

    private boolean spotFlag(Boolean granular, Boolean legacy) {
        return Boolean.TRUE.equals(granular) || (granular == null && Boolean.TRUE.equals(legacy));
    }

    /** Called only after a confirmed exit is persisted. Actual broker balance is fetched on retry. */
    public void brokerFundsMayBeReleased(TriggeredTradeSetupEntity exited) {
        if (exited != null && exited.getBrokerCredentialsId() != null) optionFundsReleasedAccounts.add(exited.getBrokerCredentialsId());
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${app.option-entry-funds.poll-ms:5000}")
    public void retryFundsManagedOptionRequests() {
        var now = LocalDateTime.now(entryClock);
        if (now.getDayOfWeek() == java.time.DayOfWeek.SATURDAY || now.getDayOfWeek() == java.time.DayOfWeek.SUNDAY
                || now.toLocalTime().isBefore(LocalTime.of(9, 20)) || !now.toLocalTime().isBefore(INTRADAY_ENTRY_CUTOFF)) return;
        var released = new java.util.HashSet<>(optionFundsReleasedAccounts);
        optionFundsReleasedAccounts.removeAll(released);
        var requests = triggerTradeRequestRepository.findByStatus(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION);
        requests.stream().sorted(java.util.Comparator.comparing(TriggerTradeRequestEntity::getId)).forEach(request -> {
            try {
                if (!isFundsManagedOptionRequest(request)) return;
                var expiry = parseFutureExpiry(request.getExpiry());
                if (expiry == null || expiry.isBefore(now.toLocalDate())
                        || (isIntradayRequest(request) && (request.getCreatedAt() == null || !request.getCreatedAt().toLocalDate().equals(now.toLocalDate())))) return;
                var price = ltpCacheService.getLtp(request.getScripCode());
                if (price == null || !Double.isFinite(price) || price <= 0 || request.getEntryPrice() == null
                        || price > request.getEntryPrice() * 1.10
                        || (request.getTarget1() != null && price >= request.getTarget1())) return;
                var observed = ltpCacheService.getObservedAt(request.getScripCode());
                if (observed == null || observed.isBefore(now.minusSeconds(15)) || observed.isAfter(now.plusSeconds(1))) return;
                if (released.contains(request.getBrokerCredentialsId())) optionFundsNextAttempt.remove(request.getId());
                tryPlaceBrokerSideEntryOrder(request);
            } catch (Exception ignored) { log.debug("Deferred option funds retry for request {}", request.getId()); }
        });
    }

    private void tryPlaceBrokerSideEntryOrder(TriggerTradeRequestEntity requestEntity) {
        tryPlaceBrokerSideEntryOrder(requestEntity, false);
    }

    /**
     * Moves a nearby BTP breakout to Sharekhan as a stop-limit BKT bracket.
     * The broker only receives it inside the configured pre-arm band, avoiding
     * margin being blocked by every distant candidate.
     */
    public void maybePreArmBigTradePlusEntry(TriggerTradeRequestEntity requestEntity, double referencePrice) {
        if (!isBigTradePlusRequest(requestEntity)
                || !Double.isFinite(referencePrice)
                || referencePrice <= 0d
                || requestEntity.getEntryPrice() == null
                || !Double.isFinite(requestEntity.getEntryPrice())
                || requestEntity.getEntryPrice() <= 0d
                || (org.com.sharekhan.strategy.SpotAtrPreviousDayBigTradePlusSellStrategy.isSell(requestEntity.getSource())
                    ? referencePrice <= requestEntity.getEntryPrice() : referencePrice >= requestEntity.getEntryPrice())) {
            return;
        }
        double prearmPercent = bigTradePlusPrearmPercent;
        if (!Double.isFinite(prearmPercent) || prearmPercent <= 0d) {
            return;
        }
        double prearmFloor = requestEntity.getEntryPrice() * (1d - prearmPercent / 100d);
        if (org.com.sharekhan.strategy.SpotAtrPreviousDayBigTradePlusSellStrategy.isSell(requestEntity.getSource())
                ? referencePrice > requestEntity.getEntryPrice() * (1d + prearmPercent / 100d)
                : referencePrice < prearmFloor) {
            return;
        }
        log.info("BTP_PREARM_WINDOW | requestId={} | symbol={} | ltp={} | entry={} | band={}%%",
                requestEntity.getId(), requestEntity.getSymbol(), formatPrice(referencePrice),
                formatPrice(requestEntity.getEntryPrice()), formatPercent(prearmPercent));
        tryPlaceBrokerSideEntryOrder(requestEntity, true);
    }

    private void tryPlaceBrokerSideEntryOrder(TriggerTradeRequestEntity requestEntity, boolean allowBigTradePlus) {
        if (onboardingAccess != null) {
            try { onboardingAccess.requireOnboardedReady(requestEntity.getAppUserId(), requestEntity.getBrokerCredentialsId()); }
            catch (org.springframework.web.server.ResponseStatusException | org.springframework.security.access.AccessDeniedException ex) {
                log.info("Skipping entry request {} because its broker is not enabled and connected", requestEntity.getId());
                return;
            }
        }
        if (isIntradayRequest(requestEntity) && !isIntradayEntryWindowOpen(requestEntity.getSource())) {
            log.info("Skipping broker-side intraday entry request {} after the {} IST cutoff",
                    requestEntity.getId(), INTRADAY_ENTRY_CUTOFF);
            return;
        }
        if (isStockBazaariEquity(requestEntity) && !isEquityMarketOpen()) {
            log.info("Deferring StockBazaari equity entry request {} until the market opens", requestEntity.getId());
            return;
        }
        if (!isBrokerSideEntryTriggerEligible(requestEntity, allowBigTradePlus)) {
            return;
        }

        BrokerContext ctx = resolveBrokerContext(requestEntity.getBrokerCredentialsId(), requestEntity.getAppUserId());
        if (!isBrokerContextUsable(ctx)) {
            log.debug("Skipping broker-side entry trigger for request {} because broker context is unavailable",
                    requestEntity.getId());
            return;
        }

        try {
            Broker.fromDisplayName(ctx.getBrokerName());
        } catch (Exception e) {
            log.debug("Skipping broker-side entry trigger for request {} because broker {} is unsupported",
                    requestEntity.getId(), ctx.getBrokerName());
            return;
        }

        BrokerService brokerService = brokerServiceFactory.getService(ctx.getBrokerName());
        if (org.com.sharekhan.strategy.SpotAtrPreviousDayBigTradePlusSellStrategy.isSell(requestEntity.getSource())
                && !(brokerService instanceof org.com.sharekhan.service.broker.SharekhanBrokerService)) return;
        if (!(brokerService instanceof TriggerPriceEntryBrokerService triggerPriceEntryBroker)) {
            log.debug("Skipping broker-side entry trigger for request {} because broker service {} does not support trigger-price entries",
                    requestEntity.getId(), brokerService != null ? brokerService.getClass().getSimpleName() : "null");
            return;
        }

        String requestLockKey = buildEntryLockKey(requestEntity);
        try {
            orderPlacementGuard.withLock(requestLockKey, ORDER_LOCK_TIMEOUT, () -> {
                // Register before the database claim: recovery must see ownership throughout the HTTP call.
                if (!brokerTriggerEntriesInFlight.add(requestEntity.getId())) {
                    return null;
                }
                try {
                    if (isFundsManagedOptionRequest(requestEntity)) {
                        synchronized (optionFundsLocks[Math.floorMod(ctx.getBrokerCredentialsId().hashCode(), optionFundsLocks.length)]) {
                            var next = optionFundsNextAttempt.get(requestEntity.getId());
                            if (next == null || !entryClock.instant().isBefore(next)) {
                                optionFundsNextAttempt.put(requestEntity.getId(), entryClock.instant().plusSeconds(30));
                                placeBrokerSideEntryOrderWithClaim(requestEntity, ctx, triggerPriceEntryBroker, allowBigTradePlus);
                            }
                        }
                    } else {
                        placeBrokerSideEntryOrderWithClaim(requestEntity, ctx, triggerPriceEntryBroker, allowBigTradePlus);
                    }
                } finally {
                    brokerTriggerEntriesInFlight.remove(requestEntity.getId());
                }
                return null;
            });
        } catch (OrderPlacementGuard.LockAcquisitionException e) {
            log.warn("⚠️ Broker-side entry trigger skipped for request {} because another entry placement is in progress: {}",
                    requestEntity.getId(), e.getMessage());
        } catch (Exception e) {
            log.warn("⚠️ Broker-side entry trigger attempt failed for request {}. Keeping earlier trigger flow active: {}",
                    requestEntity.getId(), e.getMessage());
            log.debug("Broker-side entry trigger failure", e);
        }
    }

    private void placeBrokerSideEntryOrderWithClaim(TriggerTradeRequestEntity requestEntity,
                                                    BrokerContext ctx,
                                                    TriggerPriceEntryBrokerService brokerService,
                                                    boolean allowBigTradePlus) {
        TriggerTradeRequestEntity latest = triggerTradeRequestRepository.findById(requestEntity.getId()).orElse(requestEntity);
        if(runCoordinator!=null && !runCoordinator.isOpen(latest.getStrategyRunId())) return;
        if (!isBrokerSideEntryTriggerEligible(latest, allowBigTradePlus)) {
            return;
        }

        if (isFundsManagedOptionRequest(latest) && !triggeredTradeRepo.findByTriggerRequestId(latest.getId()).isEmpty()) return;

        int claimed = triggerTradeRequestRepository.claimIfStatusEquals(
                latest.getId(),
                TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION.name(),
                TriggeredTradeStatus.ENTRY_SUBMITTING.name());
        if (claimed != 1) {
            log.debug("Broker-side entry trigger request {} was not claimable; current flow will handle it", latest.getId());
            return;
        }

        latest.setStatus(TriggeredTradeStatus.ENTRY_SUBMITTING);
        requestEntity.setStatus(TriggeredTradeStatus.ENTRY_SUBMITTING);
        boolean brokerAccepted = false;
        boolean brokerAttempted = false;
        double optionFundsRequired = 0d;

        try {
            double entryPrice = isBigTradePlusRequest(latest)
                    ? latest.getEntryPrice() : normalisePriceToTick(latest.getEntryPrice());
            double limitPrice = isBigTradePlusRequest(latest)
                    ? normalisePriceToTick(entryPrice + (org.com.sharekhan.strategy.SpotAtrPreviousDayBigTradePlusSellStrategy.isSell(latest.getSource()) ? -ENTRY_TICK_SIZE : ENTRY_TICK_SIZE))
                    : brokerTriggerEntryLimitPrice(entryPrice);
            TriggeredTradeSetupEntity pendingTrade = buildPendingEntryTradeFromRequest(latest, LocalDateTime.now(), ctx);
            if (isFundsManagedOptionRequest(latest)) {
                var available = brokerService.availableOptionBuyingFunds(pendingTrade, ctx);
                double premium = limitPrice * (pendingTrade.getQuantity() == null ? 0 : pendingTrade.getQuantity());
                double required = premium + Math.max(100d, premium * 0.01d);
                optionFundsRequired = required;
                double recentCommitments = recentOptionCommitments(ctx.getBrokerCredentialsId());
                if (available == null || available.isEmpty() || !Double.isFinite(available.getAsDouble())
                        || premium <= 0 || !Double.isFinite(required) || available.getAsDouble() - recentCommitments < required) {
                    String reason = available == null || available.isEmpty() || !Double.isFinite(available.getAsDouble())
                            ? "BROKER_FUNDS_UNAVAILABLE" : "WAITING_FOR_BROKER_FUNDS";
                    String comment = "No broker order submitted. Waiting for available funds; required including reserve: " + formatPrice(required);
                    int reverted = triggerTradeRequestRepository.claimIfStatusEqualsWithOutcome(latest.getId(),
                            TriggeredTradeStatus.ENTRY_SUBMITTING.name(), TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION.name(), reason, comment);
                    if (reverted == 1) {
                        latest.setStatus(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION);
                        requestEntity.setStatus(latest.getStatus());
                        latest.setReason(reason); latest.setComment(comment);
                        requestEntity.setReason(reason); requestEntity.setComment(comment);
                    }
                    return;
                }
                // Clear an earlier wait diagnostic only while this worker owns the claim.
                triggerTradeRequestRepository.claimIfStatusEqualsWithOutcome(latest.getId(),
                        TriggeredTradeStatus.ENTRY_SUBMITTING.name(), TriggeredTradeStatus.ENTRY_SUBMITTING.name(), null, null);
                latest.setReason(null); latest.setComment(null);
                requestEntity.setReason(null); requestEntity.setComment(null);
            }
            TradeEventLogger.logOrderAttempt("ENTRY_TRIGGER", pendingTrade, 1, "PLACE_TRIGGER", limitPrice, null);

            if (!sharedDecisionExecutable()) throw new InvalidTradeRequestException("Shared strategy signal expired before order submission; no order submitted");
            if (optionFundsRequired > 0) {
                // Brief conservative shadow covers sequential reads before the broker reflects a new debit.
                recentOptionAdmissions.computeIfAbsent(ctx.getBrokerCredentialsId(), key -> new java.util.ArrayList<>())
                        .add(new RecentOptionAdmission(optionFundsRequired, entryClock.instant().plusSeconds(30)));
            }
            brokerAttempted = true;
            OrderPlacementResult result = brokerService.placeTriggerPriceEntryOrder(pendingTrade, ctx, entryPrice, limitPrice);
            if (result != null && result.getAttemptedPrice() == null) {
                result.setAttemptedPrice(limitPrice);
            }

            if (result == null || !result.isSuccess() || !isUsableBrokerOrderId(result.getOrderId())) {
                String reason = result != null && result.getRejectionReason() != null
                        ? result.getRejectionReason()
                        : "Broker-side entry trigger was not accepted";
                TradeEventLogger.logOrderRejected(
                        "ENTRY_TRIGGER",
                        pendingTrade,
                        reason,
                        limitPrice,
                        result != null ? result.getAttemptedPrice() : limitPrice);
                if (result != null && !result.isSuccess() && result.isDefinitiveBrokerRejection()) {
                    int rejected = triggerTradeRequestRepository.claimIfStatusEqualsWithOutcome(
                            latest.getId(), TriggeredTradeStatus.ENTRY_SUBMITTING.name(),
                            TriggeredTradeStatus.REJECTED.name(), reason,
                            "Broker rejected the entry submission; automatic retry is disabled.");
                    if (rejected == 1) {
                        latest.setStatus(TriggeredTradeStatus.REJECTED);
                        latest.setReason(reason);
                        latest.setComment("Broker rejected the entry submission; automatic retry is disabled.");
                        requestEntity.setStatus(latest.getStatus());
                        requestEntity.setReason(latest.getReason());
                        requestEntity.setComment(latest.getComment());
                        auditEntryOutcome(pendingTrade, "ENTRY_REJECTED", reason, result.getOrderId(), result);
                    }
                    log.warn("Broker rejected entry request {}; terminal transition count={}", latest.getId(), rejected);
                    return;
                }
                if (isFundsManagedOptionRequest(latest)) {
                    // No reliable order identity: retain the submission claim for reconciliation.
                    log.warn("Option entry request {} needs broker reconciliation before retry", latest.getId());
                    return;
                }
                revertBrokerSideEntryClaim(latest, requestEntity);
                log.warn("⚠️ Broker-side entry trigger rejected for request {}. Continuing earlier websocket trigger flow. Reason={}",
                        latest.getId(), reason);
                return;
            }

            brokerAccepted = true;
            pendingTrade.setOrderId(result.getOrderId());

            if (isOrderPlacementFilled(result)) {
                applyImmediateEntryExecution(pendingTrade, result);
            }

            TriggeredTradeSetupEntity savedTrade = triggeredTradeRepo.save(pendingTrade);
            TradeEventLogger.logOrderAccepted("ENTRY_TRIGGER", savedTrade, result, entryPrice);

            if (TriggeredTradeStatus.EXECUTED.equals(savedTrade.getStatus())) {
                TradeEventLogger.logOrderExecuted("ENTRY", savedTrade, result.getExecutedPrice(), result.getStatus());
                handleEntryOrderExecution(savedTrade);
                sendEntryExecutedNotification(savedTrade);
            } else {
                publishOrderPlaced(savedTrade);
                scheduleBrokerTriggerEntryChase(savedTrade);
            }

            log.info("✅ Broker-side entry trigger placed for request {} orderId={} triggerPrice={} limitPrice={}",
                    latest.getId(), result.getOrderId(), formatPrice(entryPrice), formatPrice(limitPrice));
        } catch (Exception e) {
            if (!brokerAccepted) {
                if (brokerAttempted && isFundsManagedOptionRequest(latest)) {
                    // No reliable order identity: retain the submission claim for reconciliation.
                    log.warn("Option entry request {} needs broker reconciliation before retry", latest.getId());
                    return;
                }
                revertBrokerSideEntryClaim(latest, requestEntity);
                log.warn("⚠️ Broker-side entry trigger failed before broker acceptance for request {}. Earlier trigger flow remains active: {}",
                        latest.getId(), e.getMessage());
                return;
            }
            log.error("❌ Broker-side entry trigger was accepted for request {}, but local persistence/monitoring failed: {}",
                    latest.getId(), e.getMessage(), e);
        }
    }

    private boolean isBrokerSideEntryTriggerEligible(TriggerTradeRequestEntity requestEntity,
                                                      boolean allowBigTradePlus) {
        return requestEntity != null
                && requestEntity.getId() != null
                && TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION.equals(requestEntity.getStatus())
                && requestEntity.getEntryPrice() != null
                && requestEntity.getEntryPrice() > 0d
                && (allowBigTradePlus || !isBigTradePlusRequest(requestEntity))
                && (hasOptionType(requestEntity.getOptionType())
                    || isStockBazaariEquity(requestEntity)
                    || (allowBigTradePlus && isBigTradePlusRequest(requestEntity)))
                && !usesSpotForEntry(requestEntity);
    }

    private boolean isBigTradePlusRequest(TriggerTradeRequestEntity requestEntity) {
        return requestEntity != null
                && "BIGTRADEPLUS".equalsIgnoreCase(requestEntity.getBrokerProductType());
    }

    /** Called by the market-open scheduler for equity signals received before 09:15 IST. */
    public int placePendingStockBazaariEquityEntriesAtMarketOpen() {
        int submitted = 0;
        for (TriggerTradeRequestEntity request : triggerTradeRequestRepository
                .findByStatus(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION)) {
            if (!isStockBazaariEquity(request)) {
                continue;
            }
            tryPlaceBrokerSideEntryOrder(request);
            submitted++;
        }
        return submitted;
    }

    private boolean isStockBazaariEquity(TriggerTradeRequestEntity request) {
        return request != null
                && "StockBazaari".equalsIgnoreCase(request.getSource())
                && !hasOptionType(request.getOptionType())
                && ("NC".equalsIgnoreCase(request.getExchange()) || "BC".equalsIgnoreCase(request.getExchange()));
    }

    private boolean isEquityMarketOpen() {
        LocalTime time = LocalDateTime.now(entryClock).toLocalTime();
        return !time.isBefore(LocalTime.of(9, 15)) && !time.isAfter(LocalTime.of(15, 30));
    }

    /**
     * Applies to every intraday instrument, not just equities.  The broker-side
     * trigger path bypasses PriceTriggerService, so it must enforce the same
     * cutoff itself.
     */
    boolean isIntradayEntryWindowOpen() {
        LocalTime time = LocalDateTime.now(entryClock).toLocalTime();
        return time.isBefore(INTRADAY_ENTRY_CUTOFF);
    }

    boolean isIntradayEntryWindowOpen(String source) {
        if (org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(source)) return entryQuoteWindowOpen(source);
        return org.com.sharekhan.strategy.mcx.NaturalGasSession.owns(source)
                ? org.com.sharekhan.strategy.mcx.NaturalGasSession.entryAllowed(LocalDateTime.now(entryClock))
                : isIntradayEntryWindowOpen();
    }

    private boolean isIntradayRequest(TriggerTradeRequestEntity request) {
        return request != null && Boolean.TRUE.equals(request.getIntraday());
    }

    /**
     * Cancels broker-held intraday entry triggers at the cutoff.  These orders
     * are already at the broker and therefore cannot be stopped by merely
     * disabling websocket trigger evaluation.
     */
    public int cancelPendingIntradayEntryOrdersAtCutoff() {
        int cancelled = 0;
        for (TriggeredTradeSetupEntity trade : triggeredTradeRepo
                .findByIntradayTrueAndStatus(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION)) {
            if (org.com.sharekhan.strategy.mcx.NaturalGasSession.owns(trade.getSource())) continue;
            if (trade.getOrderId() == null || trade.getOrderId().isBlank()) {
                continue;
            }
            try {
                BrokerContext context = resolveBrokerContext(trade.getBrokerCredentialsId(), trade.getAppUserId());
                if (context == null || context.getBrokerName() == null) {
                    log.warn("Cannot cancel cutoff entry order {} for trade {}: broker context unavailable",
                            trade.getOrderId(), trade.getId());
                    continue;
                }
                BrokerService brokerService = brokerServiceFactory.getService(context.getBrokerName());
                if (!(brokerService instanceof ModifiableEntryBrokerService modifiableEntryBroker)) {
                    log.warn("Cannot cancel cutoff entry order {} for trade {}: broker does not support entry cancellation",
                            trade.getOrderId(), trade.getId());
                    continue;
                }
                modifiableEntryBroker.cancelEntryOrder(trade, context, trade.getOrderId());
                trade.setStatus(TriggeredTradeStatus.REJECTED);
                trade.setReason("INTRADAY_ENTRY_CUTOFF");
                trade.setComment("Open entry order cancelled at the 15:20 IST intraday cutoff.");
                triggeredTradeRepo.save(trade);
                syncLinkedEntryRequestStatus(trade, TriggeredTradeStatus.REJECTED);
                cancelled++;
                log.info("Cancelled pending intraday entry order {} for trade {} at cutoff",
                        trade.getOrderId(), trade.getId());
            } catch (Exception e) {
                // Keep the trade pending when the broker has not confirmed the
                // cancellation, so status polling can still observe a late fill.
                log.error("Failed cancelling pending intraday entry order {} for trade {} at cutoff: {}",
                        trade.getOrderId(), trade.getId(), e.getMessage(), e);
            }
        }
        return cancelled;
    }

    private boolean usesSpotForEntry(TriggerTradeRequestEntity requestEntity) {
        if (requestEntity == null) {
            return false;
        }
        return Boolean.TRUE.equals(requestEntity.getUseSpotForEntry())
                || (requestEntity.getUseSpotForEntry() == null && Boolean.TRUE.equals(requestEntity.getUseSpotPrice()));
    }

    private void revertBrokerSideEntryClaim(TriggerTradeRequestEntity latest,
                                            TriggerTradeRequestEntity originalReference) {
        if (latest == null || latest.getId() == null) {
            return;
        }
        int reverted = triggerTradeRequestRepository.claimIfStatusEquals(
                latest.getId(),
                TriggeredTradeStatus.ENTRY_SUBMITTING.name(),
                TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION.name());
        if (reverted == 1) {
            latest.setStatus(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION);
            if (originalReference != null) {
                originalReference.setStatus(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION);
            }
        } else {
            log.warn("Unable to revert broker-side entry trigger claim for request {}. It may have been handled by another flow.",
                    latest.getId());
        }
    }

    @Autowired private org.com.sharekhan.mstock.MStockSubmissionStore mStockSubmissions;

    /** Rebuild only an already submitted, broker-identified entry. Never invokes a placement adapter. */
    @org.springframework.transaction.annotation.Transactional
    public boolean recoverMStockSubmittedEntry(Long requestId,Long credentialId,String tag) {
        if(isBrokerTriggerEntryInFlight(requestId))return false;
        var request=triggerTradeRequestRepository.findByIdForReconciliation(requestId).orElse(null);
        if(request==null || !Objects.equals(request.getBrokerCredentialsId(),credentialId)
                || !triggeredTradeRepo.findByTriggerRequestId(requestId).isEmpty())return false;
        var context=resolveBrokerContext(credentialId,request.getAppUserId());
        if(context==null||!"MStock".equalsIgnoreCase(context.getBrokerName()))return false;
        String key="ENTRY:REQUEST:"+requestId+":"+Objects.toString(request.getGapReentryCount(),"0");
        var attempt=mStockSubmissions.latest(credentialId,key).orElse(null);
        if(attempt==null||!tag.equals(attempt.tag()))return false;
        var service=brokerServiceFactory.getService(context.getBrokerName());
        if(!(service instanceof org.com.sharekhan.service.broker.MStockBrokerService broker))return false;
        var trade=buildPendingEntryTradeFromRequest(request,request.getCreatedAt(),context);
        trade.setBrokerExecutionProduct(TradeSide.isShort(trade)?"MIS":Set.of("NF","BF").contains(trade.getExchange())?"NRML":"CNC");
        trade.setOrderId("MSTOCK-TAG-"+tag);
        var response=broker.fetchOrderStatus(trade,context,trade.getOrderId());
        if(response==null || response.optJSONArray("data")==null)return false;
        trade.setOrderId(response.getString("resolvedOrderId"));
        trade.setComment("Recovered durable MStock submission; broker confirmation pending.");
        boolean closed=response.optJSONObject("externalClose")!=null;
        if(closed)MStockExternalClose.apply(trade,response.getJSONObject("externalClose"));
        var saved=triggeredTradeRepo.saveAndFlush(trade);
        request.setStatus(closed?TriggeredTradeStatus.EXECUTED:TriggeredTradeStatus.ENTRY_SUBMITTING);
        request.setReason(null);request.setComment("Recovered existing MStock submission; no entry replayed.");
        triggerTradeRequestRepository.save(request);
        if(!closed) {
            Runnable publish=()->eventPublisher.publishEvent(new OrderPlacedEvent(saved));
            if(TransactionSynchronizationManager.isSynchronizationActive())TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){@Override public void afterCommit(){publish.run();}});
            else publish.run();
        }
        return true;
    }

    private TriggeredTradeSetupEntity buildPendingEntryTradeFromRequest(TriggerTradeRequestEntity requestEntity,
                                                                        LocalDateTime triggeredAt,
                                                                        BrokerContext brokerContext) {
        TriggeredTradeSetupEntity trade = new TriggeredTradeSetupEntity();
        trade.setTriggerRequestId(requestEntity.getId());
        trade.setStatus(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION);
        trade.setTriggeredAt(triggeredAt != null ? triggeredAt : LocalDateTime.now());
        trade.setScripCode(requestEntity.getScripCode());
        trade.setBrokerCredentialsId(brokerContext != null && brokerContext.getBrokerCredentialsId() != null
                ? brokerContext.getBrokerCredentialsId()
                : requestEntity.getBrokerCredentialsId());
        trade.setAppUserId(requestEntity.getAppUserId());
        trade.setExchange(requestEntity.getExchange());
        trade.setSymbol(requestEntity.getSymbol());
        trade.setQuantity(requestEntity.getQuantity());
        trade.setLots(requestEntity.getLots());
        trade.setTslEnabled(resolveTslEnabled(requestEntity.getTslEnabled(), requestEntity.getSource(), requestEntity.getLots(),
                requestEntity.getTarget2(), requestEntity.getTarget3()));
        trade.setInstrumentType(requestEntity.getInstrumentType());
        trade.setStrikePrice(requestEntity.getStrikePrice());
        trade.setOptionType(requestEntity.getOptionType());
        trade.setExpiry(requestEntity.getExpiry());
        trade.setIntraday(requestEntity.getIntraday());
        trade.setEntryPrice(requestEntity.getEntryPrice());
        trade.setStopLoss(requestEntity.getStopLoss());
        trade.setTarget1(requestEntity.getTarget1());
        trade.setTarget2(requestEntity.getTarget2());
        trade.setTarget3(requestEntity.getTarget3());
        trade.setTrailingSl(requestEntity.getTrailingSl());
        trade.setUseSpotForEntry(requestEntity.getUseSpotForEntry());
        trade.setUseSpotForSl(requestEntity.getUseSpotForSl());
        trade.setUseSpotForTarget(requestEntity.getUseSpotForTarget());
        trade.setUseSpotPrice(requestEntity.getUseSpotPrice());
        trade.setSpotScripCode(requestEntity.getSpotScripCode());
        trade.setSource(requestEntity.getSource()); trade.setEntryAction(requestEntity.getEntryAction());
        trade.setStrategyRunId(requestEntity.getStrategyRunId());
        trade.setStrategyDecision(requestEntity.getStrategyDecision());
        trade.setExecutionSettings(requestEntity.getExecutionSettings()==null ? null : requestEntity.getExecutionSettings().copy());
        trade.setBrokerProductType(requestEntity.getBrokerProductType());
        trade.setGapProtectionEnabled(requestEntity.getGapProtectionEnabled());
        trade.setGapDayOpen(requestEntity.getGapDayOpen());
        trade.setGapPreviousClose(requestEntity.getGapPreviousClose());
        trade.setGapStopLoss(requestEntity.getGapStopLoss());
        trade.setGapReentryCount(requestEntity.getGapReentryCount());
        return trade;
    }

    private void applyImmediateEntryExecution(TriggeredTradeSetupEntity trade,
                                              OrderPlacementResult result) {
        trade.setStatus(TriggeredTradeStatus.EXECUTED);
        trade.setEntryAt(LocalDateTime.now());

        Double executedPrice = result != null && result.getExecutedPrice() != null
                ? result.getExecutedPrice()
                : trade.getEntryPrice();
        if (executedPrice == null) {
            return;
        }

        Double originalEntryPrice = trade.getEntryPrice();
        trade.setActualEntryPrice(executedPrice);

        boolean isSharekhanSource = isSharekhanSource(trade.getSource());
        if (!isSharekhanSource && !org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(trade.getSource())) {
            if (originalEntryPrice != null) {
                double diff = executedPrice - originalEntryPrice;
                if (Math.abs(diff) > 0.0001) {
                    log.info("Applying entry fill adjustments for broker-side entry trade due to immediate execution price difference: {}. OriginalEntry={}, Executed={}",
                            diff, originalEntryPrice, executedPrice);
                    if (trade.getStopLoss() != null) {
                        trade.setStopLoss(trade.getStopLoss() + diff);
                    }
                    adjustTargetsForEntryPrice(trade, diff);
                }
            }
            trade.setEntryPrice(executedPrice);
        }
    }

    private void publishOrderPlaced(TriggeredTradeSetupEntity trade) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    eventPublisher.publishEvent(new OrderPlacedEvent(trade));
                }
            });
        } else {
            eventPublisher.publishEvent(new OrderPlacedEvent(trade));
        }
    }

    private ScriptMasterEntity resolveScriptForRequest(TriggerRequest request, boolean isNoStrikeExchange) {
        if (request == null) {
            throw new InvalidTradeRequestException("Trade request cannot be null");
        }

        if (org.com.sharekhan.strategy.mcx.NaturalGasSession.owns(request.getSource())) {
            var exact = scriptMasterRepository.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("MX", org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.COMMODITY_SOURCE.equalsIgnoreCase(request.getSource())?request.getInstrument():"NATURALGAS").stream()
                    .filter(r -> Objects.equals(r.getExpiry(), request.getExpiry()) && Objects.equals(r.getOptionType(), request.getOptionType())
                            && Objects.equals(r.getStrikePrice(), request.getStrikePrice())).toList();
            if (exact.size() != 1) throw new InvalidTradeRequestException("Exact MCX option contract is missing or ambiguous");
            return exact.get(0);
        }
        String instrument = request.getInstrument();
        if (instrument == null || instrument.isBlank()) {
            throw new InvalidTradeRequestException("Instrument is required");
        }

        final String exch = request.getExchange() == null ? null : request.getExchange().toUpperCase(Locale.ROOT);

        if (org.com.sharekhan.strategy.FnoBtstRules.SOURCE.equalsIgnoreCase(request.getSource())) {
            var matches = scriptMasterRepository.findBtstStockCalls(instrument.toUpperCase(Locale.ROOT)).stream()
                    .filter(contract -> Objects.equals(exch, contract.getExchange())
                            && Objects.equals(request.getExpiry(), contract.getExpiry())
                            && Objects.equals(request.getStrikePrice(), contract.getStrikePrice()))
                    .toList();
            if (matches.size() != 1 || !"CE".equals(request.getOptionType()))
                throw new InvalidTradeRequestException("Exact BTST NSE stock call is missing or ambiguous");
            return matches.getFirst();
        }

        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("dd/MM/yyyy");
        ZoneId zoneId = ZoneId.of("Asia/Kolkata");
        LocalDateTime now = LocalDateTime.now(zoneId);
        LocalTime cutoff = optionExpiryCutoff(request);

        if (!isNoStrikeExchange && request.getExpiry() == null && request.getStrikePrice() != null && Double.compare(request.getStrikePrice(), 0.0) != 0) {
            List<String> allExpiryStrings = scriptMasterRepository.findAllExpiriesByTradingSymbolAndStrikePriceAndOptionType(
                    request.getInstrument(),
                    request.getStrikePrice(),
                    request.getOptionType()
            );

            Optional<LocalDate> latestExpiryOpt = allExpiryStrings.stream()
                    .map(s -> {
                        try {
                            return LocalDate.parse(s, formatter);
                        } catch (DateTimeParseException e) {
                            return null;
                        }
                    })
                    .filter(Objects::nonNull)
                    .filter(expiryDate -> {
                        return isTradableExpiry(expiryDate, now, cutoff);
                    })
                    .min(Comparator.naturalOrder());

            if (latestExpiryOpt.isPresent()) {
                request.setExpiry(latestExpiryOpt.get().format(formatter));
            } else {
                throw new RuntimeException("No valid expiry found for the given instrument and strike price");
            }
        }

        if (isNoStrikeExchange) {
            if (exch == null) {
                throw new RuntimeException("Exchange is required for equity instruments");
            }
            Optional<ScriptMasterEntity> opt = scriptMasterRepository.findByExchangeAndTradingSymbolAndStrikePriceIsNullAndExpiryIsNull(
                    exch, instrument
            );
            if (opt.isPresent()) {
                return opt.get();
            }

            List<ScriptMasterEntity> allForExchange = scriptMasterRepository.findByExchangeIgnoreCase(exch);
            if (allForExchange == null) {
                allForExchange = List.of();
            }
            Optional<ScriptMasterEntity> match = allForExchange.stream()
                    .filter(s -> s.getTradingSymbol() != null && s.getTradingSymbol().equalsIgnoreCase(instrument))
                    .filter(s -> (s.getStrikePrice() == null || Double.compare(s.getStrikePrice(), 0.0) == 0)
                            && (s.getExpiry() == null || s.getExpiry().isBlank()))
                    .findFirst();
            if (match.isPresent()) {
                return match.get();
            }

            // Fallback: try any tradingSymbol match irrespective of strike/expiry
            return allForExchange.stream()
                    .filter(s -> s.getTradingSymbol() != null && s.getTradingSymbol().equalsIgnoreCase(instrument))
                    .findFirst()
                    .orElseThrow(() -> new RuntimeException("Script not found in master DB for instrument on exchange " + exch + " (strike & expiry null)"));
        }

        return scriptMasterRepository.findByTradingSymbolAndStrikePriceAndOptionTypeAndExpiry(
                instrument,
                request.getStrikePrice(),
                request.getOptionType(),
                request.getExpiry()
        ).orElseThrow(() -> new RuntimeException("Script not found in master DB"));
    }

    LocalTime optionExpiryCutoff(TriggerRequest request) {
        return isMcxRequest(request) ? MCX_OPTION_EXPIRY_CUTOFF : DEFAULT_OPTION_EXPIRY_CUTOFF;
    }

    boolean isTradableExpiry(LocalDate expiryDate, LocalDateTime now, LocalTime cutoff) {
        LocalDateTime expiryCutoff = LocalDateTime.of(expiryDate, cutoff);
        return expiryDate.isAfter(now.toLocalDate()) ||
                (expiryDate.isEqual(now.toLocalDate()) && now.isBefore(expiryCutoff));
    }

    private boolean isMcxRequest(TriggerRequest request) {
        if (request == null) {
            return false;
        }
        String exchange = request.getExchange();
        if (exchange != null && exchange.equalsIgnoreCase("MX")) {
            return true;
        }
        String instrument = request.getInstrument();
        if (instrument == null || instrument.isBlank()) {
            return false;
        }
        String normalizedInstrument = instrument.replaceAll("[^A-Za-z0-9]", "")
                .toUpperCase(Locale.ROOT);
        return MCX_SYMBOLS.contains(normalizedInstrument);
    }

    /**
     * External signal APIs commonly label cash equities as NSE/BSE, while the
     * Sharekhan script master stores those segments as NC/BC.  Normalise at
     * the execution boundary as well as at the message-ingestion boundary so
     * direct API calls cannot be sent down the F&O lookup path.
     */
    private String normalizedEntryAction(TriggerRequest request) {
        boolean covered = org.com.sharekhan.coveredcall.CoveredCallRules.owns(request.getSource());
        if (covered && !org.com.sharekhan.coveredcall.CoveredCallRules.authorized(request))
            throw new InvalidTradeRequestException("Covered call entries require a server-owned reservation");
        boolean batman=org.com.sharekhan.strategy.batman.BatmanRules.owns(request.getSource());
        if(batman && (runCoordinator==null || !runCoordinator.ownsBatmanEntry(request)))
            throw new InvalidTradeRequestException("Batman entries require the server-owned strategy evaluation context");
        if (org.com.sharekhan.strategy.adxdmi.AdxDmiRules.owns(request.getSource()))
            throw new InvalidTradeRequestException("ADX DMI entries are owned by the Simulator paper strategy");
        if (org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.owns(request.getSource()))
            throw new InvalidTradeRequestException("Nifty three-candle entries are owned by the Simulator paper strategy");
        String action = request.getAction() == null ? (org.com.sharekhan.strategy.SpotAtrPreviousDayBigTradePlusSellStrategy.isSell(request.getSource()) ? "SELL" : "BUY") : request.getAction().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("BUY", "SELL").contains(action)) throw new InvalidTradeRequestException("Entry action must be BUY or SELL");
        if ("SELL".equals(action) && !batman && !covered && (!isCashEquityExchange(request.getExchange()) || (request.getOptionType() != null && !request.getOptionType().isBlank()) || !Boolean.TRUE.equals(request.getIntraday())))
            throw new InvalidTradeRequestException("SELL entries require intraday cash equity");
        if(batman && (!"NF".equals(request.getExchange()) || !Set.of("CE","PE").contains(request.getOptionType())
                || !Boolean.FALSE.equals(request.getIntraday()) || !Boolean.FALSE.equals(request.getTslEnabled()) || request.getStopLoss()!=null
                || request.getTarget1()!=null || request.getTarget2()!=null || request.getTarget3()!=null))
            throw new InvalidTradeRequestException("Batman uses carry-forward option legs with basket-owned exits");
        return action;
    }

    static void normalizeCashEquityExchange(TriggerRequest request) {
        if (request == null || request.getOptionType() != null && !request.getOptionType().isBlank()) {
            return;
        }
        if ("NSE".equalsIgnoreCase(request.getExchange())) {
            request.setExchange("NC");
        } else if ("BSE".equalsIgnoreCase(request.getExchange())) {
            request.setExchange("BC");
        }
    }

    private static boolean isCashEquityExchange(String exchange) {
        return "NC".equalsIgnoreCase(exchange) || "BC".equalsIgnoreCase(exchange);
    }

    private static void rejectAppNgSource(TriggerRequest request) {
        if (request != null && request.getSource() != null
                && org.com.sharekhan.appng.AppNgTrading.owns(request.getSource())) {
            throw new InvalidTradeRequestException("app_ng orders use the signed-in admin trigger endpoint");
        }
    }

    public TriggeredTradeSetupEntity executeQuickTrade(TriggerRequest request) {
        if (request == null) {
            throw new InvalidTradeRequestException("Quick trade request cannot be null");
        }

        rejectAppNgSource(request);
        if (request.getAction() != null && !"BUY".equalsIgnoreCase(request.getAction())) {
            throw new InvalidTradeRequestException("Quick trades currently support BUY instructions only");
        }

        normalizeCashEquityExchange(request);
        normalizedEntryAction(request);
        final String exch = request.getExchange() == null ? null : request.getExchange().toUpperCase(Locale.ROOT);
        final boolean isNoStrikeExchange = isCashEquityExchange(exch);

        ScriptMasterEntity script = resolveScriptForRequest(request, isNoStrikeExchange);

        if (request.getQuantity() == null || request.getQuantity() <= 0) {
            request.setQuantity(resolveQuickDefaultLots(request.getUserId()));
        }

        if (request.getQuantity() == null || request.getQuantity() <= 0) {
            throw new InvalidTradeRequestException("Quick trade quantity must be greater than zero");
        }

        Integer optionScripCode = script.getScripCode();
        Double ltp = null;
        boolean isMxExchange = "MX".equalsIgnoreCase(script.getExchange());
        if (!isMxExchange) {
            ltp = resolveEntryReferencePrice(optionScripCode, "executeQuickTrade");
            if (ltp == null) {
                log.warn("Quick trade LTP still unavailable for scrip {} after MStock fallback.", optionScripCode);
                throw new InvalidTradeRequestException("Live price unavailable for quick trade; please retry shortly");
            }
        }

        double entryPrice;
        if (ltp != null) {
            entryPrice = roundPrice(ltp);
        } else if (request.getEntryPrice() != null && request.getEntryPrice() > 0) {
            entryPrice = roundPrice(request.getEntryPrice());
        } else {
            throw new InvalidTradeRequestException("Entry price is required for MX exchange instruments");
        }
        double slPercent = resolvePercentageConfig(request.getUserId(), "quick_trade_sl_percent", 20.0);
        double targetPercent = resolvePercentageConfig(request.getUserId(), "quick_trade_target_percent", 40.0);
        double target2Percent = resolvePercentageConfig(request.getUserId(), "quick_trade_target2_percent", 0.0);

        Double stopLoss = slPercent > 0 ? roundPrice(entryPrice * (1 - slPercent / 100.0)) : null;
        Double target1 = targetPercent > 0 ? roundPrice(entryPrice * (1 + targetPercent / 100.0)) : null;
        Double target2 = target2Percent > 0 ? roundPrice(entryPrice * (1 + target2Percent / 100.0)) : null;

        request.setEntryPrice(entryPrice);
        request.setStopLoss(stopLoss);
        request.setTarget1(target1);
        request.setTarget2(target2);
        request.setTarget3(null);

        int lotSize = script.getLotSize() != null ? script.getLotSize() : 1;
        long finalQuantity = isNoStrikeExchange
                ? request.getQuantity().longValue()
                : (long) request.getQuantity() * lotSize;

        if (finalQuantity <= 0L) {
            throw new InvalidTradeRequestException("Computed quantity is not positive for quick trade");
        }

        Integer spotScripCode = request.getSpotScripCode();
        boolean useSpotForEntry = Boolean.TRUE.equals(request.getUseSpotForEntry());
        boolean useSpotForSl = Boolean.TRUE.equals(request.getUseSpotForSl());
        boolean useSpotForTarget = Boolean.TRUE.equals(request.getUseSpotForTarget());

        if (Boolean.TRUE.equals(request.getUseSpotPrice())) {
            useSpotForEntry = true;
            useSpotForSl = true;
            useSpotForTarget = true;
        }

        if (hasOptionType(request.getOptionType()) && spotScripCode == null) {
            spotScripCode = resolveSpotScripCodeForOption(request.getInstrument());
        }

        TriggerTradeRequestEntity entity = TriggerTradeRequestEntity.builder()
                .entryAction(normalizedEntryAction(request))
                .symbol(request.getInstrument())
                .scripCode(script.getScripCode())
                .exchange(script.getExchange())
                .instrumentType(script.getInstrumentType())
                .strikePrice(request.getStrikePrice())
                .optionType(request.getOptionType())
                .expiry(request.getExpiry())
                .entryPrice(entryPrice)
                .stopLoss(stopLoss)
                .target1(target1)
                .target2(target2)
                .target3(request.getTarget3())
                .trailingSl(request.getTrailingSl())
                .quantity(finalQuantity)
                .lots(request.getQuantity())
                .tslEnabled(resolveTslEnabled(request.getTslEnabled(), request.getSource(), request.getQuantity(),
                        request.getTarget2(), request.getTarget3()))
                .status(TriggeredTradeStatus.TRIGGERED)
                .createdAt(LocalDateTime.now())
                .intraday(request.getIntraday())
                .brokerCredentialsId(request.getBrokerCredentialsId())
                .appUserId(request.getUserId())
                .useSpotForEntry(useSpotForEntry)
                .useSpotForSl(useSpotForSl)
                .useSpotForTarget(useSpotForTarget)
                .useSpotPrice(request.getUseSpotPrice())
                .spotScripCode(spotScripCode)
                .source(request.getSource())
                .executionSettings(org.com.sharekhan.execution.TradeExecutionSettings.prepare(request.getExecutionSettings(), spotScripCode, request.getBrokerProductType()))
                .openingRuleReset(Boolean.FALSE)
                .gapReentryCount(0)
                .build();

        TriggerTradeRequestEntity saved = triggerTradeRequestRepository.save(entity);
        String key = entity.getExchange() + entity.getScripCode();
        webSocketSubscriptionService.subscribeToScrip(key);

        if (spotScripCode != null) {
            ScriptMasterEntity spotScript = scriptMasterRepository.findByScripCode(spotScripCode);
            if (spotScript != null) {
                subscribeToSpotFeed(spotScript);
            }
        }

        TriggeredTradeSetupEntity executed = executeTradeFromEntity(saved);
        if (executed == null) {
            triggerTradeRequestRepository.claimIfStatusEquals(saved.getId(),
                    TriggeredTradeStatus.TRIGGERED.name(),
                    TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION.name());
            saved.setStatus(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION);
            triggerTradeRequestRepository.save(saved);
            throw new InvalidTradeRequestException("Quick trade could not be executed immediately; it has been queued instead.");
        }

        triggerTradeRequestRepository.claimIfStatusEquals(saved.getId(),
                TriggeredTradeStatus.TRIGGERED.name(),
                TriggeredTradeStatus.EXECUTED.name());
        saved.setStatus(TriggeredTradeStatus.EXECUTED);
        triggerTradeRequestRepository.save(saved);

        return executed;
    }

    @Autowired(required=false)
    private org.com.sharekhan.strategy.run.StrategyRunCoordinator runCoordinator;

    @Autowired(required=false)
    private NaturalGasScalpSessionCloseService naturalGasScalpSessionClose;
    private java.time.Clock naturalGasSessionClock=java.time.Clock.system(MARKET_ZONE);
    private LocalDateTime naturalGasNow(){return LocalDateTime.ofInstant(naturalGasSessionClock.instant(),MARKET_ZONE);}

    /** Restore durable closure intent first, then use the existing same-order/atomic placement workflow. */
    public void closeNaturalGasScalpSessionTrade(Long id) {
        if(naturalGasScalpSessionClose==null)return;
        var plan=naturalGasScalpSessionClose.prepare(id,naturalGasNow());
        if(plan.isPresent())squareOff(plan.get().trade(),plan.get().bid(),NaturalGasScalpSessionCloseService.REASON);
    }

    /** Generic run exits keep each existing sell ID; no source-based owner matching. */
    public void squareOffStrategyRunTrade(Long id,String runId,String reason) {
        var trade=triggeredTradeRepo.findById(id).orElseThrow();
        if(!Objects.equals(runId,trade.getStrategyRunId())) throw new IllegalArgumentException("Trade does not belong to run");
        if(naturalGasScalpSessionClose!=null && NaturalGasScalpSessionCloseService.due(trade,naturalGasNow())) {
            closeNaturalGasScalpSessionTrade(id);return;
        }
        squareOffAtCurrentTradedPrice(trade,reason);
    }

    /** Any request can opt into a timed exit; normal square-off retains broker IDs and recovery. */
    public void squareOffTimeExitTrade(Long id) {
        var trade=triggeredTradeRepo.findById(id).orElseThrow();
        if(trade.getExecutionSettings()==null || trade.getExecutionSettings().getTimeExitMinutes()==null
                || !"TIME_EXIT".equals(trade.getExitReason()))return;
        squareOffAtCurrentTradedPrice(trade,"TIME_EXIT");
    }

    private void squareOffAtCurrentTradedPrice(TriggeredTradeSetupEntity trade,String reason) {
        if (org.com.sharekhan.strategy.FnoBtstRules.SOURCE.equalsIgnoreCase(trade.getSource())) {
            var book = batmanBooks.book(trade.getScripCode(), trade.getExchange(), false, trade.getQuantity(), 1.0);
            if (!org.com.sharekhan.strategy.batman.BatmanBooks.valid(book, Instant.now()))
                throw new IllegalStateException("Fresh BTST option bid unavailable");
            squareOff(trade, book.getBestBid(), reason);
            return;
        }
        Double price=strategyProfitExitQuote(trade,Instant.now()).map(q -> TradeSide.isShort(trade) ? q.getBestAsk() : q.getBestBid())
                .orElseGet(()->org.com.sharekhan.strategy.batman.BatmanRules.owns(trade.getSource())?null:resolveEntryReferencePrice(trade.getScripCode(),"strategyRunExit"));
        if(price==null) throw new IllegalStateException("Fresh traded exit price unavailable");
        squareOff(trade,price,reason);
    }

    /** Read-only premium lookup for paired-entry preflight. */
    public Double strategyEntryReferencePrice(Integer scripCode) {
        return resolveEntryReferencePrice(scripCode, "expiryStraddlePreflight", () ->
                org.com.sharekhan.strategy.straddle.ExpiryStraddleRules.SESSIONS.stream()
                        .anyMatch(s -> s.entryWindow(java.time.LocalTime.now(ZoneId.of("Asia/Kolkata")))));
    }

    /** A fresh, uncrossed sell-side book for estimating combined straddle profit. No API calls. */
    @Autowired private org.com.sharekhan.strategy.batman.BatmanBooks batmanBooks;
    @Autowired private org.com.sharekhan.strategy.batman.BatmanMarketEntry batmanMarketEntry;
    public Optional<QuoteCacheService.QuoteSnapshot> strategyProfitExitQuote(TriggeredTradeSetupEntity trade, Instant now) {
        if(trade!=null && org.com.sharekhan.strategy.batman.BatmanRules.owns(trade.getSource())) {
            var simulated=batmanMarketEntry.freshQuote(trade);
            if(simulated.isPresent())return simulated;
            var q=batmanBooks.book(trade.getScripCode(),trade.getExchange(),TradeSide.isShort(trade),trade.getQuantity());
            boolean shortSide=TradeSide.isShort(trade);
            return Optional.ofNullable(q).filter(v->org.com.sharekhan.strategy.batman.BatmanBooks.valid(v,Instant.now()))
                    .filter(v->(shortSide?v.getAskQuantity():v.getBidQuantity())!=null && (shortSide?v.getAskQuantity():v.getBidQuantity())>=trade.getQuantity());
        }
        if (quoteCacheService == null || trade == null || trade.getScripCode() == null) return Optional.empty();
        return quoteCacheService.getSnapshot(trade.getScripCode()).filter(q -> q.hasBook()
                && Double.isFinite(q.getBestBid()) && Double.isFinite(q.getBestAsk()) && q.getBestBid() <= q.getBestAsk()
                && q.getLastBookAt() != null && !q.getLastBookAt().isAfter(now)
                && !q.getLastBookAt().isBefore(now.minusSeconds(5))
                && hasUsableTradedExitPrice(trade, q.getBestBid()));
    }

    public void squareOffTimedStrategyTrade(Long tradeId) {
        closeStraddleTrade(tradeId, "EXPIRY_STRADDLE_TIMED_EXIT");
    }

    public void squareOffProfitStrategyTrade(Long tradeId) {
        closeStraddleTrade(tradeId, "EXPIRY_STRADDLE_PROFIT_TARGET");
    }

    private void closeStraddleTrade(Long tradeId, String reason) {
        var trade = triggeredTradeRepo.findById(tradeId).orElseThrow();
        if (!org.com.sharekhan.strategy.straddle.ExpiryLongStraddleStrategy.owns(trade.getSource()))
            throw new IllegalArgumentException("Not an expiry straddle leg");
        Double price = strategyProfitExitQuote(trade, Instant.now()).map(QuoteCacheService.QuoteSnapshot::getBestBid)
                .orElseGet(() -> resolveEntryReferencePrice(trade.getScripCode(), "expiryStraddleExit"));
        if (price == null) throw new IllegalStateException("Option price unavailable for straddle square-off");
        squareOff(trade, price, reason);
    }

    /** Keep pending/partial fills under polling; a cancel acknowledgement is not a terminal fill report. */
    public void cancelTimedStrategyEntry(Long tradeId) {
        var trade=triggeredTradeRepo.findById(tradeId).orElseThrow();
        if(!org.com.sharekhan.strategy.straddle.ExpiryLongStraddleStrategy.owns(trade.getSource())) return;
        cancelStrategyRunEntry(tradeId,trade.getStrategyRunId());
    }

    public void cancelStrategyRunEntry(Long tradeId,String runId) {
        TriggeredTradeSetupEntity trade = triggeredTradeRepo.findById(tradeId).orElseThrow();
        if(!Objects.equals(runId,trade.getStrategyRunId())) throw new IllegalArgumentException("Entry does not belong to run");
        if (trade.getStatus() != TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION
                || trade.getOrderId() == null || trade.getOrderId().isBlank()) return;
        synchronized (entryDecisionLock(tradeId)) {
            var control = entryChaseControlRepository.findById(tradeId).orElseGet(() -> newEntryControl(trade, false));
            if (control != null) {
                control.setState(EntryChaseControl.State.CANCEL_PENDING);
                control.setReason("Strategy instance closing; cancel remainder and retain fills");
                entryChaseControlRepository.save(control);
            }
            trade.setReason("ENTRY_USER_CANCEL_REQUESTED");
            triggeredTradeRepo.save(trade);
            BrokerContext context = resolveBrokerContext(trade.getBrokerCredentialsId(), trade.getAppUserId());
            if (context == null || context.getBrokerName() == null) throw new IllegalStateException("Broker unavailable for timed entry cancellation");
            BrokerService service = brokerServiceFactory.getService(context.getBrokerName());
            if (!(service instanceof ModifiableEntryBrokerService broker)) throw new IllegalStateException("Broker cannot cancel timed entry");
            broker.cancelEntryOrder(trade, context, trade.getOrderId());
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.com.sharekhan.strategy.adxdmi.AdxDmiEntryAdmission adxAdmission;

    public TriggerTradeRequestEntity executeTriggeredTrade(TriggerRequest request) {
        if (request == null) {
            throw new InvalidTradeRequestException("Trade request cannot be null");
        }

        normalizeCashEquityExchange(request);
        normalizedEntryAction(request);
        final String exch = request.getExchange() == null ? null : request.getExchange().toUpperCase(Locale.ROOT);
        final boolean isNoStrikeExchange = isCashEquityExchange(exch);
        ScriptMasterEntity script = resolveScriptForRequest(request, isNoStrikeExchange);

        if (!isNoStrikeExchange && !org.com.sharekhan.coveredcall.CoveredCallRules.owns(request.getSource())
                && !org.com.sharekhan.strategy.batman.BatmanRules.owns(request.getSource())
                && !org.com.sharekhan.strategy.FnoBtstRules.SOURCE.equalsIgnoreCase(request.getSource())) {
            Double optionLtp = resolveEntryReferencePrice(script.getScripCode(), "executeTriggeredTrade",
                    () -> entryQuoteWindowOpen(request.getSource()));
            if (optionLtp == null) {
                if (request.getBrokerCredentialsId() != null && brokerCredentialsRepository.findById(request.getBrokerCredentialsId())
                        .filter(c -> java.util.Objects.equals(c.getAppUserId(), request.getUserId()))
                        .filter(c -> Broker.SIMULATOR.getDisplayName().equalsIgnoreCase(c.getBrokerName())).isPresent())
                    throw new EntryNotReadyException("Simulator waiting for option LTP; no request or order submitted.");
                throw new InvalidTradeRequestException("Option LTP unavailable for immediate strategy execution; will retry on next evaluation");
            }
        }

        TriggerTradeRequestEntity saved;
        if (org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(request.getSource())) {
            var admission=adxAdmission.prepare(request, () -> executeTrade(request,false,false));
            if(!admission.created()) return admission.request();
            saved=admission.request();
        } else saved = executeTrade(request, false, false);
        return executePreparedTriggeredRequest(saved);
    }

    /** Three independent one-lot requests, admitted together; each uses the standard execution path. */
    public List<TriggerTradeRequestEntity> executeAdxDmiRequests(List<TriggerRequest> orders) {
        if (orders == null || (orders.size() != 1 && orders.size() != 3))
            throw new InvalidTradeRequestException("ADX requires one or three independent requests");
        var first=orders.getFirst();
        for(var order:orders){
            if(!org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(order.getSource()) || !Integer.valueOf(1).equals(order.getQuantity())
                    || !Objects.equals(first.getUserId(),order.getUserId()) || !Objects.equals(first.getBrokerCredentialsId(),order.getBrokerCredentialsId())
                    || !Objects.equals(first.getInstrument(),order.getInstrument()) || !Objects.equals(first.getExchange(),order.getExchange())
                    || !Objects.equals(first.getOptionType(),order.getOptionType()) || !Objects.equals(first.getExpiry(),order.getExpiry()) || !Objects.equals(first.getStrikePrice(),order.getStrikePrice())
                    || !Objects.equals(first.getEntryPrice(),order.getEntryPrice()) || !Objects.equals(first.getStopLoss(),order.getStopLoss())
                    || order.getTarget2()!=null || order.getTarget3()!=null || Boolean.TRUE.equals(order.getTslEnabled()))
                throw new InvalidTradeRequestException("ADX requests must share contract, account, entry and fixed SL, with one lot and one target each");
        }
        var protectedIds=new ArrayList<Long>();
        try {
            var admission=adxAdmission.prepareBatch(orders,order->{
                var saved=executeTrade(order,false,false);
                // Register inside the admission transaction, before TRIGGERED rows become visible to recovery.
                preparedStrategyEntriesInFlight.add(saved.getId());protectedIds.add(saved.getId());
                return saved;
            });
            if (!admission.created()) return List.of();
            log.info("ADX batch admitted; requests={}; recovery protected until batch completes",protectedIds);
            var completed=new ArrayList<TriggerTradeRequestEntity>();
            try {
                for(var saved:admission.requests()) completed.add(executePreparedTriggeredRequest(saved));
            } catch(RuntimeException failure){
                log.warn("ADX batch stopped; requests={}, completedLegs={}, failureType={}",protectedIds,completed.size(),failure.getClass().getSimpleName());
                // Preserve filled/uncertain orders; only cancel siblings that have not been attempted.
                for(int i=completed.size()+1;i<admission.requests().size();i++)triggerTradeRequestRepository.claimIfStatusEqualsWithOutcome(
                        admission.requests().get(i).getId(),TriggeredTradeStatus.TRIGGERED.name(),TriggeredTradeStatus.CANCELLED.name(),
                        "ADX_BATCH_NOT_SUBMITTED","Another request in this signal failed; this request was not submitted.");
                throw failure;
            }
            return completed;
        } finally {
            // Also clear registrations when admission rolls back. After a restart the existing conservative recovery applies.
            protectedIds.forEach(preparedStrategyEntriesInFlight::remove);
        }
    }

    private TriggerTradeRequestEntity executePreparedTriggeredRequest(TriggerTradeRequestEntity saved) {
        // Register before TRIGGERED becomes visible: recovery must not classify an active synchronous placement as orphaned.
        boolean registered=preparedStrategyEntriesInFlight.add(saved.getId());
        try{return executeOwnedPreparedTriggeredRequest(saved);}
        finally{if(registered)preparedStrategyEntriesInFlight.remove(saved.getId());}
    }

    private TriggerTradeRequestEntity executeOwnedPreparedTriggeredRequest(TriggerTradeRequestEntity saved) {
        int claimed = triggerTradeRequestRepository.claimIfStatusEquals(saved.getId(),
                TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION.name(),
                TriggeredTradeStatus.TRIGGERED.name());
        if (claimed == 1) {
            saved.setStatus(TriggeredTradeStatus.TRIGGERED);
        } else {
            saved = triggerTradeRequestRepository.findById(saved.getId()).orElse(saved);
            if (!TriggeredTradeStatus.TRIGGERED.equals(saved.getStatus())) {
                throw new InvalidTradeRequestException("Strategy request could not be claimed for immediate execution");
            }
        }

        TriggeredTradeSetupEntity executed;
        try {
            executed = executeTradeFromEntity(saved, false, true);
        } catch (OptionQuoteUnavailableException unavailable) {
            int recorded = triggerTradeRequestRepository.claimIfStatusEqualsWithOutcome(saved.getId(),
                    TriggeredTradeStatus.TRIGGERED.name(), TriggeredTradeStatus.REJECTED.name(),
                    "ENTRY_OPTION_QUOTE_UNAVAILABLE", unavailable.getMessage());
            if (recorded != 1) throw new InvalidTradeRequestException("Strategy request state changed while recording unavailable option premium");
            saved.setStatus(TriggeredTradeStatus.REJECTED);
            saved.setReason("ENTRY_OPTION_QUOTE_UNAVAILABLE");
            saved.setComment(unavailable.getMessage());
            if (tradeAuditService != null) tradeAuditService.record(
                    org.com.sharekhan.entity.TradeAuditEventEntity.builder()
                            .occurredAt(LocalDateTime.now()).appUserId(saved.getAppUserId())
                            .triggerRequestId(saved.getId()).strategyRunId(saved.getStrategyRunId())
                            .symbol(saved.getSymbol()).source(saved.getSource())
                            .eventType("ENTRY_QUOTE_UNAVAILABLE").outcome("REJECTED")
                            .reason("ENTRY_OPTION_QUOTE_UNAVAILABLE").details(unavailable.getMessage()).build());
            throw unavailable;
        } catch (EntryNotReadyException waiting) {
            // This exception is raised only before broker placement. Keep an explicit
            // terminal no-order record, not an executable queued request or an ambiguous failure.
            int recorded = triggerTradeRequestRepository.claimIfStatusEqualsWithOutcome(saved.getId(),
                    TriggeredTradeStatus.TRIGGERED.name(), TriggeredTradeStatus.REJECTED.name(),
                    EntryNotReadyException.NO_ORDER_REASON, waiting.getMessage());
            if (recorded != 1) throw new InvalidTradeRequestException(
                    "Strategy request state changed while recording a simulator pre-placement wait");
            saved.setStatus(TriggeredTradeStatus.REJECTED);
            saved.setReason(EntryNotReadyException.NO_ORDER_REASON);
            saved.setComment(waiting.getMessage());
            if (tradeAuditService != null) tradeAuditService.record(
                    org.com.sharekhan.entity.TradeAuditEventEntity.builder()
                            .occurredAt(LocalDateTime.now()).appUserId(saved.getAppUserId())
                            .triggerRequestId(saved.getId()).symbol(saved.getSymbol()).source(saved.getSource())
                            .eventType("ENTRY_WAITING").outcome("WAITING")
                            .reason(EntryNotReadyException.NO_ORDER_REASON).details(waiting.getMessage()).build());
            throw waiting;
        }
        if (executed == null && mStockSubmissions!=null && saved.getBrokerCredentialsId()!=null
                && mStockSubmissions.latest(saved.getBrokerCredentialsId(),"ENTRY:REQUEST:"+saved.getId()+":"+Objects.toString(saved.getGapReentryCount(),"0")).isPresent()) {
            saved.setStatus(TriggeredTradeStatus.ENTRY_SUBMITTING);
            saved.setReason("MSTOCK_ENTRY_RECONCILIATION_REQUIRED");
            saved.setComment("A durable broker submission exists; awaiting reconciliation without replaying the entry.");
            return triggerTradeRequestRepository.save(saved);
        }
        if (executed == null) {
            triggerTradeRequestRepository.claimIfStatusEqualsWithOutcome(saved.getId(),
                    TriggeredTradeStatus.TRIGGERED.name(),
                    TriggeredTradeStatus.REJECTED.name(),
                    "ENTRY_EXECUTION_UNAVAILABLE",
                    "No trade record was created immediately after the strategy breakout.");
            saved.setStatus(TriggeredTradeStatus.REJECTED);
            saved.setReason("ENTRY_EXECUTION_UNAVAILABLE");
            saved.setComment("No trade record was created immediately after the strategy breakout.");
            triggerTradeRequestRepository.save(saved);
            throw new InvalidTradeRequestException("Strategy entry could not be executed immediately after breakout");
        }

        if (TriggeredTradeStatus.REJECTED.equals(executed.getStatus())) {
            triggerTradeRequestRepository.claimIfStatusEqualsWithOutcome(saved.getId(),
                    TriggeredTradeStatus.TRIGGERED.name(),
                    TriggeredTradeStatus.REJECTED.name(), executed.getReason(), executed.getComment());
            saved.setStatus(TriggeredTradeStatus.REJECTED);
            saved.setReason(executed.getReason());
            saved.setComment(executed.getComment());
            triggerTradeRequestRepository.save(saved);
            if (EntryNotReadyException.isNoOrderReason(executed.getReason())
                    && !isUsableBrokerOrderId(executed.getOrderId())) {
                throw new EntryNotReadyException("Mover entry window expired before submission; waiting for a fresh evaluation. No order submitted.");
            }
            throw new InvalidTradeRequestException("Strategy entry order was rejected: " + executed.getExitReason());
        }

        if (TriggeredTradeStatus.EXECUTED.equals(executed.getStatus())) {
            triggerTradeRequestRepository.claimIfStatusEquals(saved.getId(),
                    TriggeredTradeStatus.TRIGGERED.name(),
                    TriggeredTradeStatus.EXECUTED.name());
            saved.setStatus(TriggeredTradeStatus.EXECUTED);
            triggerTradeRequestRepository.save(saved);
        }

        log.info("✅ Strategy-triggered trade request {} moved to {} with live trade {} status={}",
                saved.getId(), saved.getStatus(), executed.getId(), executed.getStatus());
        return saved;
    }

    public Optional<Integer> warmUpOptionLtp(TriggerRequest request, String reason) {
        if (request == null) {
            return Optional.empty();
        }
        try {
            ScriptMasterEntity script = resolveScriptForRequest(request, false);
            if (script == null || script.getScripCode() == null || !hasOptionType(script.getOptionType())) {
                return Optional.empty();
            }

            String feedKey = script.getExchange() + script.getScripCode();
            if (!webSocketSubscriptionService.getActiveScripKeys().contains(feedKey)) {
                boolean subscribed = webSocketSubscriptionService.subscribeToScrip(feedKey);
                if (subscribed) {
                    log.info("🔁 Warmed option LTP subscription for {} {} {} {} scrip={} reason={}",
                            request.getInstrument(),
                            request.getStrikePrice(),
                            request.getOptionType(),
                            request.getExpiry(),
                            feedKey,
                            reason);
                }
            } else {
                log.debug("Option LTP subscription already active for {} reason={}", feedKey, reason);
            }

            resolveEntryReferencePrice(script.getScripCode(), "strategyOptionWarmup");
            return Optional.of(script.getScripCode());
        } catch (Exception e) {
            log.warn("Unable to warm option LTP subscription for {} {} {} {}: {}",
                    request.getInstrument(),
                    request.getStrikePrice(),
                    request.getOptionType(),
                    request.getExpiry(),
                    e.getMessage());
            log.debug("Option LTP warmup failed", e);
            return Optional.empty();
        }
    }

    /** Returns whether this option has an executable, fresh Sharekhan top-of-book. */
    public boolean hasFreshOptionBook(TriggerRequest request) {
        try {
            ScriptMasterEntity script = resolveScriptForRequest(request, false);
            if (script == null || script.getScripCode() == null || quoteCacheService == null) {
                return false;
            }
            Optional<QuoteCacheService.QuoteSnapshot> snapshot = quoteCacheService.getSnapshot(script.getScripCode());
            return snapshot.isPresent()
                    && snapshot.get().hasBook()
                    && !quoteCacheService.isBookStale(snapshot.get(), entryQuoteMaxAge());
        } catch (Exception e) {
            log.debug("Unable to verify fresh option book for {} {} {}: {}",
                    request != null ? request.getInstrument() : null,
                    request != null ? request.getStrikePrice() : null,
                    request != null ? request.getOptionType() : null,
                    e.getMessage());
            return false;
        }
    }

    /**
     * Keeps the underlying feed live while a strategy is monitoring a possible
     * option entry.  Unlike a pending order, a strategy has no persisted trade
     * yet, so it must explicitly retain the spot subscription during warm-up.
     */
    public void warmUpSpotLtp(ScriptMasterEntity spotScript, String reason) {
        if (spotScript == null || spotScript.getScripCode() == null) {
            return;
        }
        String spotKey = spotFeedKey(spotScript);
        if (webSocketSubscriptionService.getActiveScripKeys().contains(spotKey)) {
            return;
        }
        boolean subscribed = isSharekhanIndexSpot(spotScript)
                ? webSocketSubscriptionService.subscribeToScripLtp(spotKey)
                : webSocketSubscriptionService.subscribeToScrip(spotKey);
        if (subscribed) {
            log.info("🔁 Warmed spot subscription for {} scrip={} reason={}",
                    spotScript.getTradingSymbol(), spotKey, reason);
        }
    }

    public TriggeredTradeSetupEntity createExecutedTrade(TriggerRequest request) {
        rejectAppNgSource(request);
        // Reuse logic to resolve script and calculate quantity
        // We can call executeTrade to get the request entity, but we need to intercept it before saving or modify it after
        // Better to extract the common logic or just reuse executeTrade and then immediately convert it.
        // But executeTrade saves to triggerTradeRequestRepository. We want to save to triggeredTradeRepo directly.

        // Let's copy the logic for resolving script and quantity.
        // Initialize formatter for expiry date parsing
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("dd/MM/yyyy");
        ZoneId zoneId = ZoneId.of("Asia/Kolkata");
        LocalDateTime now = LocalDateTime.now(zoneId);
        LocalTime cutoff = optionExpiryCutoff(request);

        normalizeCashEquityExchange(request);
        normalizedEntryAction(request);
        final String exch = request.getExchange() == null ? null : request.getExchange().toUpperCase();
        final boolean isNoStrikeExchange = isCashEquityExchange(exch);

        if (!isNoStrikeExchange && request.getExpiry() == null && request.getStrikePrice() != null && Double.compare(request.getStrikePrice(), 0.0) != 0) {
            List<String> allExpiryStrings = scriptMasterRepository.findAllExpiriesByTradingSymbolAndStrikePriceAndOptionType(
                    request.getInstrument(),
                    request.getStrikePrice(),
                    request.getOptionType()
            );
            Optional<LocalDate> latestExpiryOpt = allExpiryStrings.stream()
                    .map(s -> {
                        try { return LocalDate.parse(s, formatter); } catch (DateTimeParseException e) { return null; }
                    })
                    .filter(Objects::nonNull)
                    .filter(expiryDate -> {
                        return isTradableExpiry(expiryDate, now, cutoff);
                    })
                    .min(Comparator.naturalOrder());

            if (latestExpiryOpt.isPresent()) {
                request.setExpiry(latestExpiryOpt.get().format(formatter));
            } else {
                throw new RuntimeException("No valid expiry found for the given instrument and strike price");
            }
        }

        ScriptMasterEntity script;
        if (isNoStrikeExchange) {
            Optional<ScriptMasterEntity> opt = scriptMasterRepository.findByExchangeAndTradingSymbolAndStrikePriceIsNullAndExpiryIsNull(exch, request.getInstrument());
            if (opt.isPresent()) {
                script = opt.get();
            } else {
                List<ScriptMasterEntity> allForExchange = scriptMasterRepository.findByExchangeIgnoreCase(exch);
                if (allForExchange == null) allForExchange = List.of();
                Optional<ScriptMasterEntity> match = allForExchange.stream()
                        .filter(s -> s.getTradingSymbol() != null && s.getTradingSymbol().equalsIgnoreCase(request.getInstrument()))
                        .filter(s -> (s.getStrikePrice() == null || Double.compare(s.getStrikePrice(), 0.0) == 0) && (s.getExpiry() == null || s.getExpiry().isBlank()))
                        .findFirst();
                if (match.isPresent()) {
                    script = match.get();
                } else {
                    Optional<ScriptMasterEntity> anyMatch = allForExchange.stream()
                            .filter(s -> s.getTradingSymbol() != null && s.getTradingSymbol().equalsIgnoreCase(request.getInstrument()))
                            .findFirst();
                    if (anyMatch.isPresent()) {
                        script = anyMatch.get();
                    } else {
                        throw new RuntimeException("Script not found in master DB for instrument on exchange " + exch);
                    }
                }
            }
        } else {
            script = scriptMasterRepository.findByTradingSymbolAndStrikePriceAndOptionTypeAndExpiry(
                    request.getInstrument(), request.getStrikePrice(), request.getOptionType(), request.getExpiry()
            ).orElseThrow(() -> new RuntimeException("Script not found in master DB"));
        }

        if (request.getQuantity() == null) {
            // ... (quantity calculation logic same as executeTrade) ...
            // For brevity, assuming quantity is provided or calculated same way.
            // If quantity is null here, we can default to 1 lot or throw error.
            // Let's assume user provides quantity for manual entry or we use default logic.
            // Copying logic:
            Long appUserId = request.getUserId();

            // Check for option_stock_lot_size override
            try {
                String lotSizeStr = userConfigService.getConfig(appUserId, "option_stock_lot_size", null);
                if (lotSizeStr != null && !lotSizeStr.trim().isEmpty()) {
                    int lotSize = Integer.parseInt(lotSizeStr.trim());
                    if (lotSize > 0) {
                        request.setQuantity(lotSize);
                    }
                }
            } catch (Exception ignore) { }

            if (request.getQuantity() == null) {
                int maxAmtPerTrade = 25000;
                int maxLossPerTrade = 8000;
                try {
                    String amtStr = userConfigService.getConfig(appUserId, "max_amount_per_trade", "25000");
                    String lossStr = userConfigService.getConfig(appUserId, "max_loss_per_trade", "8000");
                    maxAmtPerTrade = Integer.parseInt(amtStr);
                    maxLossPerTrade = Integer.parseInt(lossStr);
                } catch (Exception e) {}

                Double stopLoss = request.getStopLoss();
                if (stopLoss == null) {
                    stopLoss = request.getEntryPrice();
                    request.setStopLoss(0.05); // dummy SL? No, keep original logic
                }
                double lossPerShare = Math.abs(request.getEntryPrice() - stopLoss);
                if (lossPerShare == 0) {
                    request.setQuantity(0);
                } else {
                    if (isNoStrikeExchange) {
                        int quantityAsPerLoss = (int) (maxLossPerTrade / lossPerShare);
                        int quantityAsPerMaxAmt = (int) (maxAmtPerTrade / request.getEntryPrice());
                        int quantity = Math.min(quantityAsPerLoss, quantityAsPerMaxAmt);
                        if (quantity < 0) quantity = 0;
                        request.setQuantity(quantity);
                    } else {
                        int lotSizeForCalc = script.getLotSize() != null ? script.getLotSize() : 1;
                        int lossPerLot = (int) (lossPerShare * lotSizeForCalc);
                        if (lossPerLot == 0) {
                            request.setQuantity(0);
                        } else {
                            int quantityAsPerLoss = maxLossPerTrade / lossPerLot;
                            int quantityAsPerMaxAmt = (int) (maxAmtPerTrade / (request.getEntryPrice() * lotSizeForCalc));
                            int quantity = Math.min(quantityAsPerLoss, quantityAsPerMaxAmt);
                            if (quantity < 0) quantity = 0;
                            request.setQuantity(quantity);
                        }
                    }
                }
            }
        }

        int lotSize = script.getLotSize() != null ? script.getLotSize() : 1;
        long finalQuantity;
        if (isNoStrikeExchange) {
            finalQuantity = request.getQuantity() != null ? request.getQuantity().longValue() : 0L;
        } else {
            finalQuantity = (long) request.getQuantity() * lotSize;
        }

        if (finalQuantity <= 0L) {
            throw new InvalidTradeRequestException("Quantity must be greater than zero");
        }
        
        // Resolve spot scrip code if needed
        Integer spotScripCode = request.getSpotScripCode();
        boolean useSpotForEntry = Boolean.TRUE.equals(request.getUseSpotForEntry());
        boolean useSpotForSl = Boolean.TRUE.equals(request.getUseSpotForSl());
        boolean useSpotForTarget = Boolean.TRUE.equals(request.getUseSpotForTarget());
        
        // If the legacy useSpotPrice flag is set, enable all granular flags
        if (Boolean.TRUE.equals(request.getUseSpotPrice())) {
            useSpotForEntry = true;
            useSpotForSl = true;
            useSpotForTarget = true;
        }

        // If it's an option (has an option type), always try to resolve spot scrip code.
        if (hasOptionType(request.getOptionType()) && spotScripCode == null) {
            spotScripCode = resolveSpotScripCodeForOption(request.getInstrument());
        }

        TriggeredTradeSetupEntity trade = new TriggeredTradeSetupEntity();
        trade.setSymbol(request.getInstrument());
        trade.setScripCode(script.getScripCode());
        trade.setExchange(script.getExchange());
        trade.setInstrumentType(script.getInstrumentType());
        trade.setStrikePrice(request.getStrikePrice());
        trade.setOptionType(request.getOptionType());
        trade.setExpiry(request.getExpiry());
        trade.setEntryPrice(request.getEntryPrice());
        trade.setStopLoss(request.getStopLoss());
        trade.setTarget1(request.getTarget1());
        trade.setTarget2(request.getTarget2());
        trade.setTarget3(request.getTarget3());
        trade.setTrailingSl(request.getTrailingSl());
        trade.setQuantity(finalQuantity);
        trade.setLots(request.getQuantity()); // Store the lots
        trade.setTslEnabled(resolveTslEnabled(request.getTslEnabled(), request.getSource(), request.getQuantity(),
                request.getTarget2(), request.getTarget3()));
        trade.setStatus(TriggeredTradeStatus.EXECUTED); // Mark as EXECUTED immediately
        trade.setTriggeredAt(LocalDateTime.now());
        trade.setEntryAt(LocalDateTime.now());
        trade.setIntraday(request.getIntraday());
        trade.setBrokerCredentialsId(request.getBrokerCredentialsId());
        trade.setAppUserId(request.getUserId());
        trade.setUseSpotForEntry(useSpotForEntry);
        trade.setUseSpotForSl(useSpotForSl);
        trade.setUseSpotForTarget(useSpotForTarget);
        trade.setUseSpotPrice(request.getUseSpotPrice()); // Store legacy flag
        trade.setSpotScripCode(spotScripCode);
        trade.setExecutionSettings(org.com.sharekhan.execution.TradeExecutionSettings.prepare(request.getExecutionSettings(), spotScripCode, request.getBrokerProductType()));
        trade.setSource(request.getSource()); trade.setEntryAction(normalizedEntryAction(request)); // Copy source
        trade.setBrokerProductType(request.getBrokerProductType());
        // Set a dummy orderId to indicate manual entry, or leave null?
        // If null, polling service might be confused. Better to set a marker.
        trade.setOrderId("MANUAL-" + System.currentTimeMillis());

        TriggeredTradeSetupEntity saved = triggeredTradeRepo.save(trade);

        // Start monitoring
        String key = trade.getExchange() + trade.getScripCode();
        webSocketSubscriptionService.subscribeToScrip(key);
        
        // Always subscribe to spot scrip if it exists for an option trade
        if (trade.getSpotScripCode() != null) {
            ScriptMasterEntity spotScript = scriptMasterRepository.findByScripCode(trade.getSpotScripCode());
            if (spotScript != null) {
                subscribeToSpotFeed(spotScript);
            }
        }

        handleEntryOrderExecution(saved);
        saved = triggeredTradeRepo.findById(saved.getId()).orElse(saved);

        log.info("✅ Manually added executed trade: {}", saved.getId());
        return saved;
    }

    public enum CostStopReference {
        SPOT,
        PREMIUM
    }

    public enum MoveStopLossToCostResult {
        UPDATED_SPOT,
        UPDATED_PREMIUM_BREAK_EVEN,
        REFERENCE_CHOICE_REQUIRED,
        INVALID_COST_PRICE,
        TRADE_NOT_FOUND
    }

    public MoveStopLossToCostResult moveStopLossToCost(Long tradeId, CostStopReference reference) {
        TriggeredTradeSetupEntity tradeSetupEntity = triggeredTradeRepo.findById(tradeId).orElse(null);
        if (tradeSetupEntity == null) return MoveStopLossToCostResult.TRADE_NOT_FOUND;

        boolean spotBased = Boolean.TRUE.equals(tradeSetupEntity.getUseSpotForSl())
                || (tradeSetupEntity.getUseSpotForSl() == null && Boolean.TRUE.equals(tradeSetupEntity.getUseSpotPrice()));
        if (!spotBased) {
            return movePremiumStopLossToBreakEven(tradeSetupEntity);
        }
        if (reference == null) return MoveStopLossToCostResult.REFERENCE_CHOICE_REQUIRED;

        if (reference == CostStopReference.SPOT) {
            Double spotEntry = tradeSetupEntity.getEntryPrice();
            if (spotEntry == null || spotEntry <= 0d) return MoveStopLossToCostResult.INVALID_COST_PRICE;
            tradeSetupEntity.setStopLoss(spotEntry);
            tradeSetupEntity.setUseSpotForSl(Boolean.TRUE);
            triggeredTradeRepo.save(tradeSetupEntity);
            return MoveStopLossToCostResult.UPDATED_SPOT;
        }

        return movePremiumStopLossToBreakEven(tradeSetupEntity);
    }

    private MoveStopLossToCostResult movePremiumStopLossToBreakEven(TriggeredTradeSetupEntity trade) {
        // An option price at its entry premium still loses money once the round-trip
        // brokerage and statutory charges are applied. Set the SL at the smallest
        // tick-aligned premium that leaves a positive effective P&L instead.
        Double netProfitableExitPrice = TradeSide.isShort(trade)
                ? TradeCostCalculator.maximumProfitableCoverPrice(trade, ENTRY_TICK_SIZE)
                : TradeCostCalculator.minimumProfitableExitPrice(trade, ENTRY_TICK_SIZE);
        if (netProfitableExitPrice == null) return MoveStopLossToCostResult.INVALID_COST_PRICE;
        trade.setStopLoss(netProfitableExitPrice);
        trade.setUseSpotForSl(Boolean.FALSE);
        triggeredTradeRepo.save(trade);
        return MoveStopLossToCostResult.UPDATED_PREMIUM_BREAK_EVEN;
    }

    public TriggeredTradeSetupEntity execute(TriggeredTradeSetupEntity trigger, double ltp) {
        // Backwards-compatible execute: record triggeredAt as now
        return execute(trigger, ltp, java.time.LocalDateTime.now());
    }

    // New overload: allow caller to pass exact triggeredAt (time when entry condition met)
    public TriggeredTradeSetupEntity execute(TriggeredTradeSetupEntity trigger, double ltp, java.time.LocalDateTime triggeredAt) {
        return execute(trigger, ltp, triggeredAt, false);
    }

    private TriggeredTradeSetupEntity execute(TriggeredTradeSetupEntity trigger,
                                             double ltp,
                                             java.time.LocalDateTime triggeredAt,
                                             boolean chaseEntryUntilExecuted) {
        String lockKey = buildEntryLockKey(trigger);
        try {
            return orderPlacementGuard.withLock(lockKey, ORDER_LOCK_TIMEOUT,
                    () -> executeWithoutLock(trigger, ltp, triggeredAt, chaseEntryUntilExecuted));
        } catch (OrderPlacementGuard.LockAcquisitionException e) {
            log.warn("⚠️ Duplicate entry placement prevented for triggerId={}, symbol={}: {}",
                    triggerLogId(trigger),
                    trigger != null ? trigger.getSymbol() : "N/A",
                    e.getMessage());
            return null;
        }
    }

    private TriggeredTradeSetupEntity executeWithoutLock(TriggeredTradeSetupEntity trigger, double ltp, java.time.LocalDateTime triggeredAt) {
        return executeWithoutLock(trigger, ltp, triggeredAt, false);
    }

    private TriggeredTradeSetupEntity executeWithoutLock(TriggeredTradeSetupEntity trigger,
                                                        double ltp,
                                                        java.time.LocalDateTime triggeredAt,
                                                        boolean chaseEntryUntilExecuted) {
        try {
            if(runCoordinator!=null && !runCoordinator.isOpen(trigger.getStrategyRunId())) return null;
            // Safety guard: do not attempt broker placement if quantity is null/zero
            if (trigger.getQuantity() == null || trigger.getQuantity() <= 0L) {
                log.warn("Blocking placement for trigger {} due to non-positive quantity: {}", triggerLogId(trigger), trigger.getQuantity());
                TriggeredTradeSetupEntity rejected = new TriggeredTradeSetupEntity();
                rejected.setTriggerRequestId(trigger.getTriggerRequestId());
                rejected.setStatus(TriggeredTradeStatus.REJECTED);
                rejected.setExitReason("Quantity must be greater than zero");
                rejected.setReason("ENTRY_INVALID_QUANTITY");
                rejected.setComment("Entry was not sent to the broker because quantity=" + trigger.getQuantity() + ".");
                rejected.setScripCode(trigger.getScripCode());
                rejected.setExchange(trigger.getExchange());
                rejected.setBrokerCredentialsId(trigger.getBrokerCredentialsId());
                rejected.setAppUserId(trigger.getAppUserId());
                rejected.setSymbol(trigger.getSymbol());
                rejected.setExpiry(trigger.getExpiry());
                rejected.setStrikePrice(trigger.getStrikePrice());
                rejected.setStopLoss(trigger.getStopLoss());
                rejected.setTarget1(trigger.getTarget1());
                rejected.setTarget2(trigger.getTarget2());
                rejected.setQuantity(trigger.getQuantity());
                rejected.setLots(trigger.getLots()); // Pass lots
                rejected.setTslEnabled(trigger.getTslEnabled()); // Pass TSL flag
                rejected.setTarget3(trigger.getTarget3());
                rejected.setInstrumentType(trigger.getInstrumentType());
                rejected.setEntryPrice(ltp);
                rejected.setOptionType(trigger.getOptionType());
                rejected.setIntraday(trigger.getIntraday());
                rejected.setSource(trigger.getSource()); rejected.setEntryAction(trigger.getEntryAction());
                rejected.setStrategyRunId(trigger.getStrategyRunId());
                rejected.setBrokerProductType(trigger.getBrokerProductType());
                try { triggeredTradeRepo.save(rejected); } catch (Exception ignore) { }
                try {
                    String title = "Order Rejected ❌";
                    StringBuilder body = new StringBuilder();
                    body.append("Instrument: ").append(trigger.getSymbol());
                    if (trigger.getStrikePrice() != null) body.append(" ").append(trigger.getStrikePrice());
                    if (trigger.getOptionType() != null) body.append(" ").append(trigger.getOptionType());
                    body.append("\nReason: Quantity must be greater than zero");
                    telegramNotificationService.sendTradeMessageForBroker(trigger.getAppUserId(), trigger.getBrokerCredentialsId(), title, body.toString());
                } catch (Exception e) { log.warn("Failed to send telegram for zero-qty rejection: {}", e.getMessage()); }
                TradeEventLogger.logOrderRejected("ENTRY", trigger, "Quantity must be greater than zero", ltp);
                return rejected;
            }

            // Check for price difference > 8%
//            if (trigger.getEntryPrice() != null && trigger.getEntryPrice() > 0) {
//                double priceDiff = Math.abs(ltp - trigger.getEntryPrice());
//                double percentageDiff = (priceDiff / trigger.getEntryPrice()) * 100;
//
//                if (percentageDiff > 20) {
//                    log.warn("Blocking placement for trigger {} due to price difference > 8%: EntryPrice={}, LTP={}, Diff%={}",
//                            trigger.getId(), trigger.getEntryPrice(), ltp, percentageDiff);
//                    TriggeredTradeSetupEntity rejected = new TriggeredTradeSetupEntity();
//                    rejected.setStatus(TriggeredTradeStatus.REJECTED);
//                    rejected.setExitReason("Price difference > 8% (Slippage protection)");
//                    rejected.setScripCode(trigger.getScripCode());
//                    rejected.setExchange(trigger.getExchange());
//                    rejected.setBrokerCredentialsId(trigger.getBrokerCredentialsId());
//                    rejected.setAppUserId(trigger.getAppUserId());
//                    rejected.setSymbol(trigger.getSymbol());
//                    rejected.setExpiry(trigger.getExpiry());
//                    rejected.setStrikePrice(trigger.getStrikePrice());
//                    rejected.setStopLoss(trigger.getStopLoss());
//                    rejected.setTarget1(trigger.getTarget1());
//                    rejected.setTarget2(trigger.getTarget2());
//                    rejected.setQuantity(trigger.getQuantity());
//                    rejected.setLots(trigger.getLots());
//                    rejected.setTslEnabled(trigger.getTslEnabled());
//                    rejected.setTarget3(trigger.getTarget3());
//                    rejected.setInstrumentType(trigger.getInstrumentType());
//                    rejected.setEntryPrice(ltp);
//                    rejected.setOptionType(trigger.getOptionType());
//                    rejected.setIntraday(trigger.getIntraday());
//                    try { triggeredTradeRepo.save(rejected); } catch (Exception ignore) { }
//                    try {
//                        String title = "Order Rejected ❌";
//                        StringBuilder body = new StringBuilder();
//                        body.append("Instrument: ").append(trigger.getSymbol());
//                        if (trigger.getStrikePrice() != null) body.append(" ").append(trigger.getStrikePrice());
//                        if (trigger.getOptionType() != null) body.append(" ").append(trigger.getOptionType());
//                        body.append("\nReason: Price difference is more than 8%");
//                        body.append("\nExpected: ").append(trigger.getEntryPrice());
//                        body.append("\nActual: ").append(ltp);
//                        telegramNotificationService.sendTradeMessageForUser(trigger.getAppUserId(), title, body.toString());
//                    } catch (Exception e) { log.warn("Failed to send telegram for price diff rejection: {}", e.getMessage()); }
//                    return rejected;
//                }
//            }

            if (onboardingAccess != null) {
                try {
                    requireStrategyEntryAccount(trigger.getAppUserId(), trigger.getBrokerCredentialsId(), trigger.getSource());
                } catch (org.springframework.web.server.ResponseStatusException | org.springframework.security.access.AccessDeniedException blocked) {
                    if (AppNgTrading.owns(trigger.getSource())) {
                        throw new EntryNotReadyException("Connect your broker account and enable trading before placing this order.");
                    }
                    throw blocked;
                }
            }
            BrokerContext ctx = resolveBrokerContext(trigger.getBrokerCredentialsId(), trigger.getAppUserId());
            if (!isBrokerContextUsable(ctx)) {
                throw new IllegalStateException("No active broker configured for this user");
            }

            BrokerService brokerService = brokerServiceFactory.getService(ctx.getBrokerName());
            if(org.com.sharekhan.strategy.mcx.NaturalGasAveragingStrategy.SOURCE.equalsIgnoreCase(trigger.getSource())
                    && !Broker.SIMULATOR.getDisplayName().equalsIgnoreCase(ctx.getBrokerName()))
                throw new InvalidTradeRequestException("NG Trend Averaging supports Simulator only");
            if (brokerService == null) {
                throw new IllegalStateException("No broker service found for: " + ctx.getBrokerName());
            }

            long triggerToPlacementStartMs = triggeredAt == null ? -1L
                    : Math.max(0L, java.time.Duration.between(triggeredAt, java.time.LocalDateTime.now()).toMillis());
            log.info("ENTRY_TRIGGER_TO_BROKER_START | triggerId={} | broker={} | triggerToPlacementStartMs={}",
                    triggerLogId(trigger), ctx.getBrokerName(), triggerToPlacementStartMs);

            OrderPlacementResult result = attemptEntryPlacement(trigger, ltp, ctx, brokerService, chaseEntryUntilExecuted);

            if (result.isReconciliationRequired() && org.com.sharekhan.appng.AppNgTrading.owns(trigger.getSource())) {
                log.warn("APP_NG_ENTRY_RECONCILIATION_REQUIRED | requestId={} | broker={}",
                        trigger.getTriggerRequestId(), ctx.getBrokerName());
                return null;
            }
            if (!result.isSuccess()) {
                TradeEventLogger.logOrderRejected("ENTRY", trigger, result.getRejectionReason(), ltp, result.getAttemptedPrice());
                log.error("❌ Place order failed for trigger {}. Reason: {}", triggerLogId(trigger), result.getRejectionReason());
                TriggeredTradeSetupEntity rejected = new TriggeredTradeSetupEntity();
                rejected.setTriggerRequestId(trigger.getTriggerRequestId());
                rejected.setStatus(TriggeredTradeStatus.REJECTED);
                rejected.setExitReason(result.getRejectionReason());
                rejected.setReason(result.getRejectionReason());
                rejected.setComment(buildEntryFailureComment(trigger, result, ltp));
                rejected.setScripCode(trigger.getScripCode());
                rejected.setExchange(trigger.getExchange());
                rejected.setBrokerCredentialsId(trigger.getBrokerCredentialsId());
                rejected.setAppUserId(trigger.getAppUserId());
                rejected.setSymbol(trigger.getSymbol());
                rejected.setExpiry(trigger.getExpiry());
                rejected.setStrikePrice(trigger.getStrikePrice());
                rejected.setStopLoss(trigger.getStopLoss());
                rejected.setTarget1(trigger.getTarget1());
                rejected.setTarget2(trigger.getTarget2());
                rejected.setQuantity(trigger.getQuantity());
                rejected.setLots(trigger.getLots()); // Pass lots
                rejected.setTslEnabled(trigger.getTslEnabled()); // Pass TSL flag
                rejected.setTarget3(trigger.getTarget3());
                rejected.setInstrumentType(trigger.getInstrumentType());
                rejected.setEntryPrice(ltp);
                rejected.setOptionType(trigger.getOptionType());
                rejected.setIntraday(trigger.getIntraday());
                rejected.setSource(trigger.getSource()); rejected.setEntryAction(trigger.getEntryAction());
                rejected.setStrategyRunId(trigger.getStrategyRunId());
                rejected.setBrokerProductType(trigger.getBrokerProductType());
                if (isUsableBrokerOrderId(result.getOrderId())) {
                    rejected.setOrderId(result.getOrderId());
                }
                try {
                    triggeredTradeRepo.save(rejected);
                    releaseOptionFeedIfUnused(trigger.getExchange(), trigger.getScripCode());
                } catch (Exception e) {
                    log.warn("Failed to persist rejected triggered trade after placeOrder failures: {}", e.getMessage());
                }

                try {
                    String title = "Order Placement Failed ❌";
                    StringBuilder body = new StringBuilder();
                    body.append("Instrument: ").append(trigger.getSymbol()).append("\n");
                    body.append("Exchange: ").append(trigger.getExchange()).append("\n");
                    body.append("Attempted Qty: ").append(trigger.getQuantity()).append("\n");
                    body.append("Attempted Price(LTP): ").append(ltp).append("\n");
                    body.append("Trigger Entity Id: ").append(triggerLogId(trigger)).append("\n");
                    body.append("Reason: ").append(result.getRejectionReason());
                    telegramNotificationService.sendTradeMessageForBroker(trigger.getAppUserId(), trigger.getBrokerCredentialsId(), title, body.toString());
                } catch (Exception e) {
                    log.warn("Failed sending telegram notification for placeOrder failure: {}", e.getMessage());
                }

                return rejected;
            }

            // Order placed successfully
            TradeEventLogger.logOrderAccepted("ENTRY", trigger, result, ltp);
            log.info("✅ Order placed successfully: orderId={}", result.getOrderId());

            TriggeredTradeSetupEntity triggeredTradeSetupEntity = new TriggeredTradeSetupEntity();
            triggeredTradeSetupEntity.setTriggerRequestId(trigger.getTriggerRequestId());
            triggeredTradeSetupEntity.setOrderId(result.getOrderId());
            triggeredTradeSetupEntity.setStatus(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION);
            triggeredTradeSetupEntity.setTriggeredAt(triggeredAt != null ? triggeredAt : java.time.LocalDateTime.now());

            triggeredTradeSetupEntity.setScripCode(trigger.getScripCode());
            triggeredTradeSetupEntity.setExchange(trigger.getExchange());
            triggeredTradeSetupEntity.setSymbol(trigger.getSymbol());
            triggeredTradeSetupEntity.setExpiry(trigger.getExpiry());
            triggeredTradeSetupEntity.setStrikePrice(trigger.getStrikePrice());
            triggeredTradeSetupEntity.setStopLoss(trigger.getStopLoss());
            triggeredTradeSetupEntity.setTarget1(trigger.getTarget1());
            triggeredTradeSetupEntity.setTarget2(trigger.getTarget2());
            Long confirmedEntryQuantity = result.getExecutedQuantity() != null && result.getExecutedQuantity() > 0L
                    ? result.getExecutedQuantity()
                    : trigger.getQuantity();
            triggeredTradeSetupEntity.setQuantity(confirmedEntryQuantity);
            triggeredTradeSetupEntity.setLots(resolveExecutedLots(trigger, confirmedEntryQuantity));
            triggeredTradeSetupEntity.setTslEnabled(resolveTslEnabled(
                    trigger.getTslEnabled(), trigger.getSource(), resolveExecutedLots(trigger, confirmedEntryQuantity),
                    trigger.getTarget2(), trigger.getTarget3()));
            triggeredTradeSetupEntity.setTarget3(trigger.getTarget3());
            triggeredTradeSetupEntity.setInstrumentType(trigger.getInstrumentType());
            triggeredTradeSetupEntity.setEntryPrice(trigger.getEntryPrice());
            triggeredTradeSetupEntity.setOptionType(trigger.getOptionType());
            triggeredTradeSetupEntity.setIntraday(trigger.getIntraday());
            triggeredTradeSetupEntity.setBrokerExecutionProduct(trigger.getBrokerExecutionProduct());
            triggeredTradeSetupEntity.setBrokerSecurityId(trigger.getBrokerSecurityId());
            // Persist the credential actually used to place the order. A trigger can
            // omit its credential and be routed to a default broker; polling must not
            // later re-resolve to a different broker.
            triggeredTradeSetupEntity.setBrokerCredentialsId(ctx.getBrokerCredentialsId());
            triggeredTradeSetupEntity.setAppUserId(trigger.getAppUserId());
            triggeredTradeSetupEntity.setUseSpotForEntry(trigger.getUseSpotForEntry());
            triggeredTradeSetupEntity.setUseSpotForSl(trigger.getUseSpotForSl());
            triggeredTradeSetupEntity.setUseSpotForTarget(trigger.getUseSpotForTarget());
            triggeredTradeSetupEntity.setUseSpotPrice(trigger.getUseSpotPrice()); // Store legacy flag
            triggeredTradeSetupEntity.setSpotScripCode(trigger.getSpotScripCode());
            triggeredTradeSetupEntity.setComment(trigger.getComment());
            triggeredTradeSetupEntity.setStrategyDecision(trigger.getStrategyDecision());
            triggeredTradeSetupEntity.setExecutionSettings(trigger.getExecutionSettings()==null ? null : trigger.getExecutionSettings().copy());
            triggeredTradeSetupEntity.setSource(trigger.getSource()); triggeredTradeSetupEntity.setEntryAction(trigger.getEntryAction());
            triggeredTradeSetupEntity.setStrategyRunId(trigger.getStrategyRunId());
            triggeredTradeSetupEntity.setBrokerProductType(trigger.getBrokerProductType());
            triggeredTradeSetupEntity.setGapProtectionEnabled(trigger.getGapProtectionEnabled());
            triggeredTradeSetupEntity.setGapDayOpen(trigger.getGapDayOpen());
            triggeredTradeSetupEntity.setGapPreviousClose(trigger.getGapPreviousClose());
            triggeredTradeSetupEntity.setGapStopLoss(trigger.getGapStopLoss());
            triggeredTradeSetupEntity.setGapReentryCount(trigger.getGapReentryCount());
            
            triggeredTradeSetupEntity = triggeredTradeRepo.save(triggeredTradeSetupEntity);

            // If broker returned immediate execution details (e.g. Simulator or fast market order)
            if (isOrderPlacementFilled(result)) {
                triggeredTradeSetupEntity.setStatus(TriggeredTradeStatus.EXECUTED);
                triggeredTradeSetupEntity.setEntryAt(LocalDateTime.now());
                if (result.getExecutedPrice() != null) {
                    Double originalEntryPrice = triggeredTradeSetupEntity.getEntryPrice();
                    Double executedPrice = result.getExecutedPrice();
                    
                    triggeredTradeSetupEntity.setActualEntryPrice(executedPrice);

                    // Robust check for spot entry
                    boolean isSpotEntry = Boolean.TRUE.equals(triggeredTradeSetupEntity.getUseSpotForEntry()) 
                            || (triggeredTradeSetupEntity.getUseSpotForEntry() == null && Boolean.TRUE.equals(triggeredTradeSetupEntity.getUseSpotPrice()));
                    boolean isSharekhanSource = isSharekhanSource(triggeredTradeSetupEntity.getSource());

                    // Sharekhan signals carry source-defined entry/SL/target levels, so keep them unchanged after fill.
                    if (!isSpotEntry && !isSharekhanSource && !org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(triggeredTradeSetupEntity.getSource())) {
                        if (originalEntryPrice != null && executedPrice != null) {
                            double diff = executedPrice - originalEntryPrice;
                            if (Math.abs(diff) > 0.0001) {
                                log.info("Applying entry fill adjustments for trade {} due to immediate execution price difference: {}. UseSpotForEntry={}, OriginalEntry={}, Executed={}",
                                    triggeredTradeSetupEntity.getId(), diff, isSpotEntry, originalEntryPrice, executedPrice);
                                if (triggeredTradeSetupEntity.getStopLoss() != null) {
                                    triggeredTradeSetupEntity.setStopLoss(triggeredTradeSetupEntity.getStopLoss() + diff);
                                }
                                adjustTargetsForEntryPrice(triggeredTradeSetupEntity, diff);
                            }
                        }
                        triggeredTradeSetupEntity.setEntryPrice(executedPrice);
                    } else if (isSharekhanSource) {
                        log.info("Preserving Sharekhan source entry/SL/targets for trade {} after immediate execution. OriginalEntry={}, Executed={}",
                                triggeredTradeSetupEntity.getId(), originalEntryPrice, executedPrice);
                    }
                }
                triggeredTradeSetupEntity = triggeredTradeRepo.save(triggeredTradeSetupEntity);
                TradeEventLogger.logOrderExecuted("ENTRY", triggeredTradeSetupEntity, result.getExecutedPrice(), result.getStatus());
                log.info("✅ Trade executed immediately. Skipping order status polling.");
                handleEntryOrderExecution(triggeredTradeSetupEntity);
                sendEntryExecutedNotification(triggeredTradeSetupEntity);
                return triggeredTradeSetupEntity;
            }

            // Publish event AFTER transaction commit so pollers/readers see the committed DB state
            final TriggeredTradeSetupEntity finalEntity = triggeredTradeSetupEntity;
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        eventPublisher.publishEvent(new OrderPlacedEvent(finalEntity));
                    }
                });
            } else {
                eventPublisher.publishEvent(new OrderPlacedEvent(finalEntity));
            }

            log.info("📌 Live trade saved to DB for scripCode {} at LTP {}", trigger.getScripCode(), ltp);
            if (ENTRY_AWAITING_ACTION.equals(result.getRejectionReason())) {
                synchronized (entryDecisionLock(triggeredTradeSetupEntity.getId())) {
                    EntryChaseControl control = newEntryControl(triggeredTradeSetupEntity, false);
                    control.setAttempts(configuredEntryMaxAttempts());
                    control.setLastPrice(result.getAttemptedPrice());
                    pauseEntryChase(triggeredTradeSetupEntity, control, "Maximum entry attempts reached");
                }
            } else if (chaseEntryUntilExecuted || brokerService instanceof org.com.sharekhan.service.broker.MStockBrokerService) {
                scheduleEntryOrderChase(triggeredTradeSetupEntity);
            }
            if (triggeredTradeSetupEntity.getExitOrderId() != null) {
                scheduleExitOrderChase(triggeredTradeSetupEntity);
            }
            return triggeredTradeSetupEntity;

        } catch (EntryNotReadyException waiting) {
            throw waiting;
        } catch (Exception e) {
            if (e instanceof EntryNotReadyException waiting
                    && org.com.sharekhan.strategy.mcx.NaturalGasAveragingStrategy.SOURCE.equalsIgnoreCase(trigger.getSource()))
                throw waiting; // Preserve explicit pre-order waiting instead of ENTRY_EXECUTION_UNAVAILABLE.
            log.error("❌ Error executing trade for trigger {}: {}", triggerLogId(trigger), e.getMessage(), e);
        }
        return null;
    }

    public void markOrderRejected(String orderId) {
        TriggeredTradeSetupEntity trade = triggeredTradeRepo.findByOrderId(orderId)
                .orElseThrow(() -> new RuntimeException("Trade not found"));

        trade.setStatus(TriggeredTradeStatus.REJECTED);
        if (trade.getReason() == null || trade.getReason().isBlank()) {
            trade.setReason("ENTRY_BROKER_REJECTED");
        }
        if (trade.getComment() == null || trade.getComment().isBlank()) {
            trade.setComment("Broker reported the entry order as rejected; orderId=" + orderId + ".");
        }
        if (trade.getExitReason() == null || trade.getExitReason().isBlank()) {
            trade.setExitReason(trade.getReason());
        }
        stopEntryOrderChase(trade.getId());
        triggeredTradeRepo.save(trade);
        syncLinkedEntryRequestStatus(trade, TriggeredTradeStatus.REJECTED);
        notifyAppNgPositionChanged(trade);
        releaseOptionFeedIfUnused(trade.getExchange(), trade.getScripCode());

        log.warn("❌ Order rejected for orderId {}", orderId);

        try {
            String title = "Order Rejected ❌";
            StringBuilder body = new StringBuilder();
            body.append("Instrument: ").append(trade.getSymbol());
            if (trade.getStrikePrice() != null) body.append(" ").append(trade.getStrikePrice());
            if (trade.getOptionType() != null) body.append(" ").append(trade.getOptionType());
            body.append("\nOrderId: ").append(orderId);
            body.append("\nStatus: ").append(trade.getStatus());
            if (trade.getExitReason() != null) body.append("\nReason: ").append(trade.getExitReason());
            telegramNotificationService.sendTradeMessageForBroker(trade.getAppUserId(), trade.getBrokerCredentialsId(), title, body.toString());
        } catch (Exception e) {
            log.warn("Failed sending telegram notification for rejection in execute(): {}", e.getMessage());
        }
    }

    public boolean forceCloseByScripCode(int scripCode) {
        return forceCloseByScripCode(scripCode, null);
    }

    public boolean forceCloseByScripCode(int scripCode, Double price) {
        java.util.List<TriggeredTradeSetupEntity> trades = triggeredTradeRepo.findByScripCodeAndStatusIn(
                scripCode,
                java.util.List.of(TriggeredTradeStatus.EXECUTED, TriggeredTradeStatus.TARGET_ORDER_PLACED)
        );

        if (trades != null && !trades.isEmpty()) {
            TriggeredTradeSetupEntity trade = trades.get(0);

            double exitPrice;
            if (price != null) {
                exitPrice = price;
            } else {
                Double ltp = ltpCacheService.getLtp(scripCode);
                exitPrice = (ltp != null) ? ltp : trade.getEntryPrice(); // fallback to entry
            }

            log.info("🛑 Force-closing trade {} at price: {}", trade.getId(), exitPrice);

            // delegate directly to OrderExitService to avoid self-invocation of transactional logic
            squareOff(trade, exitPrice, "Force fully close the trade"); // reuse existing logic
            return true;
        } else {
            return false;
        }
    }

    public void squareOff(TriggeredTradeSetupEntity trade, double exitPrice, String exitReason) {
        squareOff(trade, exitPrice, exitReason, TriggeredTradeStatus.EXIT_ORDER_PLACED);
    }

    public void squareOff(TriggeredTradeSetupEntity trade,
                          double exitPrice,
                          String exitReason,
                          TriggeredTradeStatus placedStatus) {
        if (org.com.sharekhan.strategy.adxdmi.AdxDmiRules.owns(trade.getSource())) {
            adxDmiPaper.close(trade.getId(),exitReason);
            return;
        }
        if (org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.owns(trade.getSource())) {
            niftyThreeCandlePaper.close(trade.getId(),exitReason);
            return;
        }
        if (placedStatus != TriggeredTradeStatus.EXIT_ORDER_PLACED
                && placedStatus != TriggeredTradeStatus.TARGET_ORDER_PLACED) {
            throw new IllegalArgumentException("placedStatus must be EXIT_ORDER_PLACED or TARGET_ORDER_PLACED");
        }

        // Re-load the trade from DB (within transaction) to avoid races. Claim the trade by setting status
        TriggeredTradeSetupEntity persisted = triggeredTradeRepo.findById(trade.getId())
                .orElseThrow(() -> new RuntimeException("Trade not found: " + trade.getId()));
        if (AppNgTrading.managedBrokerLimit(persisted)
                && !(AppNgTrading.brokerLimit(persisted) && AppNgTrading.BROKER_LIMIT_EXIT.equals(exitReason))) {
            throw new IllegalArgumentException("A Sharekhan sell limit already controls this position.");
        }
        if (org.com.sharekhan.appng.AppNgTrading.owns(persisted.getSource())
                && !(org.com.sharekhan.appng.AppNgTrading.MARKET_EXIT.equals(exitReason)
                || org.com.sharekhan.appng.AppNgTrading.LIMIT_EXIT.equals(exitReason)
                || (AppNgTrading.brokerLimit(persisted) && AppNgTrading.BROKER_LIMIT_EXIT.equals(exitReason)))) {
            throw new IllegalArgumentException("Use the app_ng square-off workflow for this trade.");
        }
        if (coveredCallGuard != null && org.com.sharekhan.coveredcall.CoveredCallRules.owns(persisted.getSource())) coveredCallGuard.exitAllowed(persisted);

        if(naturalGasScalpSessionClose!=null && !NaturalGasScalpSessionCloseService.REASON.equals(exitReason)
                && NaturalGasScalpSessionCloseService.due(persisted,naturalGasNow())) {
            closeNaturalGasScalpSessionTrade(persisted.getId());return;
        }

        // An existing sell remains authoritative even when its last modification
        // timed out. Never replace it merely because the local state was claimed.
        if (persisted.getExitOrderId() != null && !persisted.getExitOrderId().isBlank()) {
            repriceExistingExitAndChase(persisted, exitPrice, exitReason);
            return;
        }

        boolean brokerLimit = AppNgTrading.brokerLimit(persisted) && AppNgTrading.BROKER_LIMIT_EXIT.equals(exitReason);
        if (brokerLimit && (persisted.getStatus() != TriggeredTradeStatus.EXIT_TRIGGERED
                || persisted.getAppNgLimitId() == null || !Double.isFinite(exitPrice) || exitPrice <= 0
                || !Objects.equals(persisted.getAppNgLimitPrice(), exitPrice))) return;
        Double sanitizedRequestedExitPrice = brokerLimit ? Double.valueOf(exitPrice)
                : sanitizeExitPriceCandidate(persisted, exitPrice, "SQUARE_OFF_REQUEST");
        if (sanitizedRequestedExitPrice == null) {
            log.warn("Square-off delayed for trade {} because exitPrice={} is implausible for this instrument. Waiting for a valid traded option price.",
                    persisted.getId(), exitPrice);
            return;
        }

        if (!brokerLimit && !hasUsableTradedExitPrice(persisted, sanitizedRequestedExitPrice)) {
            log.warn("Square-off delayed for trade {} because exitPrice={} looks like spot, not the traded option LTP. Waiting for correct option LTP.",
                    persisted.getId(), sanitizedRequestedExitPrice);
            return;
        }

        // Prefer stricter claim: if current status is EXIT_TRIGGERED then move to the requested exit-order state.
        // Otherwise (e.g., forceClose) allow transition from EXECUTED into the requested exit-order state.
        int claimed = 0;
        try {
            // Try each claimable status in order, so TARGET_ORDER_PLACED trades can transition into EXIT_ORDER_PLACED.
            TriggeredTradeStatus[] claimableStatuses = new TriggeredTradeStatus[] {
                    TriggeredTradeStatus.EXIT_TRIGGERED,
                    TriggeredTradeStatus.EXECUTED,
                    TriggeredTradeStatus.TARGET_ORDER_PLACED
            };

            for (TriggeredTradeStatus fromStatus : claimableStatuses) {
                if (claimed > 0) {
                    break;
                }

                claimed = triggeredTradeRepo.claimIfStatusEquals(
                        persisted.getId(),
                        fromStatus.name(),
                        placedStatus.name(),
                        exitReason
                );
            }
        } catch (Exception e) {
            log.warn("Failed to claim exit for trade {}: {}", persisted.getId(), e.getMessage());
        }

        if (claimed == 0) {
            // someone else already claimed or trade in terminal state
            log.info("⚠️ Square-off skipped: trade {} could not be claimed for exit (already claimed/terminal)", persisted.getId());
            return;
        }

        // Persist exitReason so we record why we initiated a square-off. Do not finalize the placed state until we have an exitOrderId.
        try {
            persisted.setExitReason(exitReason);
            triggeredTradeRepo.save(persisted);
        } catch (Exception e) {
            log.debug("Failed to persist exitReason for trade {}: {}", persisted.getId(), e.getMessage());
        }

        // reload the persisted state after claim to ensure we have latest values
        persisted = triggeredTradeRepo.findById(trade.getId())
                .orElseThrow(() -> new RuntimeException("Trade not found after claim: " + trade.getId()));

        Double resolvedExitPrice = sanitizedRequestedExitPrice;
        if (!brokerLimit) {
            ExitDiagnostics exitDiagnostics = analyseExit(persisted, sanitizedRequestedExitPrice, exitReason);
            logExitDiagnostics(persisted, exitDiagnostics, sanitizedRequestedExitPrice);
            auditExitAttempt(persisted, exitDiagnostics, sanitizedRequestedExitPrice);

            resolvedExitPrice = exitDiagnostics.recommendedLimit() != null
                    ? exitDiagnostics.recommendedLimit()
                    : sanitizedRequestedExitPrice;
            if (org.com.sharekhan.appng.AppNgTrading.LIMIT_EXIT.equals(exitReason) && persisted.getAppNgLimitPrice() != null) {
                resolvedExitPrice = persisted.getAppNgLimitPrice();
            } else if (org.com.sharekhan.appng.AppNgTrading.MARKET_EXIT.equals(exitReason)) {
                resolvedExitPrice = sanitizedRequestedExitPrice;
            }
            resolvedExitPrice = sanitizeExitPriceCandidate(persisted, resolvedExitPrice, "SQUARE_OFF_RESOLVED");
            if (resolvedExitPrice == null) {
                log.warn("Square-off delayed for trade {} because resolved exit price is implausible. trigger={} requested={}",
                        persisted.getId(),
                        formatPrice(exitDiagnostics.triggerPrice()),
                        formatPrice(sanitizedRequestedExitPrice));
                return;
            }
        }

        // Resolve customerId from broker credentials if available; fallback to default
        OrderPlacementResult result = placeExitOrderAndPersist(persisted, resolvedExitPrice, exitReason, placedStatus);

        if (result == null || !result.isSuccess()) {
            TriggeredTradeSetupEntity current = triggeredTradeRepo.findById(persisted.getId()).orElse(null);
            if (current != null && current.getExitOrderId() != null && !current.getExitOrderId().isBlank()) {
                // A concurrent placement won the lock. Keep its order and state;
                // never save the stale entity as EXIT_FAILED over its order ID.
                repriceExistingExitAndChase(current, resolvedExitPrice, exitReason);
                return;
            }
            String rejectionReason = result != null ? result.getRejectionReason() : "Unknown error";
            if (result == null) {
                TradeEventLogger.logOrderRejected("EXIT", persisted, rejectionReason, sanitizedRequestedExitPrice);
            }
            log.error("❌ Exit place order failed for trade {}. Reason: {}", persisted.getId(), rejectionReason);
            reportExitIncomplete(persisted,rejectionReason);
            try {
                persisted.setStatus(TriggeredTradeStatus.EXIT_FAILED);
                triggeredTradeRepo.save(persisted);
                releaseOptionFeedIfUnused(persisted.getExchange(), persisted.getScripCode());
            } catch (Exception e) {
                log.warn("Failed to persist EXIT_FAILED state after exit placeOrder failures: {}", e.getMessage());
            }

            stopExitOrderChase(persisted.getId());

            try {
                String title = "Exit Order Placement Failed ❌";
                StringBuilder body = new StringBuilder();
                body.append("Instrument: ").append(persisted.getSymbol()).append("\n");
                body.append("Exchange: ").append(persisted.getExchange()).append("\n");
                body.append("Attempted Qty: ").append(persisted.getQuantity()).append("\n");
                body.append("Attempted Price: ").append(sanitizedRequestedExitPrice).append("\n");
                body.append("TradeId: ").append(persisted.getId()).append("\n");
                body.append("Reason: ").append(rejectionReason);
                telegramNotificationService.sendTradeMessageForBroker(persisted.getAppUserId(), persisted.getBrokerCredentialsId(), title, body.toString());
            } catch (Exception e) {
                log.warn("Failed sending telegram notification for exit placeOrder failure: {}", e.getMessage());
            }

            return;
        }
        return;
    }


    @jakarta.annotation.PostConstruct
    void logFnoEntryRiskPolicy() {
        log.info("FNO_ENTRY_RR_POLICY | minRewardRisk=1.10 | maxSpotAgeMs=5000 | levels=ORIGINAL | accounts=LIVE_AND_SIMULATOR");
    }

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private org.com.sharekhan.strategy.instrument.StrategyInstrumentResolver threeCandleInstruments;

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private org.com.sharekhan.strategy.instrument.ThreeCandleQuotes threeCandleQuotes;
    private String threeCandleUnderlyingExchange(TriggeredTradeSetupEntity trade) {
        return switch(Objects.toString(trade.getExchange(),"")){case "MX"->"MX";case "BF"->"BC";case "NF"->"NC";default->"";};
    }
    private boolean validThreeCandleEntry(TriggeredTradeSetupEntity trade) {
        if(trade.getSpotScripCode()==null||threeCandleQuotes==null||threeCandleInstruments==null)return false;
        String exchange=threeCandleUnderlyingExchange(trade);
        var quote=threeCandleQuotes.current(trade.getSpotScripCode(),exchange);
        var now=LocalDateTime.now(entryClock);
        if(!org.com.sharekhan.strategy.instrument.ThreeCandleEntryGuard.valid(trade,quote,now,threeCandleQuotes::fresh))return false;
        try {
            var instrument=threeCandleInstruments.resolve(exchange,trade.getSymbol(),now.toLocalDate());
            var option=instrument.atm(trade.getOptionType(),quote.getLastTradedPrice());
            if(trade.getLots()==null||trade.getQuantity()==null||option.getLotSize()==null
                    ||trade.getQuantity()!=Math.multiplyExact((long)option.getLotSize(),trade.getLots()))return false;
            long required=org.com.sharekhan.strategy.instrument.ThreeCandleEntryGuard.requiredBookQuantity(option.getExchange(),option.getLotSize(),trade.getLots());
            var book=quoteCacheService.getSharekhanSnapshot(option.getScripCode()).orElse(null);
            return org.com.sharekhan.strategy.instrument.ThreeCandleEntryGuard.book(book,option.getScripCode(),option.getExchange(),entryClock.instant(),required)
                    &&Objects.equals(instrument.underlying().getScripCode(),trade.getSpotScripCode())
                    &&Objects.equals(option.getScripCode(),trade.getScripCode())&&Objects.equals(option.getExpiry(),trade.getExpiry())
                    &&Objects.equals(option.getStrikePrice(),trade.getStrikePrice())
                    &&org.com.sharekhan.strategy.instrument.ThreeCandleEntryGuard.valid(trade,quote,LocalDateTime.now(entryClock),threeCandleQuotes::fresh);
        }catch(RuntimeException unavailable){return false;}
    }

    private FnoMoverEntryRiskPolicy.Check checkFnoEntryRisk(TriggeredTradeSetupEntity trade) {
        if(org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.genericSource(trade.getSource())) {
            boolean valid=validThreeCandleEntry(trade);
            var quote=trade.getSpotScripCode()==null||threeCandleQuotes==null?null:threeCandleQuotes.cached(trade.getSpotScripCode(),threeCandleUnderlyingExchange(trade));
            return new FnoMoverEntryRiskPolicy.Check(true,valid,valid?null:"THREE_CANDLE_SIGNAL_EXPIRED_OR_INVALID",quote==null?null:quote.getLastTradedPrice(),null);
        }
        if (!FnoMoverEntryRiskPolicy.owns(trade))
            return FnoMoverEntryRiskPolicy.evaluate(trade, null, null, null);
        if (!FnoMoverEntrySignal.valid(trade.getStrategyDecision(), LocalDateTime.now(entryClock))) {
            log.info("FNO_ENTRY_SIGNAL_CHECK | trigger={} | allowed=false | reason={}", triggerLogId(trade), FnoMoverEntrySignal.REJECTION);
            return new FnoMoverEntryRiskPolicy.Check(true, false, FnoMoverEntrySignal.REJECTION, null, null);
        }
        Integer code = trade.getSpotScripCode();
        var observation = code == null ? null : ltpCacheService.getPriceObservation(code);
        var check = FnoMoverEntryRiskPolicy.evaluate(trade,
                observation == null ? null : observation.price(),
                observation == null ? null : observation.observedAt(), Instant.now());
        log.info("FNO_ENTRY_RR_CHECK | trigger={} | symbol={} | side={} | spot={} | stop={} | target1={} | ratio={} | minRewardRisk=1.10 | allowed={} | reason={}",
                triggerLogId(trade), trade.getSymbol(), trade.getOptionType(), check.spot(),
                trade.getStopLoss(), trade.getTarget1(), check.ratio(), check.allowed(), check.reason());
        return check;
    }

    /** Persist the cancellation intent first; polling retains any fills, even on a timeout. */
    private void cancelFnoEntryForRisk(TriggeredTradeSetupEntity trade, EntryChaseControl control,
                                     ModifiableEntryBrokerService broker, BrokerContext ctx, String reason) {
        stopEntryOrderChase(trade.getId());
        control.setState(EntryChaseControl.State.CANCEL_PENDING);
        control.setReason(reason + ": cancelling unfilled remainder; broker confirmation required");
        entryChaseControlRepository.save(control);
        trade.setReason(reason);
        triggeredTradeRepo.save(trade);
        clearEntryButtons(control);
        broker.cancelEntryOrder(trade, ctx, trade.getOrderId());
        auditEntryOutcome(trade, "ENTRY_CANCEL_REQUESTED", reason, trade.getOrderId(), null);
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private org.com.sharekhan.coveredcall.CoveredCallGuard coveredCallGuard;

    private OrderPlacementResult attemptEntryPlacement(TriggeredTradeSetupEntity trigger,
                                                       double ltp,
                                                       BrokerContext ctx,
                                                       BrokerService brokerService) {
        return attemptEntryPlacement(trigger, ltp, ctx, brokerService, false);
    }

    private OrderPlacementResult attemptEntryPlacement(TriggeredTradeSetupEntity trigger,
                                                       double ltp,
                                                       BrokerContext ctx,
                                                       BrokerService brokerService,
                                                       boolean chaseEntryUntilExecuted) {
        if(org.com.sharekhan.coveredcall.CoveredCallRules.owns(trigger.getSource())) {
            if(coveredCallGuard==null || !(brokerService instanceof org.com.sharekhan.service.broker.SharekhanBrokerService))
                throw new InvalidTradeRequestException("This adapter does not support verified covered call execution");
            var reservation=coveredCallGuard.position(trigger);
            // The user confirmed a resting DAY limit. Quotes/depth are indicative;
            // broker matching may fill it later or partially, at this limit or better.
            // The guard above still rechecks owned delivery coverage and reservations.
            return brokerService.placeOrder(trigger,ctx,reservation.getLimitPrice());
        }
        if (org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.genericSource(trigger.getSource())
                && !validThreeCandleEntry(trigger))
            throw new EntryNotReadyException("Three-candle entry window, exact underlying quote or breakout is no longer valid");
        if (org.com.sharekhan.strategy.SpotAtrPreviousDayBigTradePlusSellStrategy.isSell(trigger.getSource())) {
            // BTP cash shorts retain their strategy limit and broker-managed exits.
            if (!(brokerService instanceof org.com.sharekhan.service.broker.SharekhanBrokerService)) {
                return OrderPlacementResult.builder().success(false).rejectionReason("BTP shorts require Sharekhan").build();
            }
            return brokerService.placeOrder(trigger, ctx, ltp);
        }
        if(org.com.sharekhan.strategy.batman.BatmanRules.owns(trigger.getSource())) {
            if(!brokerService.supportsCarryOptionShorts()) throw new InvalidTradeRequestException("Execution adapter does not support carry-forward option shorts");
            var marketPrice=batmanMarketEntry==null?java.util.OptionalDouble.empty():batmanMarketEntry.price(trigger);
            if(marketPrice.isPresent()) {
                if(!(brokerService instanceof org.com.sharekhan.service.broker.SimulatorBrokerService))throw new InvalidTradeRequestException("Reviewed market entry requires Simulator adapter");
                return brokerService.placeOrder(trigger,ctx,marketPrice.getAsDouble());
            }
            var q=batmanBooks.book(trigger.getScripCode(),trigger.getExchange(),!TradeSide.isShort(trigger),trigger.getQuantity());
            if(!org.com.sharekhan.strategy.batman.BatmanBooks.valid(q,Instant.now())) throw new EntryNotReadyException("Batman entry book unavailable");
            boolean buy=!TradeSide.isShort(trigger);var quantity=buy?q.getAskQuantity():q.getBidQuantity();double price=buy?q.getBestAsk():q.getBestBid();
            if(quantity==null||quantity<trigger.getQuantity()||(buy?price>trigger.getEntryPrice()+1e-7:price<trigger.getEntryPrice()-1e-7))throw new EntryNotReadyException("Batman book moved beyond admitted price/quantity");
            return brokerService.placeOrder(trigger,ctx,price);
        }
        if (org.com.sharekhan.appng.AppNgTrading.owns(trigger.getSource())) {
            if (!AppNgTrading.supports(brokerService, trigger.getSource()) || trigger.getBrokerCredentialsId() == null
                    || !trigger.getBrokerCredentialsId().equals(ctx.getBrokerCredentialsId())
                    || (!(brokerService instanceof org.com.sharekhan.service.broker.SimulatorBrokerService)
                    && trigger.getTriggerRequestId() == null)) {
                throw new InvalidTradeRequestException("App order requires the selected broker credential");
            }
            return brokerService.placeOrder(trigger, ctx, ltp);
        }
        OrderPlacementResult lastResult = null;
        String orderId = null;
        EntryOrderSnapshot latestSnapshot = new EntryOrderSnapshot(TradeStatus.NO_RECORDS, 0L, 0L, null);
        int maxAttempts = chaseEntryUntilExecuted || org.com.sharekhan.strategy.FnoBtstRules.SOURCE.equalsIgnoreCase(trigger.getSource())
                ? 1 : configuredEntryMaxAttempts();
        int consecutiveWideSpreads = 0;
        long requestedQuantity = trigger.getQuantity() != null ? trigger.getQuantity() : 0L;

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (attempt > 0 && orderId != null && !orderId.isBlank()) {
                latestSnapshot = fetchEntryOrderSnapshot(trigger, ctx, orderId);
                log.info("📊 Entry status before attempt {} for trade {}: status={} filled={} pending={}",
                        attempt + 1, triggerLogId(trigger), latestSnapshot.status(),
                        latestSnapshot.filledQuantity(), latestSnapshot.pendingQuantity());
                if (isOrderFilled(latestSnapshot.status())) {
                    return entryFilledResult(trigger, orderId, latestSnapshot, requestedQuantity, attempt);
                }
                if (TradeStatus.REJECTED.equals(latestSnapshot.status()) && !latestSnapshot.hasFill()) {
                    log.warn("⚠️ Entry order {} rejected before modify attempt", orderId);
                    return rejectedEntryResult(orderId, lastResult, "ENTRY_BROKER_REJECTED");
                }
            }

            EntryDiagnostics entryDiagnostics = analyseEntry(trigger, ltp);
            logEntryDiagnostics(trigger, entryDiagnostics, ltp);
            if (moverShadowRecorder != null && moverShadowRecorder.enabled() && !chaseEntryUntilExecuted
                    && "strategy:FNO_0925_MOVER_ATR_BREAKOUT".equals(trigger.getSource())) {
                moverShadowRecorder.capture(trigger,maxEntrySpreadPercent(trigger),configuredEntryHardSpreadPercent(trigger),
                        entryQuoteMaxAge().toMillis(),entryPriceCeiling(trigger,ltp),sharedDecisionExecutable(),
                        entryQuoteWindowOpen(trigger.getSource()),sharedDecisions==null?java.util.List.of():sharedDecisions.currentSignalIds());
            }

            if (!chaseEntryUntilExecuted) {
                if (!isEntrySignalStillValid(trigger)) {
                    return cancelEntryAndReconcile(trigger, ctx, brokerService, orderId, latestSnapshot,
                            requestedQuantity, "ENTRY_SIGNAL_INVALIDATED", lastResult);
                }

                if (!hasFreshEntryBook(entryDiagnostics)) {
                    log.info("⏸️ Waiting for a fresh bid/ask book before entry attempt {} for trigger {} ({})",
                            attempt + 1, triggerLogId(trigger), entryDiagnostics.reason());
                    boolean simulatorFallback = canUseSimulatorLtpFallback(ctx, ltp);
                    if (simulatorFallback) {
                        log.warn("SIMULATOR_LTP_FALLBACK | triggerId={} | reason={} | ltp={}. "
                                        + "No bid/ask book arrived; placing simulator entry at the bounded LTP.",
                                triggerLogId(trigger), entryDiagnostics.reason(), formatPrice(ltp));
                        entryDiagnostics = new EntryDiagnostics(true,
                                "SIMULATOR_LTP_FALLBACK_" + entryDiagnostics.reason(),
                                null, ltp, null, null, entryDiagnostics.quoteTimestamp());
                    } else if (attempt == maxAttempts - 1) {
                            return cancelEntryAndReconcile(trigger, ctx, brokerService, orderId, latestSnapshot,
                                    requestedQuantity, "ENTRY_BOOK_UNVERIFIED", lastResult);
                    }
                    if (!simulatorFallback) {
                        sleepBeforeEntryRetry(trigger);
                        continue;
                    }
                }

                Double spread = entryDiagnostics.spreadPercent();
                if (spread != null && spread > configuredEntryHardSpreadPercent(trigger)) {
                    return cancelEntryAndReconcile(trigger, ctx, brokerService, orderId, latestSnapshot,
                            requestedQuantity, "ENTRY_SPREAD_HARD_LIMIT_EXCEEDED", lastResult);
                }
                if (!entryDiagnostics.shouldPlace()) {
                    consecutiveWideSpreads++;
                    if (consecutiveWideSpreads >= configuredWideSpreadConfirmations()) {
                        return cancelEntryAndReconcile(trigger, ctx, brokerService, orderId, latestSnapshot,
                                requestedQuantity, "ENTRY_SPREAD_PERSISTENTLY_WIDE", lastResult);
                    }
                    log.info("⏸️ Pausing entry attempt {} for trigger {} after first wide-spread sample {}",
                            attempt + 1, triggerLogId(trigger), formatPercent(spread));
                    sleepBeforeEntryRetry(trigger);
                    continue;
                }
                consecutiveWideSpreads = 0;

                if (TradeSide.isShort(trigger)
                        ? entryDiagnostics.bestBid() != null && entryDiagnostics.bestBid() < entryPriceFloor(trigger, ltp) - 0.000001d
                        : entryDiagnostics.bestAsk() != null && entryDiagnostics.bestAsk() > entryPriceCeiling(trigger, ltp) + 0.000001d) {
                    return cancelEntryAndReconcile(trigger, ctx, brokerService, orderId, latestSnapshot,
                            requestedQuantity, "ENTRY_MAX_SLIPPAGE_EXCEEDED", lastResult);
                }

                if (attempt > 0 && !hasFreshEntryBook(entryDiagnostics)) {
                    log.info("⏸️ Skipping entry modification {} for trigger {} because quote is not fresh ({})",
                            attempt + 1, triggerLogId(trigger), entryDiagnostics.reason());
                    if (attempt == maxAttempts - 1) {
                        return cancelEntryAndReconcile(trigger, ctx, brokerService, orderId, latestSnapshot,
                                requestedQuantity, "ENTRY_STATUS_UNCONFIRMED", lastResult);
                    }
                    sleepBeforeEntryRetry(trigger);
                    continue;
                }
            }
            if (!entryDiagnostics.shouldPlace()) {
                log.info("🧵 Manual entry trigger overriding spread check for trigger {} reason={} spread={} bid={} ask={} mid={}",
                        triggerLogId(trigger),
                        entryDiagnostics.reason(),
                        formatPercent(entryDiagnostics.spreadPercent()),
                        formatPrice(entryDiagnostics.bestBid()),
                        formatPrice(entryDiagnostics.bestAsk()),
                        formatPrice(entryDiagnostics.recommendedLimit()));
            }

            double price = resolveEntryAttemptPrice(trigger, entryDiagnostics, attempt, ltp, chaseEntryUntilExecuted);
            if (!chaseEntryUntilExecuted && isEntrySlippageLimitReached(trigger, price, ltp)) {
                return cancelEntryAndReconcile(trigger, ctx, brokerService, orderId, latestSnapshot,
                        requestedQuantity, "ENTRY_MAX_SLIPPAGE_EXCEEDED", lastResult);
            }
            // Recheck after quote/price preparation, immediately before each placement or modification.
            var riskCheck = checkFnoEntryRisk(trigger);
            if (!riskCheck.allowed()) {
                return cancelEntryAndReconcile(trigger, ctx, brokerService, orderId, latestSnapshot,
                        requestedQuantity, riskCheck.reason(), lastResult);
            }
            log.info("🎯 Entry attempt {} for trigger {} at price {}", attempt + 1, triggerLogId(trigger), formatPrice(price));
            TradeEventLogger.logOrderAttempt("ENTRY", trigger, attempt + 1, attempt == 0 ? "PLACE" : "MODIFY", price, orderId);

            if (org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(trigger.getSource()) && !marketableEntry(trigger)) price=Math.min(price,trigger.getEntryPrice());
            final double admittedPrice=price;
            OrderPlacementResult result;
            if (attempt == 0) {
                if (!sharedDecisionExecutable() || !entryQuoteWindowOpen(trigger.getSource())) {
                    // This is before the first broker call: no order ID or fill can exist.
                    if (isMoverSource(trigger.getSource()))
                        throw new EntryNotReadyException("Mover entry window expired before submission; waiting for a fresh evaluation. No order submitted.");
                    return OrderPlacementResult.builder().success(false)
                            .rejectionReason("ENTRY_WINDOW_ELAPSED: no order submitted").build();
                }
                result = org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(trigger.getSource())
                        ? adxAdmission.place(trigger, () -> brokerService.placeOrder(trigger,ctx,admittedPrice))
                        : brokerService.placeOrder(trigger, ctx, price);
                if (result != null && isUsableBrokerOrderId(result.getOrderId())) {
                    orderId = result.getOrderId();
                    trigger.setOrderId(orderId);
                }
            } else {
                if (orderId == null || orderId.isBlank()) {
                    log.warn("Cannot modify entry for trigger {} because no orderId was captured from the first attempt", triggerLogId(trigger));
                    break;
                }
                if (!(brokerService instanceof ModifiableEntryBrokerService modifiableEntryBroker)) {
                    log.warn("Broker service {} does not support entry modify; aborting attempts for trigger {}", brokerService.getClass().getSimpleName(), triggerLogId(trigger));
                    break;
                }
                result = modifiableEntryBroker.modifyEntryOrder(trigger, ctx, orderId, price);
            }

            lastResult = result;
            if (result != null && result.getAttemptedPrice() == null) {
                result.setAttemptedPrice(price);
            }
            if(result!=null&&!result.isSuccess()&&result.getOrderId()==null&&orderId==null
                    &&result.getRejectionReason()!=null&&result.getRejectionReason().startsWith("MSTOCK_")
                    &&brokerService instanceof org.com.sharekhan.service.broker.MStockBrokerService)return result;
            if (result != null && !result.isSuccess() && result.isDefinitiveBrokerRejection()) {
                return result;
            }

            if (result != null && isUsableBrokerOrderId(result.getOrderId())) {
                orderId = result.getOrderId();
                trigger.setOrderId(orderId);
            } else if (result != null && isUsableBrokerOrderId(orderId)) {
                result.setOrderId(orderId);
            }

            if (result != null && result.isSuccess()) {
                log.info("✅ Entry attempt {} succeeded for trigger {} orderId={}", attempt + 1, triggerLogId(trigger), orderId);

                if (isOrderPlacementFilled(result)) {
                    if (result.getExecutedQuantity() == null) {
                        result.setExecutedQuantity(requestedQuantity);
                    }
                    return result;
                }

                if (chaseEntryUntilExecuted || brokerService instanceof org.com.sharekhan.service.broker.MStockBrokerService) {
                    return result;
                }

                if (orderId != null && !orderId.isBlank()) {
                    sleepBeforeEntryRetry(trigger);
                    latestSnapshot = fetchEntryOrderSnapshot(trigger, ctx, orderId);
                    log.info("📊 Entry status after attempt {} for trade {}: status={} filled={} pending={}",
                            attempt + 1, triggerLogId(trigger), latestSnapshot.status(),
                            latestSnapshot.filledQuantity(), latestSnapshot.pendingQuantity());

                    if (isOrderFilled(latestSnapshot.status())) {
                        return entryFilledResult(trigger, orderId, latestSnapshot, requestedQuantity, attempt + 1);
                    }
                    if (TradeStatus.REJECTED.equals(latestSnapshot.status()) && !latestSnapshot.hasFill()) {
                        return rejectedEntryResult(orderId, result, "ENTRY_BROKER_REJECTED");
                    }
                    if (attempt == maxAttempts - 1) {
                        return pendingEntryActionResult(orderId, result);
                    }

                    log.info("⏱️ Entry order {} still open after attempt {}. Preparing next price level.", orderId, attempt + 1);
                    continue;
                }

                return result;
            }

            String reason = result != null ? result.getRejectionReason() : "unknown";
            log.warn("⚠️ Entry attempt {} failed for trigger {} reason={}", attempt + 1, triggerLogId(trigger), reason);

            if (orderId != null && !orderId.isBlank()) {
                latestSnapshot = fetchEntryOrderSnapshot(trigger, ctx, orderId);
                if (isOrderFilled(latestSnapshot.status())) {
                    return entryFilledResult(trigger, orderId, latestSnapshot, requestedQuantity, attempt + 1);
                }
                if (TradeStatus.REJECTED.equals(latestSnapshot.status()) && !latestSnapshot.hasFill()) {
                    return rejectedEntryResult(orderId, result, "ENTRY_BROKER_REJECTED");
                }
            }
            if (attempt < maxAttempts - 1) {
                sleepBeforeEntryRetry(trigger);
            }
        }

        if (!chaseEntryUntilExecuted && orderId != null && !orderId.isBlank()) {
            return pendingEntryActionResult(orderId, lastResult);
        }

        log.warn("❌ Entry attempts exhausted for trigger {}. Marking as rejected.", triggerLogId(trigger));
        return rejectedEntryResult(orderId, lastResult, "ENTRY_ATTEMPTS_EXHAUSTED");
    }

    private int configuredEntryMaxAttempts() {
        return entryMaxAttempts > 0 ? entryMaxAttempts : DEFAULT_MAX_ENTRY_ATTEMPTS;
    }

    private long configuredEntryRetryDelayMillis() {
        return entryRetryDelayMillis > 0L ? entryRetryDelayMillis : DEFAULT_ENTRY_RETRY_DELAY_MS;
    }

    private double configuredEntryMaxSlippagePercent(TriggeredTradeSetupEntity trigger) {
        if (isAtrPreviousDayStrategy(trigger)) {
            return ATR_PREVIOUS_DAY_MAX_SLIPPAGE_PERCENT;
        }
        return entryMaxSlippagePercent > 0d ? entryMaxSlippagePercent : DEFAULT_ENTRY_MAX_SLIPPAGE_PERCENT;
    }

    private double configuredEntryHardSpreadPercent(TriggeredTradeSetupEntity trigger) {
        if (isAtrPreviousDayStrategy(trigger)) {
            return atrPreviousDaySpreadCap();
        }
        double hardLimit = entryHardSpreadPercent > 0d
                ? entryHardSpreadPercent
                : DEFAULT_ENTRY_HARD_SPREAD_PERCENT;
        return Math.max(hardLimit, entryMaxSpreadPercent);
    }

    private double maxEntrySpreadPercent(TriggeredTradeSetupEntity trigger) {
        return isAtrPreviousDayStrategy(trigger) ? atrPreviousDaySpreadCap() : entryMaxSpreadPercent;
    }

    private double atrPreviousDaySpreadCap() {
        return LocalTime.now(MARKET_ZONE).isBefore(ATR_PREVIOUS_DAY_OPENING_SPREAD_CUTOFF)
                ? ATR_PREVIOUS_DAY_OPENING_MAX_SPREAD_PERCENT
                : ATR_PREVIOUS_DAY_MAX_SPREAD_PERCENT;
    }

    private boolean isAtrPreviousDayStrategy(TriggeredTradeSetupEntity trigger) {
        return trigger != null && "atr-pdh-pdl-strategy".equalsIgnoreCase(trigger.getSource());
    }

    private int configuredWideSpreadConfirmations() {
        return entryWideSpreadConfirmations > 0
                ? entryWideSpreadConfirmations
                : DEFAULT_ENTRY_WIDE_SPREAD_CONFIRMATIONS;
    }

    private void sleepBeforeEntryRetry(TriggeredTradeSetupEntity trigger) {
        try {
            Thread.sleep(configuredEntryRetryDelayMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Entry retry wait interrupted for trigger {}", triggerLogId(trigger));
        }
    }

    private boolean hasFreshEntryBook(EntryDiagnostics diagnostics) {
        return diagnostics != null
                && diagnostics.bestBid() != null
                && diagnostics.bestAsk() != null
                && diagnostics.recommendedLimit() != null
                && !"STALE_BOOK".equals(diagnostics.reason())
                && !"BOOK_UNVERIFIED".equals(diagnostics.reason());
    }

    private boolean canUseSimulatorLtpFallback(BrokerContext ctx, double ltp) {
        return simulatorLtpFallbackEnabled
                && ctx != null
                && Broker.SIMULATOR.getDisplayName().equalsIgnoreCase(ctx.getBrokerName())
                && Double.isFinite(ltp)
                && ltp > 0d;
    }

    private boolean isEntrySignalStillValid(TriggeredTradeSetupEntity trigger) {
        if(trigger!=null && org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.genericSource(trigger.getSource()))
            return validThreeCandleEntry(trigger);
        if(trigger!=null && org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(trigger.getSource()))
            return org.com.sharekhan.strategy.adxdmi.AdxDmiEntryAdmission.validDecision(org.com.sharekhan.strategy.adxdmi.AdxDmiEntryAdmission.decision(trigger),LocalDateTime.now(entryClock));
        if (trigger == null || !usesSpotEntryReference(trigger)) {
            return true;
        }
        if (trigger.getSpotScripCode() == null || trigger.getEntryPrice() == null) {
            return true;
        }
        Double spotLtp = ltpCacheService.getLtp(trigger.getSpotScripCode());
        if (spotLtp == null || !Double.isFinite(spotLtp) || spotLtp <= 0d) {
            log.warn("Cannot revalidate spot entry signal for trigger {} because spot LTP is unavailable", triggerLogId(trigger));
            return true;
        }
        boolean valid = "PE".equalsIgnoreCase(trigger.getOptionType())
                ? spotLtp <= trigger.getEntryPrice()
                : spotLtp >= trigger.getEntryPrice();
        if (!valid) {
            log.warn("ENTRY_SIGNAL_INVALIDATED | trigger={} source={} direction={} currentSpot={} signalClose={} spotObservedAt={} required={}",
                    triggerLogId(trigger), trigger.getSource(), trigger.getOptionType(), spotLtp,
                    trigger.getEntryPrice(), ltpCacheService.getObservedAt(trigger.getSpotScripCode()),
                    "PE".equalsIgnoreCase(trigger.getOptionType()) ? "spot <= signal close" : "spot >= signal close");
        }
        return valid;
    }

    private boolean usesSpotEntryReference(TriggeredTradeSetupEntity trade) {
        return Boolean.TRUE.equals(trade.getUseSpotForEntry())
                || (trade.getUseSpotForEntry() == null && Boolean.TRUE.equals(trade.getUseSpotPrice()));
    }

    private boolean isEntrySlippageLimitReached(TriggeredTradeSetupEntity trigger, double attemptedPrice, double initialOptionPrice) {
        if (!Double.isFinite(attemptedPrice) || attemptedPrice <= 0d || initialOptionPrice <= 0d) {
            return true;
        }
        double ceiling = entryPriceCeiling(trigger, initialOptionPrice);
        return TradeSide.isShort(trigger) ? attemptedPrice < entryPriceFloor(trigger, initialOptionPrice) - 0.000001d
                : attemptedPrice > ceiling + 0.000001d;
    }

    private boolean marketableEntry(TriggeredTradeSetupEntity trade) {
        return trade!=null && trade.getExecutionSettings()!=null && Boolean.TRUE.equals(trade.getExecutionSettings().getMarketableEntry());
    }

    private double marketableEntryReference(TriggeredTradeSetupEntity trade,double fallback) {
        if(!marketableEntry(trade))return fallback;
        Double reference=trade.getEntryPrice();
        if(reference==null || !Double.isFinite(reference) || reference<=0)throw new IllegalArgumentException("Marketable entry requires a positive frozen traded entry reference");
        if(usesSpotEntryReference(trade))throw new IllegalArgumentException("Marketable entry requires a traded-price reference, not a spot entry");
        return reference;
    }

    private double entryPriceFloor(TriggeredTradeSetupEntity trigger, double reference) {
        reference=marketableEntryReference(trigger,reference);
        double rawFloor = reference * (1d - configuredEntryMaxSlippagePercent(trigger) / 100d);
        return alignEntryPrice(trigger, rawFloor, java.math.RoundingMode.CEILING);
    }

    private double entryPriceCeiling(TriggeredTradeSetupEntity trigger, double initialOptionPrice) {
        if(trigger!=null && org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(trigger.getSource()) && !marketableEntry(trigger))return trigger.getEntryPrice();
        initialOptionPrice=marketableEntryReference(trigger,initialOptionPrice);
        double rawCeiling = initialOptionPrice * (1d + configuredEntryMaxSlippagePercent(trigger) / 100d);
        return alignEntryPrice(trigger, rawCeiling, java.math.RoundingMode.FLOOR);
    }

    private double brokerTriggerEntryLimitPrice(double triggerPrice) {
        int ticks = brokerTriggerEntryLimitTicks > 0
                ? brokerTriggerEntryLimitTicks
                : DEFAULT_BROKER_TRIGGER_ENTRY_LIMIT_TICKS;
        return normalisePriceToTick(triggerPrice + ticks * ENTRY_TICK_SIZE);
    }

    private EntryOrderSnapshot fetchEntryOrderSnapshot(TriggeredTradeSetupEntity trade,
                                                       BrokerContext ctx,
                                                       String orderId) {
        if (trade == null || ctx == null || orderId == null || orderId.isBlank()) {
            return new EntryOrderSnapshot(TradeStatus.NO_RECORDS, 0L, 0L, null);
        }
        try {
            BrokerService service = brokerServiceFactory != null ? brokerServiceFactory.getService(ctx.getBrokerName()) : null;
            if (!(service instanceof OrderStatusBrokerService statusService)) {
                return new EntryOrderSnapshot(TradeStatus.NO_RECORDS, 0L, 0L, null);
            }
            JSONObject response = statusService.fetchOrderStatus(trade, ctx, orderId);
            TradeStatus status = evaluateOrderFinalStatus(trade, response);
            long filled = 0L;
            long pending = 0L;
            Double averagePrice = null;
            JSONArray rows = response != null ? response.optJSONArray("data") : null;
            if (rows != null) {
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row == null) {
                        continue;
                    }
                    Long rowFilled = firstLongJsonValue(row,
                            "filled_quantity", "filledQty", "execQty", "executedQuantity");
                    Long rowPending = firstLongJsonValue(row,
                            "pending_quantity", "pendingQty", "openQty");
                    if (rowFilled != null) {
                        filled = Math.max(filled, rowFilled);
                    }
                    if (rowPending != null) {
                        pending = Math.max(pending, rowPending);
                    }
                    Double rowAverage = firstDoubleJsonValue(row,
                            "avgPrice", "average_price", "execPrice");
                    if (rowAverage != null && rowAverage > 0d) {
                        averagePrice = rowAverage;
                    }
                }
            }
            long requested = trade.getQuantity() != null ? trade.getQuantity() : 0L;
            if (TradeStatus.FULLY_EXECUTED.equals(status) && filled == 0L) {
                filled = requested;
            }
            return new EntryOrderSnapshot(status, filled, pending, averagePrice);
        } catch (Exception e) {
            log.debug("Entry order snapshot failed for trade {} order {}: {}", triggerLogId(trade), orderId, e.getMessage());
            return new EntryOrderSnapshot(TradeStatus.NO_RECORDS, 0L, 0L, null);
        }
    }

    private OrderPlacementResult entryFilledResult(TriggeredTradeSetupEntity trigger,
                                                   String orderId,
                                                   EntryOrderSnapshot snapshot,
                                                   long requestedQuantity,
                                                   int attemptNumber) {
        long executedQuantity = snapshot.filledQuantity() > 0L
                ? snapshot.filledQuantity()
                : requestedQuantity;
        boolean partial = executedQuantity > 0L && executedQuantity < requestedQuantity;
        String status = partial ? "Partially Executed" : "Fully Executed";
        Double price = snapshot.averagePrice() != null ? snapshot.averagePrice() : trigger.getActualEntryPrice();
        log.info("ENTRY_FILLED_ATTEMPT_{} | trigger={} | orderId={} | status={} | executedQty={} | requestedQty={} | avgPrice={}",
                Math.max(1, attemptNumber), triggerLogId(trigger), orderId, status,
                executedQuantity, requestedQuantity, formatPrice(price));
        return OrderPlacementResult.builder()
                .success(true)
                .orderId(orderId)
                .status(status)
                .executedPrice(price)
                .executedQuantity(executedQuantity)
                .build();
    }

    private OrderPlacementResult cancelEntryAndReconcile(TriggeredTradeSetupEntity trigger,
                                                         BrokerContext ctx,
                                                         BrokerService brokerService,
                                                         String orderId,
                                                         EntryOrderSnapshot priorSnapshot,
                                                         long requestedQuantity,
                                                         String reason,
                                                         OrderPlacementResult priorResult) {
        if (orderId == null || orderId.isBlank()) {
            TradeEventLogger.logOrderRejected("ENTRY", trigger, reason, null);
            auditEntryOutcome(trigger, "ENTRY_REJECTED", reason, null, priorResult);
            return rejectedEntryResult(null, priorResult, reason);
        }
        if (!(brokerService instanceof ModifiableEntryBrokerService modifiableEntryBroker)) {
            return rejectedEntryResult(orderId, priorResult, reason + "_CANCEL_UNSUPPORTED");
        }

        try {
            modifiableEntryBroker.cancelEntryOrder(trigger, ctx, orderId);
        } catch(RuntimeException unconfirmed) {
            if(!(brokerService instanceof org.com.sharekhan.service.broker.MStockBrokerService))throw unconfirmed;
            var snapshot=fetchEntryOrderSnapshot(trigger,ctx,orderId);
            if(isOrderFilled(snapshot.status()))return entryFilledResult(trigger,orderId,snapshot,requestedQuantity,configuredEntryMaxAttempts());
            return OrderPlacementResult.builder().success(true).orderId(orderId).status("Pending")
                    .rejectionReason("MSTOCK_ENTRY_RECONCILIATION_REQUIRED").build();
        }
        log.info("🚫 Cancelled entry order {} for trigger {} reason={}", orderId, triggerLogId(trigger), reason);
        EntryOrderSnapshot reconciled = fetchEntryOrderSnapshot(trigger, ctx, orderId);
        EntryOrderSnapshot effective = reconciled.hasFill() ? reconciled : priorSnapshot;
        if (isOrderFilled(reconciled.status())) {
            log.warn("Entry order {} filled while cancellation was being reconciled", orderId);
            return entryFilledResult(trigger, orderId, reconciled, requestedQuantity, configuredEntryMaxAttempts());
        }
        if (TradeStatus.PENDING.equals(reconciled.status()) || TradeStatus.NO_RECORDS.equals(reconciled.status())) {
            log.warn("ENTRY_CANCELLATION_UNCONFIRMED | trigger={} | orderId={} | reason={} | brokerStatus={}. Keeping order under status polling.",
                    triggerLogId(trigger), orderId, reason, reconciled.status());
            return OrderPlacementResult.builder()
                    .success(true)
                    .orderId(orderId)
                    .status("Pending")
                    .attemptedPrice(priorResult != null ? priorResult.getAttemptedPrice() : null)
                    .rejectionReason(reason + "_CANCELLATION_UNCONFIRMED")
                    .build();
        }
        if (effective != null && effective.hasFill()) {
            log.warn("ENTRY_PARTIALLY_FILLED_REMAINDER_CANCELLED | trigger={} | orderId={} | executedQty={} | requestedQty={} | reason={}",
                    triggerLogId(trigger), orderId, effective.filledQuantity(), requestedQuantity, reason);
            return entryFilledResult(trigger, orderId, effective, requestedQuantity, configuredEntryMaxAttempts());
        }
        auditEntryOutcome(trigger, "ENTRY_REJECTED", reason, orderId, priorResult);
        return rejectedEntryResult(orderId, priorResult, reason);
    }

    private void auditEntryOutcome(TriggeredTradeSetupEntity trigger, String eventType, String reason,
                                   String orderId, OrderPlacementResult result) {
        if (tradeAuditService == null || trigger == null) return;
        QuoteCacheService.QuoteSnapshot quote = null;
        if (quoteCacheService != null && trigger.getScripCode() != null) {
            quote = quoteCacheService.getSnapshot(trigger.getScripCode()).orElse(null);
        }
        Double spot = trigger.getSpotScripCode() != null ? ltpCacheService.getLtp(trigger.getSpotScripCode()) : null;
        tradeAuditService.record(TradeAuditEventEntity.builder()
                .appUserId(trigger.getAppUserId()).triggerRequestId(trigger.getTriggerRequestId()).tradeId(trigger.getId())
                .strategyRunId(trigger.getStrategyRunId()).source(trigger.getSource()).symbol(trigger.getSymbol()).eventType(eventType).outcome("REJECTED")
                .reason(reason).optionType(trigger.getOptionType()).expiry(trigger.getExpiry()).strikePrice(trigger.getStrikePrice())
                .spotPrice(spot)
                .optionLtp(quote != null ? quote.getLastTradedPrice() : null)
                .bestBid(quote != null ? quote.getBestBid() : null).bestAsk(quote != null ? quote.getBestAsk() : null)
                .details("orderId=" + orderId + ", attemptedPrice=" + (result != null ? result.getAttemptedPrice() : null)
                        + ", quoteTime=" + (quote != null ? quote.getLastBookAt() : null)
                        + ", signalClose=" + trigger.getEntryPrice() + ", spotObservedAt="
                        + (trigger.getSpotScripCode() != null ? ltpCacheService.getObservedAt(trigger.getSpotScripCode()) : null))
                .build());
    }

    private void auditExitAttempt(TriggeredTradeSetupEntity trade, ExitDiagnostics diagnostics, Double requestedPrice) {
        if (tradeAuditService == null || trade == null) return;
        QuoteCacheService.QuoteSnapshot quote = null;
        if (quoteCacheService != null && trade.getScripCode() != null) {
            quote = quoteCacheService.getSnapshot(trade.getScripCode()).orElse(null);
        }
        tradeAuditService.record(TradeAuditEventEntity.builder()
                .appUserId(trade.getAppUserId()).triggerRequestId(trade.getTriggerRequestId()).tradeId(trade.getId())
                .strategyRunId(trade.getStrategyRunId()).source(trade.getSource()).symbol(trade.getSymbol()).eventType("EXIT_ORDER_ATTEMPT").outcome("PENDING")
                .reason(diagnostics != null ? diagnostics.exitReason() : null)
                .optionType(trade.getOptionType()).expiry(trade.getExpiry()).strikePrice(trade.getStrikePrice())
                .optionLtp(quote != null ? quote.getLastTradedPrice() : null)
                .bestBid(quote != null ? quote.getBestBid() : null).bestAsk(quote != null ? quote.getBestAsk() : null)
                .details("requestedPrice=" + requestedPrice + ", recommendedLimit="
                        + (diagnostics != null ? diagnostics.recommendedLimit() : null)
                        + ", quoteTime=" + (quote != null ? quote.getLastBookAt() : null))
                .build());
    }

    private OrderPlacementResult rejectedEntryResult(String orderId,
                                                     OrderPlacementResult priorResult,
                                                     String reason) {
        return OrderPlacementResult.builder()
                .success(false)
                .orderId(orderId)
                .status(orderId == null ? "Rejected" : "Cancelled")
                .attemptedPrice(priorResult != null ? priorResult.getAttemptedPrice() : null)
                .rejectionReason(reason)
                .build();
    }

    private TradeStatus fetchEntryOrderStatus(TriggeredTradeSetupEntity trade,
                                              BrokerContext ctx,
                                              String orderId) {
        return fetchOrderStatus(trade, ctx, orderId);
    }

    private TradeStatus fetchOrderStatus(TriggeredTradeSetupEntity trade,
                                         BrokerContext ctx,
                                         String orderId) {
        return evaluateOrderFinalStatus(trade, fetchOrderHistory(trade, ctx, orderId));
    }

    private JSONObject fetchOrderHistory(TriggeredTradeSetupEntity trade,
                                         BrokerContext ctx,
                                         String orderId) {
        if (trade == null || ctx == null || orderId == null || orderId.isBlank()) {
            return null;
        }

        Broker broker;
        try {
            broker = Broker.fromDisplayName(ctx.getBrokerName());
        } catch (Exception ignore) {
            return null;
        }

        try {
            BrokerService brokerService = brokerServiceFactory != null ? brokerServiceFactory.getService(ctx.getBrokerName()) : null;
            if (!(brokerService instanceof OrderStatusBrokerService orderStatusBrokerService)) {
                return null;
            }
            JSONObject response=orderStatusBrokerService.fetchOrderStatus(trade, ctx, orderId);
            if(response!=null && eventPublisher!=null && trade.getId()!=null
                && (isEntryOrderChaseActive(trade.getId()) || isExitOrderChaseActive(trade.getId())))
                eventPublisher.publishEvent(new org.com.sharekhan.monitoring.BrokerOrderSnapshotEvent(
                    trade.getId(),trade.getBrokerCredentialsId(),orderId,response.toString()));
            return response;
        } catch (Exception e) {
            log.debug("Order status fetch failed for trade {} order {}: {}", trade.getId(), orderId, e.getMessage());
            return null;
        }
    }

    private boolean isOrderFilled(TradeStatus status) {
        return TradeStatus.FULLY_EXECUTED.equals(status);
    }

    private boolean isOrderPlacementFilled(OrderPlacementResult result) {
        return result != null
                && result.isSuccess()
                && (ShareKhanOrderUtil.isFullyExecutedStatus(result.getStatus())
                    || (result.getStatus() != null
                        && result.getStatus().toLowerCase(Locale.ROOT).contains("partial")
                        && result.getExecutedQuantity() != null
                        && result.getExecutedQuantity() > 0L));
    }

    private Integer resolveExecutedLots(TriggeredTradeSetupEntity requestedTrade, Long executedQuantity) {
        if (requestedTrade == null || executedQuantity == null || executedQuantity <= 0L) {
            return requestedTrade != null ? requestedTrade.getLots() : null;
        }
        Long requestedQuantity = requestedTrade.getQuantity();
        Integer requestedLots = requestedTrade.getLots();
        if (requestedQuantity == null || requestedQuantity <= 0L || requestedLots == null || requestedLots <= 0) {
            return requestedLots;
        }
        if (executedQuantity.equals(requestedQuantity)) {
            return requestedLots;
        }
        if (requestedQuantity % requestedLots != 0L) {
            return null;
        }
        long lotSize = requestedQuantity / requestedLots;
        if (lotSize <= 0L || executedQuantity % lotSize != 0L) {
            return null;
        }
        long executedLots = executedQuantity / lotSize;
        return executedLots > 0L && executedLots <= Integer.MAX_VALUE ? (int) executedLots : null;
    }

    boolean isUsableBrokerOrderId(String orderId) {
        if (orderId == null || orderId.isBlank()) {
            return false;
        }
        String normalized = orderId.trim();
        return !"0".equals(normalized)
                && !"NA".equalsIgnoreCase(normalized)
                && !"null".equalsIgnoreCase(normalized);
    }

    private void scheduleEntryOrderChase(TriggeredTradeSetupEntity trade) {
        scheduleEntryOrderChase(trade, false);
    }

    /**
     * Broker-side option entries are stop-limit orders.  Do not modify them
     * before the broker has activated the trigger; doing so could move the
     * configured entry condition.  Once activated, chase only within the
     * configured maximum entry slippage.
     */
    private void scheduleBrokerTriggerEntryChase(TriggeredTradeSetupEntity trade) {
        scheduleEntryOrderChase(trade, true);
    }

    private void scheduleEntryOrderChase(TriggeredTradeSetupEntity trade, boolean waitForBrokerTrigger) {
        synchronized (entryDecisionLock(trade == null ? null : trade.getId())) {
            scheduleEntryOrderChaseLocked(trade, waitForBrokerTrigger);
        }
    }

    private void scheduleEntryOrderChaseLocked(TriggeredTradeSetupEntity trade, boolean waitForBrokerTrigger) {
        if (trade != null && org.com.sharekhan.coveredcall.CoveredCallRules.owns(trade.getSource())) return;
        if (trade != null && org.com.sharekhan.strategy.SpotAtrPreviousDayBigTradePlusSellStrategy.isSell(trade.getSource())) return;
        if (trade == null || trade.getId() == null || !isUsableBrokerOrderId(trade.getOrderId())) {
            return;
        }
        if (!TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION.equals(trade.getStatus())) {
            return;
        }

        BrokerContext ctx = resolveBrokerContext(trade.getBrokerCredentialsId(), trade.getAppUserId());
        if (ctx == null || ctx.getBrokerName() == null) {
            return;
        }

        BrokerService brokerService = brokerServiceFactory.getService(ctx.getBrokerName());
        if (!(brokerService instanceof ModifiableEntryBrokerService modifiableEntryBroker)) {
            log.debug("Skipping entry chase for trade {} because broker {} cannot modify entry orders",
                    trade.getId(), ctx.getBrokerName());
            return;
        }

        long tradeId = trade.getId();
        String orderId = trade.getOrderId();
        EntryChaseControl control = entryChaseControlRepository.findById(tradeId).orElse(null);
        if (control == null) {
            control = newEntryControl(trade, waitForBrokerTrigger);
            entryChaseControlRepository.save(control);
        }
        if (control.getState() != EntryChaseControl.State.RUNNING) return;
        stopEntryOrderChase(tradeId);

        EntryChaseState state = new EntryChaseState();
        state.modifyAttempts = control.getAttempts();
        state.lastPrice = control.getLastPrice();
        entryChaseStates.put(tradeId, state);

        long delayMillis = "OI".equalsIgnoreCase(trade.getInstrumentType() != null ? trade.getInstrumentType().trim() : "")
                ? 1000L
                : 2000L;

        Runnable task = () -> {
            synchronized (entryDecisionLock(tradeId)) {
                try {
                    EntryChaseControl currentControl = entryChaseControlRepository.findById(tradeId).orElse(null);
                    if (currentControl == null || currentControl.getState() != EntryChaseControl.State.RUNNING) {
                        stopEntryOrderChase(tradeId);
                        return;
                    }
                    TriggeredTradeSetupEntity latest = triggeredTradeRepo.findById(tradeId).orElse(null);
                    if (latest == null || !TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION.equals(latest.getStatus())) {
                        stopEntryOrderChase(tradeId);
                        return;
                    }

                    if(org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(latest.getSource()) && !isEntrySignalStillValid(latest)) {
                        cancelStrategyRunEntry(tradeId,latest.getStrategyRunId());stopEntryOrderChase(tradeId);return;
                    }
                    if (org.com.sharekhan.strategy.straddle.ExpiryLongStraddleStrategy.owns(latest.getSource())
                            && !org.com.sharekhan.strategy.straddle.ExpiryStraddleRules.entryAllowed(latest.getSource(), LocalDateTime.now(ZoneId.of("Asia/Kolkata")))) {
                        cancelTimedStrategyEntry(tradeId);
                        stopEntryOrderChase(tradeId);
                        return;
                    }
                    if(runCoordinator!=null && !runCoordinator.isOpen(latest.getStrategyRunId())) {
                        cancelStrategyRunEntry(latest.getId(),latest.getStrategyRunId());stopEntryOrderChase(tradeId);return;
                    }
                    String latestOrderId = latest.getOrderId();
                    if (!isUsableBrokerOrderId(latestOrderId)) {
                        stopEntryOrderChase(tradeId);
                        return;
                    }

                    JSONObject orderHistory = fetchOrderHistory(latest, ctx, latestOrderId);
                    TradeStatus status = evaluateOrderFinalStatus(latest, orderHistory);
                    if (isOrderFilled(status)) {
                        closeEntryDecision(currentControl);
                        return;
                    }
                    if (TradeStatus.REJECTED.equals(status)) {
                        closeEntryDecision(currentControl);
                        return;
                    }
                    if (TradeStatus.NO_RECORDS.equals(status)) return;

                    var riskCheck = checkFnoEntryRisk(latest);
                    if (!riskCheck.allowed()) {
                        cancelFnoEntryForRisk(latest, currentControl, modifiableEntryBroker, ctx, riskCheck.reason());
                        return;
                    }

                    EntryChaseState chaseState = entryChaseStates.computeIfAbsent(tradeId, id -> new EntryChaseState());
                    if (waitForBrokerTrigger && !chaseState.triggerActivated) {
                        if (!isBrokerTriggerActivated(orderHistory)) {
                            return;
                        }
                        chaseState.triggerActivated = true;
                        log.info("🧵 Broker entry trigger activated for trade {} order {}; starting bounded fill chase",
                                tradeId, latestOrderId);
                    }

                    if (currentControl.getAttempts() >= configuredEntryMaxAttempts()) {
                        pauseEntryChase(latest, currentControl, "Maximum entry attempts reached");
                        return;
                    }
                    Double candidatePrice = waitForBrokerTrigger
                            ? determineBrokerTriggeredEntryChasePrice(latest)
                            : determineEntryChasePrice(latest, chaseState);
                    if (candidatePrice == null || candidatePrice <= 0) {
                        return;
                    }

                    double ceiling = entryPriceCeiling(latest, latest.getEntryPrice());
                    if (isEntrySlippageLimitReached(latest, candidatePrice, latest.getEntryPrice())) {
                        pauseEntryChase(latest, currentControl, "Automatic entry slippage limit reached");
                        return;
                    }

                    var finalRiskCheck = checkFnoEntryRisk(latest);
                    if (!finalRiskCheck.allowed()) {
                        cancelFnoEntryForRisk(latest, currentControl, modifiableEntryBroker, ctx, finalRiskCheck.reason());
                        return;
                    }
                    TradeEventLogger.logOrderAttempt("ENTRY_CHASE", latest, chaseState.modifyAttempts + 1, "MODIFY", candidatePrice, latestOrderId);
                    currentControl.setAttempts(currentControl.getAttempts() + 1);
                    entryChaseControlRepository.save(currentControl); // consume budget before broker I/O
                    var submissionRiskCheck = checkFnoEntryRisk(latest);
                    if (!submissionRiskCheck.allowed()) {
                        cancelFnoEntryForRisk(latest, currentControl, modifiableEntryBroker, ctx, submissionRiskCheck.reason());
                        return;
                    }
                    OrderPlacementResult modifyResult = modifiableEntryBroker.modifyEntryOrder(latest, ctx, latestOrderId, candidatePrice);
                    if (modifyResult != null && modifyResult.getAttemptedPrice() == null) {
                        modifyResult.setAttemptedPrice(candidatePrice);
                    }

                    if (modifyResult != null && modifyResult.isSuccess()) {
                        String updatedOrderId = modifyResult.getOrderId();
                        if (isUsableBrokerOrderId(updatedOrderId) && !updatedOrderId.equals(latestOrderId)) {
                            latest.setOrderId(updatedOrderId);
                            triggeredTradeRepo.save(latest);
                        }
                        chaseState.lastPrice = candidatePrice;
                        chaseState.modifyAttempts = currentControl.getAttempts();
                        currentControl.setLastPrice(candidatePrice);
                        currentControl.setOrderId(latest.getOrderId());
                        entryChaseControlRepository.save(currentControl);
                        log.info("🧵 Entry chase adjusting trade {} order {} to {}",
                                tradeId, updatedOrderId != null ? updatedOrderId : latestOrderId, formatPrice(candidatePrice));

                        if (isOrderPlacementFilled(modifyResult)) {
                            closeEntryDecision(currentControl);
                        } else if (chaseState.modifyAttempts >= configuredEntryMaxAttempts()) {
                            pauseEntryChase(latest, currentControl, "Maximum entry attempts reached");
                        }
                    } else {
                        log.warn("⚠️ Entry chase modify failed for trade {}: {}",
                                tradeId,
                                modifyResult != null ? modifyResult.getRejectionReason() : "No response");
                        pauseEntryChase(latest, currentControl, "Entry modification failed; check broker status");
                    }
                } catch (Exception e) {
                    log.warn("⚠️ Entry chase iteration failed for trade {}: {}", tradeId, e.getMessage());
                }
            }
        };

        ScheduledFuture<?> future = entryChaseScheduler.scheduleWithFixedDelay(task, delayMillis, delayMillis, TimeUnit.MILLISECONDS);
        entryChaseFutures.put(tradeId, future);
        log.info("🧵 Entry chase started for trade {} order {}", tradeId, orderId);
    }

    public void reconcileEntryUnderLock(Long tradeId, Runnable reconciliation) {
        synchronized (entryDecisionLock(tradeId)) {
            reconciliation.run();
        }
    }

    private OrderPlacementResult pendingEntryActionResult(String orderId, OrderPlacementResult prior) {
        return OrderPlacementResult.builder().success(true).orderId(orderId).status("Pending")
                .attemptedPrice(prior != null ? prior.getAttemptedPrice() : null)
                .rejectionReason(ENTRY_AWAITING_ACTION).build();
    }

    private EntryChaseControl newEntryControl(TriggeredTradeSetupEntity trade, boolean waitForTrigger) {
        EntryChaseControl control = new EntryChaseControl();
        control.setTradeId(trade.getId());
        control.setOrderId(trade.getOrderId());
        control.setState(EntryChaseControl.State.RUNNING);
        control.setWaitForBrokerTrigger(waitForTrigger);
        return control;
    }

    private void pauseEntryChase(TriggeredTradeSetupEntity trade, EntryChaseControl control, String reason) {
        stopEntryOrderChase(trade.getId());
        clearEntryButtons(control);
        control.setState(EntryChaseControl.State.PAUSED);
        control.setDecisionToken(UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        control.setReason(reason);
        entryChaseControlRepository.save(control);
        notifyEntryDecision(trade, control);
    }

    private void clearEntryButtons(EntryChaseControl control) {
        if (control.getTelegramMessageId() != null) {
            telegramNotificationService.clearEntryActionButtons(control.getTelegramMessageId());
            control.setTelegramMessageId(null);
        }
    }

    private void notifyEntryDecision(TriggeredTradeSetupEntity trade, EntryChaseControl control) {
        if (control.getTelegramMessageId() != null) return;
        BrokerContext ctx = resolveBrokerContext(trade.getBrokerCredentialsId(), trade.getAppUserId());
        EntryOrderSnapshot snapshot = fetchEntryOrderSnapshot(trade, ctx, trade.getOrderId());
        if (snapshot.status() == TradeStatus.FULLY_EXECUTED || snapshot.status() == TradeStatus.REJECTED) {
            closeEntryDecision(control);
            return;
        }
        String remaining = snapshot.status() == TradeStatus.NO_RECORDS ? "awaiting broker confirmation"
                : String.valueOf(Math.max(0L, (trade.getQuantity() == null ? 0L : trade.getQuantity()) - snapshot.filledQuantity()));
        String body = "Instrument: " + trade.getSymbol()
                + (trade.getStrikePrice() == null ? "" : " " + trade.getStrikePrice())
                + (trade.getOptionType() == null ? "" : " " + trade.getOptionType())
                + "\nTrade: #" + trade.getId() + " | Order: " + control.getOrderId()
                + "\n" + control.getReason() + " (attempts: " + control.getAttempts() + ")"
                + "\nOrder quantity: " + trade.getQuantity() + " | Pending quantity: " + remaining
                + "\nLast limit price: " + formatPrice(control.getLastPrice())
                + "\nThe order remains open and may still fill."
                + "\nRetry: up to " + configuredEntryMaxAttempts() + " more modifications."
                + "\nMarket: reprice once to the current best ask, even beyond the automatic slippage limit. A fill is not guaranteed."
                + "\nCancel: cancel the unfilled remainder.";
        Long messageId = telegramNotificationService.sendEntryActionMessageForBroker(trade.getAppUserId(), trade.getBrokerCredentialsId(), body,
                trade.getId() + ":" + control.getDecisionToken());
        if (messageId != null) {
            control.setTelegramMessageId(messageId);
            entryChaseControlRepository.save(control);
        }
    }

    /** Called only by the authenticated Telegram callback handler. No replacement orders are placed. */
    public String handleEntryAction(Long tradeId, String token, String action) {
        synchronized (entryDecisionLock(tradeId)) {
            if (!Set.of("retry", "market", "cancel").contains(action)) return "Invalid entry action.";
            EntryChaseControl control = entryChaseControlRepository.findById(tradeId).orElse(null);
            if (control == null || control.getState() != EntryChaseControl.State.PAUSED
                    || token == null || !token.equals(control.getDecisionToken())) {
                return "This action has expired or was already handled. Use the latest message.";
            }
            TriggeredTradeSetupEntity trade = triggeredTradeRepo.findById(tradeId).orElse(null);
            if (trade == null || trade.getStatus() != TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION
                    || !Objects.equals(control.getOrderId(), trade.getOrderId())) {
                closeEntryDecision(control);
                return "The order is no longer awaiting an entry action.";
            }
            if(org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(trade.getSource()) && !"cancel".equals(action)
                    && (!isEntrySignalStillValid(trade) || "market".equals(action)))return "ADX fixed-price signal expired or market repricing is unavailable; cancellation remains available.";
            if(runCoordinator!=null && !runCoordinator.isOpen(trade.getStrategyRunId()) && !"cancel".equals(action)) return "Strategy instance closing; entry retry disabled.";
            if (org.com.sharekhan.strategy.straddle.ExpiryLongStraddleStrategy.owns(trade.getSource()) && !"cancel".equals(action))
                return "Timed straddle entries cannot be retried or repriced manually. Waiting for cancellation/fill reconciliation.";
            BrokerContext ctx = resolveBrokerContext(trade.getBrokerCredentialsId(), trade.getAppUserId());
            if (!isBrokerContextUsable(ctx)
                    || !(brokerServiceFactory.getService(ctx.getBrokerName()) instanceof ModifiableEntryBrokerService broker)) {
                return "Broker unavailable. The order remains paused; try again.";
            }
            EntryOrderSnapshot snapshot = fetchEntryOrderSnapshot(trade, ctx, trade.getOrderId());
            if (snapshot.status() == TradeStatus.NO_RECORDS) return "Cannot confirm broker status. No action taken; try again.";
            if (snapshot.status() != TradeStatus.PENDING) {
                closeEntryDecision(control);
                return "The broker reports a completed order. Status polling will reconcile the fill or cancellation.";
            }
            if (!"cancel".equals(action) && Boolean.TRUE.equals(trade.getIntraday()) && !isIntradayEntryWindowOpen(trade.getSource())) {
                return "The intraday entry cutoff has passed. You can still cancel the order.";
            }
            Double price = null;
            if ("market".equals(action)) {
                EntryDiagnostics book = analyseEntry(trade, null);
                // Use the executable side for this entry, including cash shorts.
                // Keep the original total quantity: broker modification reprices only the unfilled remainder.
                Double executable = TradeSide.isShort(trade) ? book.bestBid() : book.bestAsk();
                if (!hasFreshEntryBook(book) || executable == null
                        || !Double.isFinite(executable) || executable <= 0d) {
                    return "No fresh best ask available. No modification sent; try again.";
                }
                price = normalisePriceToTick(executable);
            }
            if (!"cancel".equals(action)) {
                var riskCheck = checkFnoEntryRisk(trade);
                if (!riskCheck.allowed()) {
                    cancelFnoEntryForRisk(trade, control, broker, ctx, riskCheck.reason());
                    return "FNO entry no longer meets admission validation; cancellation requested for the unfilled remainder. Any fills remain under monitoring.";
                }
            }
            // Invalidate this generation before broker I/O, including ambiguous timeouts/restarts.
            control.setState(EntryChaseControl.State.ACTION_PENDING);
            entryChaseControlRepository.save(control);
            clearEntryButtons(control);
            try {
                if (!"cancel".equals(action) && "ENTRY_USER_CANCEL_REQUESTED".equals(trade.getReason())) {
                    trade.setReason(null);
                    triggeredTradeRepo.save(trade);
                }
                if ("retry".equals(action)) {
                    control.setAttempts(0);
                    control.setLastPrice(null);
                    control.setState(EntryChaseControl.State.RUNNING);
                    entryChaseControlRepository.save(control);
                    scheduleEntryOrderChase(trade, control.isWaitForBrokerTrigger());
                    return "Retry started for trade #" + tradeId + ": up to " + configuredEntryMaxAttempts() + " modifications.";
                }
                if ("cancel".equals(action)) {
                    // Persist first: on a timeout/restart do not blindly resubmit a cancellation.
                    control.setState(EntryChaseControl.State.CANCEL_PENDING);
                    control.setReason("Cancellation requested; waiting for broker confirmation");
                    entryChaseControlRepository.save(control);
                    trade.setReason("ENTRY_USER_CANCEL_REQUESTED");
                    triggeredTradeRepo.save(trade);
                    broker.cancelEntryOrder(trade, ctx, trade.getOrderId());
                    return "Cancellation requested for trade #" + tradeId + ". Waiting for broker confirmation; any fills are retained.";
                }
                var submissionRiskCheck = checkFnoEntryRisk(trade);
                if (!submissionRiskCheck.allowed()) {
                    cancelFnoEntryForRisk(trade, control, broker, ctx, submissionRiskCheck.reason());
                    return "FNO signal expired or admission changed; cancellation requested for the unfilled remainder. Any fills are retained.";
                }
                OrderPlacementResult result = broker.modifyEntryOrder(trade, ctx, trade.getOrderId(), price);
                if (result != null && result.isSuccess()) {
                    if (isUsableBrokerOrderId(result.getOrderId()) && !result.getOrderId().equals(trade.getOrderId())) {
                        trade.setOrderId(result.getOrderId());
                        triggeredTradeRepo.save(trade);
                        control.setOrderId(result.getOrderId());
                    }
                    control.setLastPrice(price);
                    if (isOrderPlacementFilled(result)) {
                        closeEntryDecision(control);
                        return "Broker reports trade #" + tradeId + " filled. Status polling will reconcile execution.";
                    }
                    pauseEntryChase(trade, control, "Repriced once to best ask; waiting for fill or your next action");
                    return "Trade #" + tradeId + " repriced to best ask " + formatPrice(price) + ". Fill confirmation remains with broker polling.";
                }
                pauseEntryChase(trade, control, "Best-ask modification not confirmed; check broker status before retrying");
                return "Modification was not confirmed. The order remains under monitoring; use the new action message.";
            } catch (RuntimeException e) {
                pauseEntryChase(trade, control, "Action outcome uncertain; broker status will be checked before another action");
                log.warn("Entry action {} failed for trade {}: {}", action, tradeId, e.getClass().getSimpleName());
                return "Action outcome uncertain. Check the latest message; broker status polling continues.";
            }
        }
    }

    private void closeEntryDecision(EntryChaseControl control) {
        stopEntryOrderChase(control.getTradeId());
        clearEntryButtons(control);
        control.setState(EntryChaseControl.State.CLOSED);
        entryChaseControlRepository.save(control);
    }

    /** Recover budgets/decisions after restart and retry undelivered Telegram prompts. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 30000, initialDelay = 30000)
    public void recoverEntryDecisions() {
        for (EntryChaseControl control : entryChaseControlRepository.findByStateNot(EntryChaseControl.State.CLOSED)) {
            synchronized (entryDecisionLock(control.getTradeId())) {
                // Reload under the same lock as callbacks; the initial list may be stale.
                control = entryChaseControlRepository.findById(control.getTradeId()).orElse(null);
                if (control == null || control.getState() == EntryChaseControl.State.CLOSED) continue;
                try {
                    TriggeredTradeSetupEntity trade = triggeredTradeRepo.findById(control.getTradeId()).orElse(null);
                    if (trade == null || trade.getStatus() != TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION
                            || !Objects.equals(trade.getOrderId(), control.getOrderId())) {
                        closeEntryDecision(control);
                        continue;
                    }
                    if (FnoMoverEntryRiskPolicy.owns(trade)
                            && !FnoMoverEntrySignal.valid(trade.getStrategyDecision(), LocalDateTime.now(entryClock))) {
                        // Paused/uncertain orders can still be open at the broker. Do not offer
                        // a fresh retry or assume that an expiry/cancellation intent made them flat.
                        stopEntryOrderChase(trade.getId());
                        clearEntryButtons(control);
                        control.setState(EntryChaseControl.State.CANCEL_PENDING);
                        control.setReason("Expired FNO signal; awaiting broker status/cancellation confirmation");
                        entryChaseControlRepository.save(control);
                        trade.setReason(FnoMoverEntrySignal.REJECTION);
                        triggeredTradeRepo.save(trade);
                        BrokerContext ctx = resolveBrokerContext(trade.getBrokerCredentialsId(), trade.getAppUserId());
                        if (!isBrokerContextUsable(ctx)) continue;
                        EntryOrderSnapshot snapshot = fetchEntryOrderSnapshot(trade, ctx, trade.getOrderId());
                        if (snapshot.status() == TradeStatus.PENDING) {
                            BrokerService broker = brokerServiceFactory.getService(ctx.getBrokerName());
                            if (broker instanceof ModifiableEntryBrokerService modifiable)
                                cancelFnoEntryForRisk(trade, control, modifiable, ctx, FnoMoverEntrySignal.REJECTION);
                        } else if (snapshot.status() != TradeStatus.NO_RECORDS) {
                            closeEntryDecision(control);
                        }
                        continue;
                    }
                    if (control.getState() == EntryChaseControl.State.RUNNING) {
                        if (!isEntryOrderChaseActive(trade.getId())) scheduleEntryOrderChase(trade, control.isWaitForBrokerTrigger());
                    } else if (control.getState() == EntryChaseControl.State.ACTION_PENDING) {
                        pauseEntryChase(trade, control, "Action interrupted; broker status will be checked before another action");
                    } else if (control.getState() == EntryChaseControl.State.CANCEL_PENDING) {
                        BrokerContext ctx = resolveBrokerContext(trade.getBrokerCredentialsId(), trade.getAppUserId());
                        EntryOrderSnapshot snapshot = fetchEntryOrderSnapshot(trade, ctx, trade.getOrderId());
                        if (snapshot.status() == TradeStatus.PENDING) {
                            pauseEntryChase(trade, control, "Cancellation not yet confirmed; order still open");
                        } else if (snapshot.status() != TradeStatus.NO_RECORDS) {
                            closeEntryDecision(control);
                        }
                    } else {
                        notifyEntryDecision(trade, control);
                    }
                } catch (RuntimeException e) {
                    log.warn("Entry decision recovery failed for trade {}: {}", control.getTradeId(), e.getClass().getSimpleName());
                }
            }
        }
    }

    public void stopEntryOrderChase(Long tradeId) {
        if (tradeId == null) {
            return;
        }
        ScheduledFuture<?> future = entryChaseFutures.remove(tradeId);
        if (future != null) {
            future.cancel(false);
            log.info("🧵 Entry chase completed for trade {}", tradeId);
        }
        entryChaseStates.remove(tradeId);
    }

    public boolean isEntryOrderChaseActive(Long tradeId) {
        return tradeId != null && entryChaseStates.containsKey(tradeId);
    }

    private Double determineEntryChasePrice(TriggeredTradeSetupEntity trade, EntryChaseState state) {
        if (trade == null) {
            return null;
        }

        Double fallbackLtp = resolveEntryReferencePrice(trade.getScripCode(), "determineEntryChasePrice");
        if (fallbackLtp == null && ltpCacheService != null && trade.getScripCode() != null) {
            fallbackLtp = ltpCacheService.getLtp(trade.getScripCode());
        }
        if (fallbackLtp == null || fallbackLtp <= 0) {
            fallbackLtp = trade.getEntryPrice();
        }
        if (fallbackLtp == null || fallbackLtp <= 0) {
            return null;
        }

        EntryDiagnostics diagnostics = analyseEntry(trade, fallbackLtp);
        if (!diagnostics.shouldPlace()) {
            log.info("🧵 Entry chase continuing despite spread check for trade {} reason={} spread={} bid={} ask={} mid={}",
                    trade.getId(),
                    diagnostics.reason(),
                    formatPercent(diagnostics.spreadPercent()),
                    formatPrice(diagnostics.bestBid()),
                    formatPrice(diagnostics.bestAsk()),
                    formatPrice(diagnostics.recommendedLimit()));
        }

        int attemptIndex = Math.min(state.modifyAttempts + 1, MANUAL_ENTRY_CHASE_MAX_ATTEMPT_INDEX);
        return resolveEntryAttemptPrice(trade, diagnostics, attemptIndex, fallbackLtp, true);
    }

    private Double determineBrokerTriggeredEntryChasePrice(TriggeredTradeSetupEntity trade) {
        EntryDiagnostics diagnostics = analyseEntry(trade, null);
        if (!hasFreshEntryBook(diagnostics) || diagnostics.bestAsk() == null) {
            log.info("🧵 Waiting for a fresh best ask before chasing broker-triggered entry trade {} ({})",
                    trade.getId(), diagnostics.reason());
            return null;
        }
        return normalisePriceToTick(diagnostics.bestAsk() + ENTRY_TICK_SIZE);
    }

    private boolean isBrokerTriggerActivated(JSONObject orderHistory) {
        if (orderHistory == null) {
            return false;
        }
        JSONArray rows = orderHistory.optJSONArray("data");
        if (rows == null) {
            return false;
        }
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String status = firstNonBlankJsonString(row, "orderStatus", "status").toLowerCase(Locale.ROOT);
            String requestStatus = firstNonBlankJsonString(row, "requestStatus", "request_status")
                    .toLowerCase(Locale.ROOT);
            // Sharekhan reports an untriggered stop order as Trigger Pending and
            // an activated but unfilled order as Open/Triggered.  Its order-history
            // response may instead retain orderStatus=Pending and expose activation
            // only through requestStatus=TRIGGERED.
            if (status.contains("triggered") || status.contains("open") || status.contains("partial")
                    || requestStatus.contains("triggered") || requestStatus.contains("open")) {
                return true;
            }
        }
        return false;
    }

    private void scheduleExitOrderChase(TriggeredTradeSetupEntity trade) {scheduleExitOrderChase(trade,false);}

    private void scheduleExitOrderChase(TriggeredTradeSetupEntity trade,boolean recovering) {
        if (trade != null && org.com.sharekhan.coveredcall.CoveredCallCloseSession.REASON.equals(trade.getExitReason())) return;
        if (trade == null || trade.getId() == null) {
            return;
        }

        TriggeredTradeSetupEntity latestTrade = triggeredTradeRepo.findById(trade.getId()).orElse(trade);
        if (org.com.sharekhan.coveredcall.CoveredCallCloseSession.REASON.equals(latestTrade.getExitReason())
                || org.com.sharekhan.appng.AppNgTrading.LIMIT_EXIT.equals(latestTrade.getExitReason())
                || AppNgTrading.brokerLimit(latestTrade)) return;
        if (latestTrade.getExitOrderId() == null || latestTrade.getExitOrderId().isBlank()) {
            return;
        }

        if (!TriggeredTradeStatus.EXIT_ORDER_PLACED.equals(latestTrade.getStatus())) {
            log.debug("Skipping exit chase for trade {} in status {}", latestTrade.getId(), latestTrade.getStatus());
            return;
        }

        BrokerContext ctx = resolveBrokerContext(latestTrade.getBrokerCredentialsId(), latestTrade.getAppUserId());
        if (ctx == null || ctx.getBrokerName() == null) {
            return;
        }

        Broker broker;
        try {
            broker = Broker.fromDisplayName(ctx.getBrokerName());
        } catch (Exception ignore) {
            return;
        }

        BrokerService brokerService = brokerServiceFactory.getService(ctx.getBrokerName());
        if (broker != Broker.SHAREKHAN && !(brokerService instanceof ModifiableEntryBrokerService)) {
            return;
        }

        long tradeId = latestTrade.getId();
        stopExitOrderChase(tradeId);

        ExitChaseState state = new ExitChaseState();
        state.startedAt = recovering && latestTrade.getExitOrderPlacedAt()!=null
                ? latestTrade.getExitOrderPlacedAt().atZone(MARKET_ZONE).toInstant() : exitChaseClock.instant();
        if(exitControls!=null) {
            var control=exitControls.begin(latestTrade,state.startedAt);
            if(!control.isActive()) return;
            state.startedAt=control.getStartedAt();
        }
        exitChaseStates.put(tradeId, state);

        String exitOrderId = latestTrade.getExitOrderId();
        long delayMillis = "OI".equalsIgnoreCase(latestTrade.getInstrumentType() != null ? latestTrade.getInstrumentType().trim() : "")
                ? 750L
                : 1500L;

        Runnable task = () -> {
            synchronized(entryDecisionLock(tradeId)) {
                try {
                    TriggeredTradeSetupEntity latest = triggeredTradeRepo.findById(tradeId).orElse(null);
                    if (latest == null || !exitOrderId.equals(latest.getExitOrderId())
                            || latest.getStatus() != TriggeredTradeStatus.EXIT_ORDER_PLACED) {
                        stopExitOrderChase(tradeId);
                        return;
                    }

                    if (intradayExitChaseExpired(latest, state.startedAt)) {
                        reportExitIncomplete(latest, "Exit chase deadline reached; broker fill is not confirmed.");
                        stopExitOrderChase(tradeId);
                        return;
                    }
                    JSONObject response=fetchOrderHistory(latest,ctx,exitOrderId);
                    if(response!=null && response.optBoolean("requiresExitReconciliation",false)) {
                        reportExitIncomplete(latest,"Partial inactive exit requires broker-position reconciliation; no repricing or replacement sent.");
                        stopExitOrderChase(tradeId);return;
                    }
                    TradeStatus status = evaluateOrderFinalStatus(latest,response);
                    if (isOrderFilled(status)) {
                        if(exitControls!=null)exitControls.complete(tradeId,exitOrderId);
                        stopExitOrderChase(tradeId);
                        return;
                    }
                    if (TradeStatus.REJECTED.equals(status)) {
                        reportExitIncomplete(latest, "Broker exit order is " + status + "; confirm remaining position before resetting.");
                        log.warn("🧵 Exit chase stopping for trade {} — order inactive: {}", tradeId, status);
                        stopExitOrderChase(tradeId);
                        return;
                    }

                    if (status == TradeStatus.NO_RECORDS) {
                        return; // Retry status until the deadline; never forget an unknown broker order.
                    }
                    ExitChaseState chaseState = exitChaseStates.get(tradeId);
                    if (chaseState == null) return;
                    Double candidatePrice = determineExitChasePrice(latest, chaseState);
                    if (candidatePrice == null || candidatePrice <= 0) {
                        return;
                    }

                    if (chaseState.lastPrice != null && Math.abs(chaseState.lastPrice - candidatePrice) < 0.01) {
                        return;
                    }

                    if (intradayExitChaseExpired(latest, state.startedAt)) {
                        reportExitIncomplete(latest, "Exit deadline reached while refreshing the broker quote.");
                        stopExitOrderChase(tradeId);
                        return;
                    }
                    String chaseReason = ("INTRADAY_CLOSE".equals(latest.getExitReason()) || isStopExit(latest))
                            ? latest.getExitReason() : "EXIT_CHASE";
                    ModifyExitOrderResult modifyResult = modifyExistingExitOrder(latest, candidatePrice, chaseReason, TriggeredTradeStatus.EXIT_ORDER_PLACED);
                    if (modifyResult.isSuccess()) {
                        chaseState.lastPrice = candidatePrice;
                        log.info("🧵 Exit chase adjusting trade {} order {} to {}", tradeId, exitOrderId, formatPrice(candidatePrice));
                    } else {
                        log.warn("⚠️ Exit chase modify failed for trade {}: {}", tradeId, modifyResult.getMessage());
                        if ("INTRADAY_CLOSE".equals(latest.getExitReason())) {
                            reportExitIncomplete(latest, "Broker did not accept exit repricing.");
                        }
                        // SL orders are reconciled again on the next tick. A failed
                        // modification does not establish that the sell is inactive.
                        if (!isStopExit(latest)) stopExitOrderChase(tradeId);
                    }
                } catch (Exception e) {
                    log.warn("⚠️ Exit chase iteration failed for trade {}: {}", tradeId, e.getMessage());
                }
            }
        };

        ScheduledFuture<?> future = exitChaseScheduler.scheduleWithFixedDelay(task, 0L, delayMillis, TimeUnit.MILLISECONDS);
        exitChaseFutures.put(tradeId, future);
        log.info("🧵 Exit chase started for trade {} order {}", tradeId, exitOrderId);
    }

    public boolean isExitOrderChaseActive(Long tradeId) {
        return tradeId!=null && exitChaseStates.containsKey(tradeId);
    }

    public void stopExitOrderChase(Long tradeId) {
        if (tradeId == null) {
            return;
        }
        ScheduledFuture<?> future = exitChaseFutures.remove(tradeId);
        if (future != null) {
            future.cancel(false);
            log.info("🧵 Exit chase completed for trade {}", tradeId);
        }
        exitChaseStates.remove(tradeId);
    }

    /**
     * Resets a delivery trade only after its broker exit order has been
     * confirmed cancelled/rejected. A missing/unknown broker response is not
     * treated as expired, because forgetting an active sell order would leave
     * an unmanaged broker-side order for the following session.
     */
    public EndOfDayExitResetResult resetNonIntradayExitOrderIfInactive(Long tradeId) {
        if (tradeId == null) {
            return EndOfDayExitResetResult.SKIPPED_NOT_ELIGIBLE;
        }

        TriggeredTradeSetupEntity trade = triggeredTradeRepo.findById(tradeId).orElse(null);
        if (trade == null || AppNgTrading.managedBrokerLimit(trade)
                || Boolean.TRUE.equals(trade.getIntraday())
                || !isResettableNonIntradayExitStatus(trade.getStatus())) {
            return EndOfDayExitResetResult.SKIPPED_NOT_ELIGIBLE;
        }

        String exitOrderId = trade.getExitOrderId();
        if (exitOrderId == null || exitOrderId.isBlank()) {
            if(trade.getStatus()==TriggeredTradeStatus.EXIT_FAILED) {
                BrokerContext context=resolveBrokerContext(trade.getBrokerCredentialsId(),trade.getAppUserId());
                if(context==null)return EndOfDayExitResetResult.SKIPPED_BROKER_UNAVAILABLE;
                var service=brokerServiceFactory.getService(context.getBrokerName());
                if(!(service instanceof RefusedExitRecovery recovery) || !recovery.hasDefinitivelyRefusedExit(trade,context))
                    return EndOfDayExitResetResult.SKIPPED_BROKER_UNAVAILABLE;
            }
            return resetInactiveNonIntradayExitState(trade);
        }

        // Calendar expiry cannot establish that an order had no late/partial fills.
        // Retain the broker order until its authoritative outcome is known.
        BrokerContext context = resolveBrokerContext(trade.getBrokerCredentialsId(), trade.getAppUserId());
        if (context == null || context.getBrokerName() == null) {
            log.warn("EOD_EXIT_RESET_SKIPPED | trade={} | orderId={} | reason=BROKER_CONTEXT_UNAVAILABLE",
                    tradeId, exitOrderId);
            return EndOfDayExitResetResult.SKIPPED_BROKER_UNAVAILABLE;
        }

        JSONObject response=fetchOrderHistory(trade,context,exitOrderId);
        TradeStatus brokerStatus = evaluateOrderFinalStatus(trade,response);
        if (brokerStatus == TradeStatus.REJECTED && confirmsInactiveZeroFill(response,trade.getQuantity())) {
            EndOfDayExitResetResult reset=resetInactiveNonIntradayExitState(trade);
            if(reset==EndOfDayExitResetResult.RESET && exitSubmissions!=null)
                exitSubmissions.inactive(trade.getId(),trade.getBrokerCredentialsId(),exitOrderId);
            return reset;
        }

        log.info("EOD_EXIT_RESET_SKIPPED | trade={} | orderId={} | brokerStatus={}",
                tradeId, exitOrderId, brokerStatus);
        return brokerStatus == TradeStatus.FULLY_EXECUTED
                ? EndOfDayExitResetResult.SKIPPED_FILLED
                : EndOfDayExitResetResult.SKIPPED_BROKER_UNAVAILABLE;
    }

    public boolean cancelAppNgBrokerLimit(long tradeId, String orderId) throws SharekhanAPIException, IOException {
        var trade = triggeredTradeRepo.findById(tradeId).orElse(null);
        if (trade == null || trade.getStatus() != TriggeredTradeStatus.EXIT_ORDER_PLACED
                || !AppNgTrading.brokerLimit(trade) || !AppNgTrading.CANCEL_SUBMITTED.equals(trade.getReason())
                || !Objects.equals(orderId, trade.getExitOrderId()) || trade.getBrokerCredentialsId() == null)
            return false;
        var context = resolveBrokerContext(trade.getBrokerCredentialsId(), trade.getAppUserId());
        return context != null && Objects.equals(trade.getBrokerCredentialsId(), context.getBrokerCredentialsId())
                && brokerServiceFactory.getService(context.getBrokerName()) instanceof SharekhanBrokerService sharekhan
                && sharekhan.cancelAppNgLimit(appNgLimitOrder(trade), context, orderId);
    }

    private TriggeredTradeSetupEntity appNgLimitOrder(TriggeredTradeSetupEntity trade) {
        return appNgLimitGroup == null ? trade : appNgLimitGroup.orderTrade(trade);
    }

    public boolean expireAppNgLimitGroup(TriggeredTradeSetupEntity trade) {
        return appNgLimitGroup != null && AppNgTrading.brokerLimit(trade) && appNgLimitGroup.expireUnsent(trade);
    }

    boolean releaseInactiveAppNgBrokerLimit(TriggeredTradeSetupEntity trade, String orderId) {
        // Release the old submission generation before allowing any new exit for this leg.
        exitSubmissions.inactive(trade.getId(), trade.getBrokerCredentialsId(), orderId);
        return triggeredTradeRepo.releaseInactiveAppNgLimit(trade.getId(), orderId) == 1;
    }

    private boolean confirmsInactiveZeroFill(JSONObject response,Long expected) {
        if(response==null || expected==null || response.optBoolean("requiresExitReconciliation",false))return false;
        JSONArray rows=response.optJSONArray("data");
        if(rows==null || rows.isEmpty())return false;
        boolean inactive=false;
        for(int i=0;i<rows.length();i++) {
            JSONObject row=rows.optJSONObject(i);if(row==null)return false;
            Long filled=firstLongJsonValue(row,"filled_quantity","filledQty","execQty","executedQuantity");
            Long quantity=firstLongJsonValue(row,"quantity","orderQty");
            Long remaining=firstLongJsonValue(row,"pending_quantity","pendingQty","openQty","remainingQuantity");
            if(filled==null || filled!=0 || quantity==null || !quantity.equals(expected) || remaining==null || !remaining.equals(expected))return false;
            String status=firstNonBlankJsonString(row,"orderStatus","status").toUpperCase(Locale.ROOT);
            if(status.contains("CANCEL") || status.contains("REJECT") || status.contains("EXPIRE"))inactive=true;
        }
        return inactive;
    }

    private EndOfDayExitResetResult resetInactiveNonIntradayExitState(TriggeredTradeSetupEntity trade) {
        int updated = triggeredTradeRepo.resetInactiveNonIntradayExitState(
                trade.getId(),
                List.of(
                        TriggeredTradeStatus.EXECUTED.name(),
                        TriggeredTradeStatus.EXIT_TRIGGERED.name(),
                        TriggeredTradeStatus.EXIT_ORDER_PLACED.name(),
                        TriggeredTradeStatus.TARGET_ORDER_PLACED.name(),
                        TriggeredTradeStatus.EXIT_FAILED.name()));
        if (updated == 0) {
            return EndOfDayExitResetResult.SKIPPED_NOT_ELIGIBLE;
        }
        stopExitOrderChase(trade.getId());
        log.info("EOD_EXIT_RESET | trade={} | symbol={} | priorStatus={} | orderId={}",
                trade.getId(), trade.getSymbol(), trade.getStatus(), trade.getExitOrderId());
        return EndOfDayExitResetResult.RESET;
    }

    private boolean isResettableNonIntradayExitStatus(TriggeredTradeStatus status) {
        return status == TriggeredTradeStatus.EXECUTED
                || status == TriggeredTradeStatus.EXIT_TRIGGERED
                || status == TriggeredTradeStatus.EXIT_ORDER_PLACED
                || status == TriggeredTradeStatus.TARGET_ORDER_PLACED
                || status == TriggeredTradeStatus.EXIT_FAILED;
    }

    private Double determineExitChasePrice(TriggeredTradeSetupEntity trade, ExitChaseState state) {
        if (trade == null) {
            return null;
        }

        // Refresh the F&O book immediately before repricing a pending exit order.
        // fetchShoonyaOptionQuote updates the LTP and bid/ask caches used below.
        if (trade.getScripCode() != null) {
            ScriptMasterEntity script = scriptMasterRepository.findByScripCode(trade.getScripCode());
            if (isFnoOption(script)) {
                fetchShoonyaOptionQuote(script, "determineExitChasePrice");
            }
        }

        // Repricing requires a fresh executable book for every exit intent, not an SL or LTP fallback.
        return quoteCacheService.getSnapshot(trade.getScripCode())
                .filter(q->q.hasBook() && q.getBestBid()<=q.getBestAsk())
                .filter(q->!quoteCacheService.isBookStale(q,DEFAULT_QUOTE_STALENESS))
                .map(q->{
                    double bid=TradeSide.isShort(trade) ? q.getBestAsk() : q.getBestBid();
                    if("TARGET_HIT".equals(trade.getExitReason()) && !isSpotTarget(trade)) {
                        Double target=pickTargetPrice(trade);
                        if(target!=null)bid=TradeSide.isShort(trade) ? Math.min(bid,target) : Math.max(bid,target);
                    }
                    return sanitizeExitPriceCandidate(trade,bid,"EXIT_CHASE_FRESH_BID");
                }).orElse(null);
    }

    private double applySpotTargetExitFloor(TriggeredTradeSetupEntity trade, double candidatePrice, String exitReason) {
        if (org.com.sharekhan.appng.AppNgTrading.owns(trade.getSource())
                && org.com.sharekhan.appng.AppNgTrading.LIMIT_EXIT.equals(trade.getExitReason())
                && trade.getAppNgLimitPrice() != null) return Math.max(candidatePrice, trade.getAppNgLimitPrice());
        if(org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.genericSource(trade.getSource()))return candidatePrice;
        if (trade.getExecutionSettings()!=null && Boolean.FALSE.equals(trade.getExecutionSettings().getRequireProfitableSpotTarget())) return candidatePrice;
        boolean targetExit = "TARGET_HIT".equalsIgnoreCase(exitReason)
                || ("EXIT_CHASE".equalsIgnoreCase(exitReason) && "TARGET_HIT".equalsIgnoreCase(trade.getExitReason()));
        if (!targetExit || !Boolean.TRUE.equals(trade.getUseSpotForTarget())) {
            return candidatePrice;
        }
        Double floor = TradeCostCalculator.minimumProfitableExitPrice(trade, 0.05d);
        if (floor == null || candidatePrice + 0.000001d >= floor) {
            return candidatePrice;
        }
        log.info("Keeping spot-target exit price for trade {} at net-profitable floor {} instead of {}",
                trade.getId(), floor, candidatePrice);
        return floor;
    }

    private double resolveEntryAttemptPrice(TriggeredTradeSetupEntity trigger,
                                            EntryDiagnostics diagnostics,
                                            int attemptIndex,
                                            double fallbackLtp,
                                            boolean manualChase) {
        // Averaging admits an executable ask against a fixed basket budget. Generic
        // midpoint probing cannot fill the Simulator and must not widen that budget.
        if (org.com.sharekhan.strategy.mcx.NaturalGasAveragingStrategy.SOURCE.equalsIgnoreCase(trigger.getSource())) {
            var q = quoteCacheService.getSnapshot(trigger.getScripCode()).orElse(null);
            var now = Instant.now();
            if (TradeSide.isShort(trigger) || trigger.getEntryPrice()==null || !Double.isFinite(trigger.getEntryPrice())
                    || trigger.getEntryPrice()<=0 || q==null || !q.hasBook() || !q.isCoherentBook()
                    || !Double.isFinite(q.getBestBid()) || !Double.isFinite(q.getBestAsk()) || q.getBestBid()<=0
                    || q.getBestBid()>q.getBestAsk() || q.getLastBookAt()==null || q.getLastBookAt().isAfter(now)
                    || q.getLastBookAt().isBefore(now.minusSeconds(5)) || !"SHAREKHAN_WS".equals(q.getBookSource())
                    || !("scrip:"+trigger.getScripCode()).equals(q.getBookProviderIdentity())
                    || (q.getBestAsk()-q.getBestBid())/q.getBestAsk()>.02)
                throw new EntryNotReadyException("Averaging waiting for a fresh executable option ask within spread limits; no order submitted");
            double price = java.math.BigDecimal.valueOf(q.getBestAsk()).divide(java.math.BigDecimal.valueOf(.05),0,java.math.RoundingMode.CEILING)
                    .multiply(java.math.BigDecimal.valueOf(.05)).doubleValue();
            if (price>trigger.getEntryPrice()+.0000001)
                throw new EntryNotReadyException("Averaging ask exceeds its originally admitted basket budget; no order submitted");
            return price;
        }
        if (org.com.sharekhan.strategy.FnoBtstRules.SOURCE.equalsIgnoreCase(trigger.getSource())) {
            var book = batmanBooks.book(trigger.getScripCode(), trigger.getExchange(), true, trigger.getQuantity());
            if (!org.com.sharekhan.strategy.batman.BatmanBooks.valid(book, Instant.now())
                    || book.getBestAsk() > trigger.getEntryPrice() + 1e-7)
                throw new EntryNotReadyException("BTST requires a fresh ask at or below the entry limit");
            return alignEntryPrice(trigger, book.getBestAsk(), java.math.RoundingMode.DOWN);
        }
        if(marketableEntry(trigger)) {
            if(!hasFreshEntryBook(diagnostics))throw new EntryNotReadyException("Marketable entry requires a fresh executable book");
            return TradeSide.isShort(trigger) ? entryPriceFloor(trigger,fallbackLtp) : entryPriceCeiling(trigger,fallbackLtp);
        }
        Double bid = diagnostics.bestBid();
        Double ask = diagnostics.bestAsk();
        Double mid = diagnostics.recommendedLimit();

        double rawPrice;

        if (bid == null || ask == null || mid == null) {
            rawPrice = fallbackLtp;
        } else {
            double spread = Math.max(0d, ask - bid);
            int fractionIndex = Math.min(Math.max(attemptIndex, 0), ENTRY_SPREAD_FRACTIONS.length - 1);
            rawPrice = mid + TradeSide.sign(trigger) * spread * ENTRY_SPREAD_FRACTIONS[fractionIndex];
            if (fractionIndex == ENTRY_SPREAD_FRACTIONS.length - 1) {
                double tickSize = entryTickSize(trigger);
                rawPrice = TradeSide.isShort(trigger) ? bid - tickSize : ask + tickSize;
            } else {
                rawPrice = TradeSide.isShort(trigger) ? Math.max(bid, rawPrice) : Math.min(ask, rawPrice);
            }
        }

        if (!manualChase && fallbackLtp > 0d) {
            rawPrice = TradeSide.isShort(trigger) ? Math.max(rawPrice, entryPriceFloor(trigger, fallbackLtp))
                    : Math.min(rawPrice, entryPriceCeiling(trigger, fallbackLtp));
        }

        if(org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(trigger.getSource()) && !marketableEntry(trigger))rawPrice=Math.min(rawPrice,trigger.getEntryPrice());
        return alignEntryPrice(trigger, rawPrice, java.math.RoundingMode.HALF_UP);
    }

    private double alignEntryPrice(TriggeredTradeSetupEntity trade, double price, java.math.RoundingMode rounding) {
        var tick = java.math.BigDecimal.valueOf(entryTickSize(trade));
        // Ignore sub-paise binary arithmetic noise before aligning to the instrument grid.
        return java.math.BigDecimal.valueOf(price).setScale(10, java.math.RoundingMode.HALF_UP)
                .divide(tick, 0, rounding).multiply(tick).doubleValue();
    }

    private double entryTickSize(TriggeredTradeSetupEntity trade) {
        ScriptMasterEntity script = trade != null && trade.getScripCode() != null && scriptMasterRepository != null
                ? scriptMasterRepository.findByScripCode(trade.getScripCode()) : null;
        if (script != null && trade.getExchange() != null && script.getExchange() != null
                && !trade.getExchange().equalsIgnoreCase(script.getExchange())) {
            throw new EntryNotReadyException("Entry instrument exchange does not match its tick metadata");
        }
        Double tick = script != null ? script.getTickSize() : null;
        if (tick != null && Double.isFinite(tick) && tick > 0d) return tick;
        // Preserve the existing grid for instruments whose master omits a published tick.
        return ENTRY_TICK_SIZE;
    }

    public void squareOffTrade(Long id) {
        squareOffTrade(id, null);
    }

    private boolean hasOptionType(String optionType) {
        return optionType != null && !optionType.trim().isEmpty();
    }

    private int resolveQuickDefaultLots(Long appUserId) {
        int configuredLots = readIntConfig(appUserId, "quick_trade_default_lots");
        if (configuredLots > 0) {
            return configuredLots;
        }
        configuredLots = readIntConfig(appUserId, "option_stock_lot_size");
        if (configuredLots > 0) {
            return configuredLots;
        }
        return 1;
    }

    private int readIntConfig(Long appUserId, String key) {
        try {
            String raw = userConfigService.getConfig(appUserId, key, null);
            if (raw != null && !raw.isBlank()) {
                int value = Integer.parseInt(raw.trim());
                if (value > 0) {
                    return value;
                }
            }
        } catch (Exception ignored) { }
        return -1;
    }

    private double resolvePercentageConfig(Long appUserId, String key, double defaultValue) {
        try {
            String raw = userConfigService.getConfig(appUserId, key, null);
            if (raw != null && !raw.isBlank()) {
                double value = Double.parseDouble(raw.trim());
                if (value >= 0) {
                    return value;
                }
            }
        } catch (Exception ignored) { }
        return defaultValue;
    }

    private double roundPrice(double price) {
        return Math.round(price * 100.0d) / 100.0d;
    }

    private Integer resolveSpotScripCodeForOption(String instrumentName) {
        if (instrumentName == null || instrumentName.isBlank()) {
            return null;
        }
        String trimmed = instrumentName.trim();

        for (String candidate : SpotSymbolAliases.candidates(trimmed)) {
            Integer spot = resolveSpotScripFromExchange(candidate, "NC");
            if (spot != null) {
                return spot;
            }
            spot = resolveSpotScripFromExchange(candidate, "BC");
            if (spot != null) {
                return spot;
            }
        }

        Integer futureSpot = resolveIndexFutureScripCode(trimmed);
        if (futureSpot != null) {
            return futureSpot;
        }

        log.warn("Could not resolve spot scrip code for instrument: {}", trimmed);
        return null;
    }

    private void subscribeToSpotFeed(ScriptMasterEntity spotScript) {
        if (spotScript == null || spotScript.getScripCode() == null) {
            return;
        }
        String spotKey = spotFeedKey(spotScript);
        if (isSharekhanIndexSpot(spotScript)) {
            webSocketSubscriptionService.subscribeToScripLtp(spotKey);
        } else {
            webSocketSubscriptionService.subscribeToScrip(spotKey);
        }
    }

    private String spotFeedKey(ScriptMasterEntity spotScript) {
        return spotScript.getExchange() + spotScript.getScripCode();
    }

    private boolean isSharekhanIndexSpot(ScriptMasterEntity spotScript) {
        Integer scripCode = spotScript.getScripCode();
        return "NC".equalsIgnoreCase(spotScript.getExchange())
                && (Integer.valueOf(20000).equals(scripCode) || Integer.valueOf(26009).equals(scripCode));
    }

    private Integer resolveSpotScripFromExchange(String instrumentName, String exchange) {
        try {
            Optional<ScriptMasterEntity> spotOpt =
                    scriptMasterRepository.findByExchangeAndTradingSymbolAndStrikePriceIsNullAndExpiryIsNull(exchange, instrumentName);
            return spotOpt.map(ScriptMasterEntity::getScripCode).orElse(null);
        } catch (Exception e) {
            log.warn("Error resolving spot scrip code for instrument {} on {}: {}", instrumentName, exchange, e.getMessage());
            return null;
        }
    }

    private Integer resolveIndexFutureScripCode(String instrumentName) {
        String normalized = instrumentName.trim().toUpperCase(Locale.ROOT);
        String exchange = INDEX_FUTURE_EXCHANGES.get(normalized);
        if (exchange == null) {
            return null;
        }

        List<ScriptMasterEntity> futures =
                scriptMasterRepository.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase(exchange, normalized);
        if (futures == null || futures.isEmpty()) {
            return null;
        }

        LocalDate today = LocalDate.now(MARKET_ZONE);
        ScriptMasterEntity best = null;
        LocalDate bestExpiry = null;

        for (ScriptMasterEntity future : futures) {
            if (future == null ||
                    future.getOptionType() == null ||
                    !future.getOptionType().equalsIgnoreCase("FUT")) {
                continue;
            }
            String instType = future.getInstrumentType();
            if (instType == null ||
                    !(instType.equalsIgnoreCase("FI") || instType.equalsIgnoreCase("FS"))) {
                continue;
            }

            LocalDate expiryDate = parseFutureExpiry(future.getExpiry());
            if (expiryDate == null) {
                continue;
            }

            if (best == null) {
                best = future;
                bestExpiry = expiryDate;
                continue;
            }

            boolean bestExpired = bestExpiry.isBefore(today);
            boolean currentExpired = expiryDate.isBefore(today);

            if (bestExpired && !currentExpired) {
                best = future;
                bestExpiry = expiryDate;
                continue;
            }

            if (bestExpired == currentExpired && expiryDate.isBefore(bestExpiry)) {
                best = future;
                bestExpiry = expiryDate;
            }
        }

        return best != null ? best.getScripCode() : null;
    }

    private LocalDate parseFutureExpiry(String expiry) {
        if (expiry == null || expiry.isBlank()) {
            return null;
        }
        String trimmed = expiry.trim();
        for (DateTimeFormatter formatter : FUTURE_EXPIRY_FORMATS) {
            try {
                return LocalDate.parse(trimmed, formatter);
            } catch (DateTimeParseException ignored) {
            }
        }
        if (trimmed.length() >= 10) {
            try {
                return LocalDate.parse(trimmed.substring(0, 10), DateTimeFormatter.ISO_LOCAL_DATE);
            } catch (DateTimeParseException ignored) {
            }
        }
        log.debug("Unable to parse future expiry '{}' for instrument", expiry);
        return null;
    }

    private OrderPlacementResult placeExitOrderAndPersist(TriggeredTradeSetupEntity persisted,
                                                          double exitPrice,
                                                          String exitReason,
                                                          TriggeredTradeStatus placedStatus) {
        String lockKey = buildExitLockKey(persisted);
        try {
            return orderPlacementGuard.withLock(lockKey, ORDER_LOCK_TIMEOUT,
                    () -> placeExitOrderAndPersistWithoutLock(persisted, exitPrice, exitReason, placedStatus));
        } catch (OrderPlacementGuard.LockAcquisitionException e) {
            log.warn("⚠️ Duplicate exit placement prevented for trade {} (exitOrderId={}): {}",
                    persisted != null ? persisted.getId() : null,
                    persisted != null ? persisted.getExitOrderId() : "N/A",
                    e.getMessage());
            return OrderPlacementResult.builder()
                    .success(false)
                    .status("Rejected")
                    .rejectionReason("Another exit placement is in progress")
                    .build();
        }
    }

    private OrderPlacementResult placeExitOrderAndPersistWithoutLock(TriggeredTradeSetupEntity persisted,
                                                                     double exitPrice,
                                                                     String exitReason,
                                                                     TriggeredTradeStatus placedStatus) {
        // Re-read inside the placement lock: another caller may have placed an
        // exit since this caller loaded/claimed the trade.
        TriggeredTradeSetupEntity latest = triggeredTradeRepo.findById(persisted.getId()).orElse(persisted);
        if (org.com.sharekhan.coveredcall.CoveredCallCloseSession.REASON.equals(latest.getExitReason()))
            return OrderPlacementResult.builder().success(false).rejectionReason("Combined exit owns this leg; no additional order submitted").build();
        if (latest.getExitOrderId() != null && !latest.getExitOrderId().isBlank()) {
            return OrderPlacementResult.builder().success(false).status("Rejected")
                    .rejectionReason("Existing exit order must be reconciled before placing another sell")
                    .build();
        }
        if(!List.of(TriggeredTradeStatus.EXECUTED,TriggeredTradeStatus.EXIT_TRIGGERED,
                TriggeredTradeStatus.EXIT_ORDER_PLACED,TriggeredTradeStatus.TARGET_ORDER_PLACED).contains(latest.getStatus()))
            return OrderPlacementResult.builder().success(false).status("Rejected").rejectionReason("Trade no longer eligible for an exit").build();
        persisted=latest;
        BrokerContext exitCtx = resolveBrokerContext(persisted.getBrokerCredentialsId(), persisted.getAppUserId());
        if (exitCtx == null || exitCtx.getBrokerName() == null) {
            throw new IllegalStateException("No active broker configured for this user (exit)");
        }

        BrokerService brokerService = brokerServiceFactory.getService(exitCtx.getBrokerName());
        if (brokerService == null) {
            throw new IllegalStateException("No broker service found for: " + exitCtx.getBrokerName());
        }
        if (org.com.sharekhan.appng.AppNgTrading.owns(persisted.getSource())
                && (!AppNgTrading.supports(brokerService, persisted.getSource()) || persisted.getBrokerCredentialsId() == null
                || !Objects.equals(persisted.getBrokerCredentialsId(), exitCtx.getBrokerCredentialsId()))) {
            throw new IllegalStateException("App exit requires the original broker credential");
        }
        // Keep subsequent polling pinned to the broker that accepted this exit.
        persisted.setBrokerCredentialsId(exitCtx.getBrokerCredentialsId());

        boolean brokerLimit = AppNgTrading.brokerLimit(persisted) && AppNgTrading.BROKER_LIMIT_EXIT.equals(exitReason);
        if (brokerLimit && (!(brokerService instanceof SharekhanBrokerService)
                || !Objects.equals(persisted.getAppNgLimitPrice(), exitPrice))) {
            throw new IllegalStateException("The Sharekhan exit must use the original account and requested limit.");
        }
        exitPrice = applySpotTargetExitFloor(persisted, exitPrice, exitReason);
        Double safeExitPrice = brokerLimit ? Double.valueOf(exitPrice)
                : sanitizeExitPriceCandidate(persisted, exitPrice, "EXIT_PLACE");
        if (safeExitPrice == null) {
            return OrderPlacementResult.builder()
                    .success(false)
                    .status("Rejected")
                    .rejectionReason("Implausible exit price for instrument")
                    .attemptedPrice(exitPrice)
                    .build();
        }

        var brokerOrder = brokerLimit ? appNgLimitOrder(persisted) : persisted;
        TradeEventLogger.logOrderAttempt("EXIT", brokerOrder, 1, "PLACE", safeExitPrice, persisted.getExitOrderId());
        OrderPlacementResult result = brokerService.placeExitOrder(brokerOrder, exitCtx, safeExitPrice);
        if (result == null) {
            result = OrderPlacementResult.builder()
                    .success(false)
                    .status("Rejected")
                    .rejectionReason("Broker returned no exit placement result")
                    .attemptedPrice(safeExitPrice)
                    .build();
        } else if (result.getAttemptedPrice() == null) {
            result.setAttemptedPrice(safeExitPrice);
        }
        if (!result.isSuccess()) {
            TradeEventLogger.logOrderRejected("EXIT", persisted, result.getRejectionReason(), safeExitPrice, result.getAttemptedPrice());
            return result;
        }

        TradeEventLogger.logOrderAccepted("EXIT", brokerOrder, result, safeExitPrice);

        // Persist exitOrderId using a native update first to avoid concurrency issues
        java.time.LocalDateTime placedAt = java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata"));
        triggeredTradeRepo.setExitOrderId(persisted.getId(), result.getOrderId(), placedAt);

        // Evict caches and clear persistence context so subsequent reads see the native update
        try {
            if (entityManager != null && entityManager.getEntityManagerFactory() != null) {
                entityManager.getEntityManagerFactory().getCache().evict(TriggeredTradeSetupEntity.class, persisted.getId());
                entityManager.clear();
            }
        } catch (Exception ex) {
            log.debug("Failed to evict/clear JPA caches for trade {}: {}", persisted.getId(), ex.getMessage());
        }

        try {
            persisted.setExitOrderId(result.getOrderId());
            persisted.setStatus(placedStatus);
            persisted.setExitReason(exitReason);
            persisted.setExitOrderPlacedAt(placedAt);
            triggeredTradeRepo.save(persisted);
            if(exitControls!=null && result.getRejectionReason()==null)exitControls.accepted(persisted);
        } catch (Exception e) {
            log.debug("Failed to persist exitOrderId/status {} for trade {}: {}", placedStatus, persisted.getId(), e.getMessage());
        }

        if (!"Fully Executed".equalsIgnoreCase(result.getStatus())
                && TriggeredTradeStatus.EXIT_ORDER_PLACED.equals(placedStatus)) {
            scheduleExitOrderChase(persisted);
        }

        // Grouped orders wait for exact broker history before allocating the shared fill.
        if (brokerOrder == persisted && "Fully Executed".equalsIgnoreCase(result.getStatus())
                && result.getExecutedPrice() != null) {
            try {
                double exitPriceVal = result.getExecutedPrice();
                Double pnlVal = result.getPnl();

                Double entryPriceForPnl = resolveEntryPriceForPnl(persisted);
                if (pnlVal == null && entryPriceForPnl != null && persisted.getQuantity() != null) {
                    pnlVal = java.math.BigDecimal.valueOf(exitPriceVal)
                            .subtract(java.math.BigDecimal.valueOf(entryPriceForPnl)).multiply(java.math.BigDecimal.valueOf(TradeSide.sign(persisted)))
                            .multiply(java.math.BigDecimal.valueOf(persisted.getQuantity()))
                            .setScale(2, java.math.RoundingMode.HALF_UP)
                            .doubleValue();
                }

                persisted.setExitPrice(exitPriceVal);
                persisted.setPnl(pnlVal);
                TradeCostCalculator.TradeCharges charges = TradeCostCalculator.calculateCharges(persisted);
                int updated = triggeredTradeRepo.markExitedWithPNL(persisted.getId(),
                        TriggeredTradeStatus.EXITED_SUCCESS,
                        exitPriceVal,
                        java.time.LocalDateTime.now(),
                        pnlVal,
                        charges != null ? charges.totalTradeCost() : null,
                        charges != null ? charges.effectivePnl() : null);
                if (updated == 1) {
                    TradeEventLogger.logOrderExecuted("EXIT", persisted, exitPriceVal, result.getStatus());
                    notifyAppNgPositionChanged(persisted);
                    sendImmediateExitExecutedNotification(persisted);
                    brokerFundsMayBeReleased(persisted);
                    advanceStagedTargetStopsAfterTargetExit(persisted);
                    rearmGapFillRequestAfterImmediateExit(persisted);
                    try {
                        if (entityManager != null && entityManager.getEntityManagerFactory() != null) {
                            entityManager.getEntityManagerFactory().getCache().evict(TriggeredTradeSetupEntity.class, persisted.getId());
                            entityManager.clear();
                        }
                    } catch (Exception ignore) {
                        log.debug("Failed to evict/clear JPA cache after markExited for {}: {}", persisted.getId(), ignore.getMessage());
                    }
                    try {
                        releaseOptionFeedIfUnused(persisted.getExchange(), persisted.getScripCode());
                    } catch (Exception ignored) {
                        log.debug("Failed to unsubscribe from scrip after immediate exit for {}: {}", persisted.getId(), ignored.getMessage());
                    }
                    return result;
                }
            } catch (Exception ex) {
                log.debug("Failed to process immediate exit response for trade {}: {}", persisted.getId(), ex.getMessage());
            }
        }

        // Otherwise start order status polling so we know when this exit order completes
        try {
            final Long persistedIdForPoll = persisted.getId();
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            TriggeredTradeSetupEntity toMonitor = triggeredTradeRepo.findById(persistedIdForPoll).orElse(null);
                            if (toMonitor != null) {
                                eventPublisher.publishEvent(new OrderPlacedEvent(toMonitor));
                            } else {
                                log.warn("AfterCommit: trade {} not found to start polling", persistedIdForPoll);
                            }
                        } catch (Exception e) {
                            log.warn("Failed to start order status polling (afterCommit) for trade {}: {}", persistedIdForPoll, e.getMessage());
                        }
                    }
                });
            } else {
                eventPublisher.publishEvent(new OrderPlacedEvent(persisted));
            }
        } catch (Exception e) {
            log.warn("Failed to schedule order status polling for trade {}: {}", persisted.getId(), e.getMessage());
        }

        return result;
    }

    private void rearmGapFillRequestAfterImmediateExit(TriggeredTradeSetupEntity exitedTrade) {
        if (exitedTrade == null || !"GAP_FILL_STOP".equals(exitedTrade.getExitReason())
                || exitedTrade.getTriggerRequestId() == null) {
            return;
        }
        if (org.com.sharekhan.strategy.mcx.NaturalGasSession.owns(exitedTrade.getSource())) return;
        if ("atr-pdh-pdl-strategy".equalsIgnoreCase(exitedTrade.getSource())) {
            log.info("ATR prior-day request {} will not be rearmed after exit; one entry per symbol is enforced",
                    exitedTrade.getTriggerRequestId());
            return;
        }
        int completedReentries = exitedTrade.getGapReentryCount() != null
                ? exitedTrade.getGapReentryCount()
                : 0;
        if (completedReentries >= 1) {
            return;
        }
        int rearmed = triggerTradeRequestRepository.rearmGapFillOnce(exitedTrade.getTriggerRequestId());
        if (rearmed == 1) {
            log.info("Rearmed immediately-exited gap-fill request {} for one retrigger",
                    exitedTrade.getTriggerRequestId());
        }
    }

    /**
     * Option feeds are shared by every user and every staged target leg.  Release a
     * feed only after persistence confirms that neither a live trade nor a pending
     * entry request still needs that exact exchange/scrip combination.
     */
    public void releaseOptionFeedIfUnused(String exchange, Integer scripCode) {
        if (exchange == null || exchange.isBlank() || scripCode == null) {
            return;
        }
        String normalizedExchange = exchange.trim();
        long activeTrades = triggeredTradeRepo.countByExchangeAndScripCodeAndStatusIn(
                normalizedExchange, scripCode, OPTION_FEED_ACTIVE_TRADE_STATUSES);
        long pendingRequests = triggerTradeRequestRepo.countByExchangeAndScripCodeAndStatusIn(
                normalizedExchange, scripCode, OPTION_FEED_ACTIVE_REQUEST_STATUSES);
        if (activeTrades > 0 || pendingRequests > 0) {
            log.info("Keeping option feed {}{}: activeTrades={} pendingRequests={}",
                    normalizedExchange, scripCode, activeTrades, pendingRequests);
            return;
        }
        webSocketSubscriptionService.unsubscribeFromScrip(normalizedExchange + scripCode);
    }

    public boolean hasUsableTradedEntryPrice(TriggerTradeRequestEntity request, double tradedLtp) {
        if (request == null) {
            return true;
        }
        if (!Double.isFinite(tradedLtp) || tradedLtp<=0) return false;
        boolean spotEntry = spotFlag(request.getUseSpotForEntry(), request.getUseSpotPrice());
        if (!spotEntry && hasOptionType(request.getOptionType()))
            return !implausibleOptionPremium(request.getEntryPrice(), tradedLtp);
        return !looksLikeSpotPriceForSpotBasedOptionTrade(request.getEntryPrice(), tradedLtp, spotEntry);
    }

    private Double resolveEntryPriceForPnl(TriggeredTradeSetupEntity trade) {
        if (trade == null) {
            return null;
        }
        if (trade.getActualEntryPrice() != null) {
            return trade.getActualEntryPrice();
        }
        if (usesSpotEntryReference(trade)) {
            log.warn("Cannot compute PnL for spot-referenced trade {} because actualEntryPrice is missing. entryPrice={} is a reference price, not the traded instrument fill.",
                    trade.getId(), trade.getEntryPrice());
            return null;
        }
        return trade.getEntryPrice();
    }

    public boolean hasUsableTradedExitPrice(TriggeredTradeSetupEntity trade, double exitPrice) {
        if (trade == null) {
            return true;
        }

        if (isImplausibleOptionPriceCandidate(trade, exitPrice)) {
            return false;
        }

        if (trade.getEntryPrice() == null) {
            return true;
        }

        if (!usesSpotEntryReference(trade)) {
            return true;
        }

        boolean exitLooksSpot = looksLikeSpotPriceForSpotBasedOptionTrade(trade.getEntryPrice(), exitPrice, true);
        boolean entryLooksSpotWhileExitLooksOption = trade.getActualEntryPrice() != null
                && looksLikeSpotPriceForSpotBasedOptionTrade(trade.getEntryPrice(), trade.getActualEntryPrice(), true)
                && !exitLooksSpot;
        return !exitLooksSpot && !entryLooksSpotWhileExitLooksOption;
    }

    private Double sanitizeExitPriceCandidate(TriggeredTradeSetupEntity trade, Double candidatePrice, String reason) {
        if (candidatePrice == null || !Double.isFinite(candidatePrice) || candidatePrice <= 0d) {
            return null;
        }
        double rounded = normalisePriceToTick(candidatePrice);
        if (isImplausibleOptionPriceCandidate(trade, rounded)) {
            log.warn("Ignoring implausible option exit price {} for trade {} (reason={}) entry={} actualEntry={}",
                    rounded,
                    trade != null ? trade.getId() : null,
                    reason,
                    trade != null ? formatPrice(trade.getEntryPrice()) : "NA",
                    trade != null ? formatPrice(trade.getActualEntryPrice()) : "NA");
            return null;
        }
        return rounded;
    }

    private double normalisePriceToTick(double price) {
        double scaled = Math.round(price / ENTRY_TICK_SIZE) * ENTRY_TICK_SIZE;
        return Math.round(scaled * 100.0d) / 100.0d;
    }

    private boolean isImplausibleOptionPriceCandidate(TriggeredTradeSetupEntity trade, double candidatePrice) {
        if (trade == null || !hasOptionType(trade.getOptionType()) || candidatePrice <= 0d) {
            return false;
        }

        Double entryReference = trade.getActualEntryPrice() != null ? trade.getActualEntryPrice() : trade.getEntryPrice();
        return implausibleOptionPremium(entryReference, candidatePrice);
    }

    private boolean implausibleOptionPremium(Double entryReference, double candidatePrice) {
        if (!Double.isFinite(candidatePrice) || candidatePrice<=0 || candidatePrice>10000d) return true;
        if (entryReference==null || !Double.isFinite(entryReference) || entryReference<=0) return false;
        double ratio=candidatePrice/entryReference;
        return ratio>20d || ratio<0.02d;
    }

    private boolean looksLikeSpotPriceForSpotBasedOptionTrade(Double spotReferencePrice,
                                                              double tradedPrice,
                                                              boolean usesSpotReference) {
        if (!usesSpotReference || spotReferencePrice == null) {
            return false;
        }

        double spotPrice = spotReferencePrice;
        if (spotPrice <= 0 || tradedPrice <= 0) {
            return false;
        }

        return tradedPrice > 100d && Math.abs(tradedPrice - spotPrice) / spotPrice <= 0.20d;
    }


    public void notifyAppNgPositionChanged(TriggeredTradeSetupEntity trade) {
        if (trade != null && org.com.sharekhan.appng.AppNgTrading.owns(trade.getSource())) {
            eventPublisher.publishEvent(new org.com.sharekhan.appng.AppNgStream.PositionChanged());
        }
    }

    public void handleEntryOrderExecution(TriggeredTradeSetupEntity trade) {
        notifyAppNgPositionChanged(trade);
        syncLinkedEntryRequestStatus(trade, TriggeredTradeStatus.EXECUTED);
        refreshAtrLevelsAtConfirmedEntry(trade);
        try {
            if (createStagedTargetOrders(trade)) {
                return;
            }
            maybePlaceTargetOrder(trade);
        } catch (Exception e) {
            log.warn("Failed to place target order for trade {}: {}", trade != null ? trade.getId() : null, e.getMessage());
        }
    }

    /**
     * Keep the dashboard-facing request lifecycle aligned with the broker-confirmed
     * entry lifecycle. A request is intentionally put back into
     * PLACED_PENDING_CONFIRMATION while its broker order is open so it cannot be
     * triggered twice; once the linked trade reaches a terminal entry state, that
     * temporary status must not be left behind.
     */
    public void syncLinkedEntryRequestStatus(TriggeredTradeSetupEntity trade,
                                             TriggeredTradeStatus terminalEntryStatus) {
        if (trade == null || trade.getTriggerRequestId() == null
                || (terminalEntryStatus != TriggeredTradeStatus.EXECUTED
                && terminalEntryStatus != TriggeredTradeStatus.REJECTED)) {
            return;
        }

        Long requestId = trade.getTriggerRequestId();
        String reason = terminalEntryStatus == TriggeredTradeStatus.REJECTED ? trade.getReason() : null;
        String comment = terminalEntryStatus == TriggeredTradeStatus.REJECTED || org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(trade.getSource()) ? trade.getComment() : null;
        int updated = triggerTradeRequestRepo.claimIfStatusEqualsWithOutcome(
                requestId,
                TriggeredTradeStatus.ENTRY_SUBMITTING.name(),
                terminalEntryStatus.name(), reason, comment);
        if (updated == 0) {
            // Compatibility with entries created before ENTRY_SUBMITTING was
            // introduced. Do not overwrite a cancellation or later terminal state.
            updated = triggerTradeRequestRepo.claimIfStatusEqualsWithOutcome(
                requestId,
                TriggeredTradeStatus.TRIGGERED.name(),
                terminalEntryStatus.name(), reason, comment);
        }
        if (updated == 1) {
            log.info("Synchronized trigger request {} to {} after entry order confirmation for trade {}",
                    requestId, terminalEntryStatus, trade.getId());
        }
    }

    private String buildEntryFailureComment(TriggeredTradeSetupEntity trigger,
                                            OrderPlacementResult result,
                                            double referenceLtp) {
        StringBuilder comment = new StringBuilder("Entry placement failed before confirmation");
        if (trigger != null && trigger.getId() != null) {
            comment.append("; tradeId=").append(trigger.getId());
        }
        if (trigger != null && trigger.getTriggerRequestId() != null) {
            comment.append("; requestId=").append(trigger.getTriggerRequestId());
        }
        if (result != null && isUsableBrokerOrderId(result.getOrderId())) {
            comment.append("; orderId=").append(result.getOrderId());
        }
        if (result != null && result.getAttemptedPrice() != null) {
            comment.append("; attemptedPrice=").append(result.getAttemptedPrice());
        }
        comment.append("; referenceLtp=").append(referenceLtp);
        return comment.toString();
    }

    private void refreshAtrLevelsAtConfirmedEntry(TriggeredTradeSetupEntity trade) {
        if (stockAtrTradeService == null || trade == null || trade.getSpotScripCode() == null
                ||org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.genericSource(trade.getSource())) {
            return;
        }
        Double spotLtp = fetchLtpViaMStockFallback(trade.getSpotScripCode(), "ATR_ENTRY_LEVEL_REFRESH");
        if (spotLtp == null || !Double.isFinite(spotLtp) || spotLtp <= 0d) {
            log.warn("Keeping original ATR levels for trade {} because MStock spot LTP was unavailable at entry.", trade.getId());
            return;
        }
        if (stockAtrTradeService.refreshLevelsAtEntry(trade, spotLtp)) {
            triggeredTradeRepo.save(trade);
        }
    }

    /** Immediate fills bypass the status poller, so they must publish their own exit alert. */
    private void sendImmediateExitExecutedNotification(TriggeredTradeSetupEntity trade) {
        StringBuilder body = new StringBuilder("Instrument: ").append(trade.getSymbol());
        if (trade.getStrikePrice() != null) body.append(" ").append(trade.getStrikePrice());
        if (trade.getOptionType() != null) body.append(" ").append(trade.getOptionType());
        body.append("\nTradeId: ").append(trade.getId());
        body.append("\nOrderId: ").append(trade.getExitOrderId());
        body.append("\nStatus: ").append(TriggeredTradeStatus.EXITED_SUCCESS);
        Double entryPrice = resolveEntryPriceForPnl(trade);
        if (entryPrice != null) body.append("\nEntry: ").append(entryPrice);
        body.append("\nExit: ").append(trade.getExitPrice());
        if (trade.getPnl() != null) body.append("\nPnL: ").append(trade.getPnl());
        if (trade.getExitReason() != null) body.append("\nReason: ").append(trade.getExitReason());
        boolean profitableStockBazaariExit = "StockBazaari".equalsIgnoreCase(trade.getSource())
                && trade.getPnl() != null && trade.getPnl() > 0;
        String title = profitableStockBazaariExit ? "StockBazaari Profit Hit ✅" : "Trade Exited ✅";
        if (profitableStockBazaariExit) {
            body.append("\n\nDisable this source for the user before the next signal if you want to stop further StockBazaari trades.");
        }
        Long userId = trade.getAppUserId();
        Long tradeId = trade.getId();
        String message = body.toString();
        Runnable send = () -> {
            try {
                if (profitableStockBazaariExit) {
                    telegramNotificationService.sendTradeMessageForBroker(userId, trade.getBrokerCredentialsId(), title, message,
                            "disable-stockbazaari:" + userId);
                } else {
                    telegramNotificationService.sendTradeMessageForBroker(userId, trade.getBrokerCredentialsId(), title, message);
                }
            } catch (Exception failure) {
                log.warn("Failed sending Telegram notification for immediate exit on trade {}: {}",
                        tradeId, failure.getClass().getSimpleName());
            }
        };
        // Do not announce a completed exit if the surrounding transaction rolls back.
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { send.run(); }
            });
        } else {
            send.run();
        }
    }

    private void sendEntryExecutedNotification(TriggeredTradeSetupEntity trade) {
        if (trade == null) {
            return;
        }
        try {
            StringBuilder body = new StringBuilder();
            body.append("Instrument: ").append(trade.getSymbol());
            if (trade.getStrikePrice() != null) body.append(" ").append(trade.getStrikePrice());
            if (trade.getOptionType() != null) body.append(" ").append(trade.getOptionType());
            body.append("\nOrderId: ").append(trade.getOrderId());
            body.append("\nStatus: ").append(TriggeredTradeStatus.EXECUTED);
            if (trade.getEntryPrice() != null) body.append("\nEntry: ").append(trade.getEntryPrice());
            if (trade.getActualEntryPrice() != null) body.append("\nExecuted Price: ").append(trade.getActualEntryPrice());
            telegramNotificationService.sendTradeMessageForBroker(trade.getAppUserId(), trade.getBrokerCredentialsId(), "Order Executed ✅", body.toString());
        } catch (Exception e) {
            log.warn("Failed sending Telegram notification for immediate entry execution on trade {}: {}",
                    trade.getId(), e.getMessage());
        }
    }

    private void maybePlaceTargetOrder(TriggeredTradeSetupEntity trade) {
        if (trade == null || trade.getId() == null) {
            return;
        }

        // BIGTRADEPLUS is a Sharekhan BKT order: its book-profit and
        // child stop-loss legs were submitted with the entry.  Creating a
        // second local target sell would duplicate the broker-managed exit.
        if ("BIGTRADEPLUS".equalsIgnoreCase(trade.getBrokerProductType())) {
            log.info("Skipping local target order for BIGTRADEPLUS trade {} because Sharekhan manages its bracket exits",
                    trade.getId());
            return;
        }

        // Staged option-premium legs are the exception: each one has a single
        // target and must receive its broker target order immediately.
        if ((Boolean.TRUE.equals(trade.getTslEnabled()) && !isStagedTargetLeg(trade))
                || isSpotTarget(trade)) {
            return;
        }

        if (trade.getQuantity() == null || trade.getQuantity() <= 0) {
            return;
        }

        if (trade.getExitOrderId() != null) {
            return;
        }

        if (isSimulatorBroker(trade)) {
            log.debug("Skipping auto target order for simulator trade {}", trade.getId());
            return;
        }

        Double targetPrice = pickTargetPrice(trade);
        if (targetPrice == null || targetPrice <= 0) {
            return;
        }

        TriggeredTradeSetupEntity persisted = triggeredTradeRepo.findById(trade.getId()).orElse(null);
        if (persisted == null) {
            return;
        }

        if (persisted.getExitOrderId() != null) {
            log.debug("Exit order already exists for trade {}. Skipping auto target order.", persisted.getId());
            return;
        }

        // Ensure the status is still EXECUTED before attempting target placement
        if (!TriggeredTradeStatus.EXECUTED.equals(persisted.getStatus())) {
            return;
        }

        ExitDiagnostics exitDiagnostics = analyseExit(persisted, targetPrice, "TARGET_ORDER_AUTO");
        logExitDiagnostics(persisted, exitDiagnostics, targetPrice);

        Double resolvedTargetPrice = exitDiagnostics.recommendedLimit() != null
                ? exitDiagnostics.recommendedLimit()
                : targetPrice;

        OrderPlacementResult result = placeExitOrderAndPersist(persisted, resolvedTargetPrice, "TARGET_ORDER_AUTO", TriggeredTradeStatus.TARGET_ORDER_PLACED);

        if (result == null || !result.isSuccess()) {
            log.warn("Failed to auto-place target order for trade {}: {}", persisted.getId(),
                    result != null ? result.getRejectionReason() : "Unknown error");
            // Do not clear a sell placed by a concurrent caller.
            TriggeredTradeSetupEntity current = triggeredTradeRepo.findById(persisted.getId()).orElse(null);
            if (current != null && current.getExitOrderId() != null && !current.getExitOrderId().isBlank()) return;
            // Keep trade in EXECUTED state so monitoring logic can continue to manage exits
            try {
                persisted.setStatus(TriggeredTradeStatus.EXECUTED);
                persisted.setExitOrderId(null);
                triggeredTradeRepo.save(persisted);
            } catch (Exception e) {
                log.debug("Failed to reset trade {} status after target order failure: {}", persisted.getId(), e.getMessage());
            }
        } else {
            log.info("✅ Auto target order placed for trade {} at price {}", persisted.getId(), targetPrice);
        }
    }

    /**
     * Broker target orders for F&O options expire at the end of the trading day.
     * Trades released from that expired state remain EXECUTED overnight, so they
     * need a fresh target order once the next market session is live.
     */
    public int rearmNonIntradayOptionPriceTargetsAtMarketOpen() {
        List<TriggeredTradeSetupEntity> executedTrades = triggeredTradeRepo.findByStatus(TriggeredTradeStatus.EXECUTED);
        int rearmed = 0;
        for (TriggeredTradeSetupEntity trade : executedTrades) {
            if (!isEligibleForMarketOpenOptionTargetRearm(trade)) {
                continue;
            }
            try {
                maybePlaceTargetOrder(trade);
                TriggeredTradeSetupEntity reloaded = triggeredTradeRepo.findById(trade.getId()).orElse(null);
                if (reloaded != null && TriggeredTradeStatus.TARGET_ORDER_PLACED.equals(reloaded.getStatus())
                        && reloaded.getExitOrderId() != null && !reloaded.getExitOrderId().isBlank()) {
                    rearmed++;
                }
            } catch (Exception e) {
                log.warn("Failed to rearm market-open target order for trade {}: {}", trade.getId(), e.getMessage());
            }
        }
        return rearmed;
    }

    boolean isEligibleForMarketOpenOptionTargetRearm(TriggeredTradeSetupEntity trade) {
        if (trade == null || trade.getId() == null || Boolean.TRUE.equals(trade.getIntraday())
                || !TriggeredTradeStatus.EXECUTED.equals(trade.getStatus())
                || trade.getExitOrderId() != null || isSpotTarget(trade)) {
            return false;
        }
        String exchange = trade.getExchange();
        boolean nfo = "NF".equalsIgnoreCase(exchange) || "NFO".equalsIgnoreCase(exchange);
        boolean option = "CE".equalsIgnoreCase(trade.getOptionType()) || "PE".equalsIgnoreCase(trade.getOptionType());
        return nfo && option && pickTargetPrice(trade) != null;
    }

    private Double pickTargetPrice(TriggeredTradeSetupEntity trade) {
        if (trade == null) return null;
        if (trade.getTarget1() != null && trade.getTarget1() > 0) return trade.getTarget1();
        if (trade.getTarget2() != null && trade.getTarget2() > 0) return trade.getTarget2();
        if (trade.getTarget3() != null && trade.getTarget3() > 0) return trade.getTarget3();
        return null;
    }

    /**
     * Place one broker target order per configured target. For equity trades,
     * the staged units are shares; for F&O they are lots.
     */
    private boolean createStagedTargetOrders(TriggeredTradeSetupEntity enteredTrade) {
        if (!isEligibleForStagedTargetOrders(enteredTrade)) {
            return false;
        }

        TriggeredTradeSetupEntity root = triggeredTradeRepo.findById(enteredTrade.getId()).orElse(enteredTrade);
        if (root.getTargetOrderGroupId() != null) {
            return true;
        }

        List<Double> targets = configuredTargets(root);
        int stages = Math.min(Math.min(resolveLots(root), targets.size()), 3);
        if (stages < 2) {
            return false;
        }

        int totalLots = resolveLots(root);
        long totalQuantity = root.getQuantity() != null ? root.getQuantity() : totalLots;
        List<Integer> lotsByStage = splitLots(totalLots, stages);
        Long groupId = root.getId();
        root.setTargetOrderGroupId(groupId);
        root.setTargetStage(1);
        root.setOriginalLots(totalLots);
        root.setLots(lotsByStage.get(0));
        root.setQuantity(quantityForLots(root, lotsByStage.get(0)));
        root.setTarget1(targets.get(0));
        root.setTarget2(null);
        root.setTarget3(null);
        root = triggeredTradeRepo.save(root);

        List<TriggeredTradeSetupEntity> legs = new ArrayList<>();
        legs.add(root);
        for (int stage = 2; stage <= stages; stage++) {
            TriggeredTradeSetupEntity leg = copyTargetLeg(root, groupId, stage, lotsByStage.get(stage - 1),
                    targets.get(stage - 1), totalQuantity);
            legs.add(triggeredTradeRepo.save(leg));
        }

        for (TriggeredTradeSetupEntity leg : legs) {
            maybePlaceTargetOrder(leg);
        }
        log.info("Created {} initial staged target orders for trade group {} (units={}, initialSL={})",
                legs.size(), groupId, resolveLots(enteredTrade), root.getStopLoss());
        return true;
    }

    private boolean isEligibleForStagedTargetOrders(TriggeredTradeSetupEntity trade) {
        return trade != null && trade.getId() != null
                && Boolean.TRUE.equals(trade.getTslEnabled())
                && (hasOptionType(trade.getOptionType()) || isCashEquity(trade))
                && !isSpotStop(trade) && !isSpotTarget(trade)
                && resolveLots(trade) > 1 && configuredTargets(trade).size() > 1;
    }

    private boolean isStagedTargetLeg(TriggeredTradeSetupEntity trade) {
        return trade != null && trade.getTargetOrderGroupId() != null && trade.getTargetStage() != null;
    }

    private boolean isSpotStop(TriggeredTradeSetupEntity trade) {
        return Boolean.TRUE.equals(trade.getUseSpotForSl())
                || (trade.getUseSpotForSl() == null && Boolean.TRUE.equals(trade.getUseSpotPrice()));
    }

    private List<Double> configuredTargets(TriggeredTradeSetupEntity trade) {
        List<Double> targets = new ArrayList<>(3);
        if (trade.getTarget1() != null && trade.getTarget1() > 0d) targets.add(trade.getTarget1());
        if (trade.getTarget2() != null && trade.getTarget2() > 0d) targets.add(trade.getTarget2());
        if (trade.getTarget3() != null && trade.getTarget3() > 0d) targets.add(trade.getTarget3());
        return targets;
    }

    private int resolveLots(TriggeredTradeSetupEntity trade) {
        if (trade == null) {
            return 1;
        }
        // Equity requests use shares, not lots. Always prefer that quantity as
        // the split unit, irrespective of which source submitted the trade.
        if (isCashEquity(trade) && trade.getQuantity() != null
                && trade.getQuantity() > 0 && trade.getQuantity() <= Integer.MAX_VALUE) {
            return trade.getQuantity().intValue();
        }
        if (trade.getLots() != null && trade.getLots() > 0) {
            return trade.getLots();
        }
        return 1;
    }

    private boolean isCashEquity(TriggeredTradeSetupEntity trade) {
        return trade != null
                && !hasOptionType(trade.getOptionType())
                && ("NC".equalsIgnoreCase(trade.getExchange())
                    || "BC".equalsIgnoreCase(trade.getExchange())
                    || "NSE".equalsIgnoreCase(trade.getExchange())
                    || "BSE".equalsIgnoreCase(trade.getExchange()));
    }

    private List<Integer> splitLots(int totalLots, int stages) {
        List<Integer> result = new ArrayList<>(stages);
        int remaining = totalLots;
        for (int stage = 1; stage <= stages; stage++) {
            int lots = stage == stages ? remaining : Math.max(1, totalLots / stages);
            result.add(lots);
            remaining -= lots;
        }
        return result;
    }

    private long quantityForLots(TriggeredTradeSetupEntity trade, int lots) {
        int totalLots = trade.getOriginalLots() != null && trade.getOriginalLots() > 0
                ? trade.getOriginalLots() : resolveLots(trade);
        if (trade.getQuantity() == null || totalLots <= 0) {
            return lots;
        }
        return trade.getQuantity() / totalLots * lots;
    }

    private TriggeredTradeSetupEntity copyTargetLeg(TriggeredTradeSetupEntity root, Long groupId,
                                                     int stage, int lots, double target, long totalQuantity) {
        TriggeredTradeSetupEntity leg = new TriggeredTradeSetupEntity();
        leg.setTriggerRequestId(root.getTriggerRequestId());
        leg.setExecutionSettings(root.getExecutionSettings()==null ? null : root.getExecutionSettings().copy());
        leg.setSymbol(root.getSymbol()); leg.setScripCode(root.getScripCode());
        leg.setBrokerCredentialsId(root.getBrokerCredentialsId()); leg.setAppUserId(root.getAppUserId());
        leg.setExchange(root.getExchange()); leg.setInstrumentType(root.getInstrumentType());
        leg.setStrikePrice(root.getStrikePrice()); leg.setOptionType(root.getOptionType()); leg.setExpiry(root.getExpiry());
        leg.setQuantity(totalQuantity / root.getOriginalLots() * lots); leg.setLots(lots); leg.setOriginalLots(root.getOriginalLots());
        leg.setEntryPrice(root.getEntryPrice()); leg.setActualEntryPrice(root.getActualEntryPrice());
        leg.setStopLoss(root.getStopLoss()); leg.setTarget1(target); leg.setTrailingSl(root.getTrailingSl());
        leg.setTslEnabled(true); leg.setUseSpotPrice(root.getUseSpotPrice());
        leg.setUseSpotForEntry(root.getUseSpotForEntry()); leg.setUseSpotForSl(false); leg.setUseSpotForTarget(false);
        leg.setSpotScripCode(root.getSpotScripCode()); leg.setIntraday(root.getIntraday()); leg.setSource(root.getSource()); leg.setEntryAction(root.getEntryAction()); leg.setStrategyRunId(root.getStrategyRunId());
        leg.setBrokerExecutionProduct(root.getBrokerExecutionProduct());
        leg.setBrokerSecurityId(root.getBrokerSecurityId());
        leg.setStatus(TriggeredTradeStatus.EXECUTED); leg.setTriggeredAt(root.getTriggeredAt()); leg.setEntryAt(root.getEntryAt());
        leg.setTargetOrderGroupId(groupId); leg.setTargetStage(stage);
        leg.setOrderId(root.getOrderId() != null ? root.getOrderId() + "-T" + stage : null);
        return leg;
    }

    public void advanceStagedTargetStops(TriggeredTradeSetupEntity completedLeg) {
        if (!isStagedTargetLeg(completedLeg)) {
            return;
        }
        List<TriggeredTradeSetupEntity> groupLegs = triggeredTradeRepo.findByTargetOrderGroupIdAndStatusIn(
                completedLeg.getTargetOrderGroupId(), List.of(
                        TriggeredTradeStatus.EXECUTED,
                        TriggeredTradeStatus.TARGET_ORDER_PLACED,
                        TriggeredTradeStatus.EXITED_SUCCESS,
                        TriggeredTradeStatus.COMPLETED));
        Double newStop = nextStagedStopLoss(completedLeg, groupLegs);
        if (newStop == null || newStop <= 0d) {
            return;
        }
        for (TriggeredTradeSetupEntity leg : groupLegs) {
            if (!Objects.equals(leg.getId(), completedLeg.getId())
                    && leg.getTargetStage() != null && leg.getTargetStage() > completedLeg.getTargetStage()) {
                if (leg.getStatus() != TriggeredTradeStatus.EXECUTED
                        && leg.getStatus() != TriggeredTradeStatus.TARGET_ORDER_PLACED) {
                    continue;
                }
                triggeredTradeRepo.updateOpenStagedStop(leg.getId(), completedLeg.getTargetOrderGroupId(), newStop);
            }
        }
    }

    private Double nextStagedStopLoss(TriggeredTradeSetupEntity completedLeg,
                                      List<TriggeredTradeSetupEntity> groupLegs) {
        if (completedLeg.getTargetStage() == 1) {
            return resolveEntryPriceForPnl(completedLeg);
        }
        int previousStage = completedLeg.getTargetStage() - 1;
        return groupLegs.stream()
                .filter(leg -> leg.getTargetStage() != null && leg.getTargetStage() == previousStage)
                .filter(leg -> isTargetExitReason(leg.getExitReason()))
                .map(TriggeredTradeSetupEntity::getTarget1)
                .filter(target -> target != null && target > 0d)
                .findFirst()
                .orElse(null);
    }

    /** Advance remaining staged legs only when this leg actually exited at its target. */
    public void advanceStagedTargetStopsAfterTargetExit(TriggeredTradeSetupEntity completedLeg) {
        if (completedLeg == null || !isTargetExitReason(completedLeg.getExitReason())) {
            return;
        }
        advanceStagedTargetStops(completedLeg);
    }

    private boolean isTargetExitReason(String exitReason) {
        return "TARGET_HIT".equalsIgnoreCase(exitReason)
                || "TARGET_HIT_PARTIAL".equalsIgnoreCase(exitReason)
                || "TARGET_HIT_FULL".equalsIgnoreCase(exitReason)
                || "TARGET_ORDER_AUTO".equalsIgnoreCase(exitReason);
    }

    /**
     * ATR and StockBazaari calls are staged recommendations whenever they
     * carry more than one lot. Telegram calls opt into the same behavior only
     * when they have multiple targets and more than one final lot. This keeps
     * a manually submitted multi-lot order under the user's explicit control.
     * Supertrend CE/PE automatically enables TSL based on the resolved lot count.
     */
    private boolean resolveTslEnabled(Boolean requestedTslEnabled, String source, Integer lots,
                                      Double target2, Double target3) {
        if ("strategy:ST_RSI_EMA_ADX_CE".equalsIgnoreCase(source)
                || "strategy:ST_RSI_EMA_ADX_PE".equalsIgnoreCase(source)) {
            return lots != null && lots > 1;
        }
        if (Boolean.TRUE.equals(requestedTslEnabled)) {
            return true;
        }
        if (lots == null || lots <= 1) {
            return false;
        }
        if (isStagedSignalSource(source)) {
            return true;
        }
        return ("telegram".equalsIgnoreCase(source) || "awr".equalsIgnoreCase(source))
                && hasMultipleTargets(target2, target3);
    }

    private boolean hasMultipleTargets(Double target2, Double target3) {
        return (target2 != null && target2 > 0d) || (target3 != null && target3 > 0d);
    }

    private boolean isStagedSignalSource(String source) {
        return "atr-signal".equalsIgnoreCase(source)
                || "atr-pdh-pdl-strategy".equalsIgnoreCase(source)
                || "StockBazaari".equalsIgnoreCase(source);
    }

    public boolean rescheduleTargetOrderAfterHours(Long tradeId) {
        if (tradeId == null) return false;

        TriggeredTradeSetupEntity persisted = triggeredTradeRepo.findById(tradeId).orElse(null);
        if (persisted == null) {
            log.debug("Skipping after-hours reschedule — trade {} not found", tradeId);
            return false;
        }

        if (!TriggeredTradeStatus.TARGET_ORDER_PLACED.equals(persisted.getStatus())) {
            log.debug("Skipping after-hours reschedule — trade {} in status {}", tradeId, persisted.getStatus());
            return false;
        }

        if (Boolean.TRUE.equals(persisted.getIntraday())) {
            log.debug("Skipping after-hours reschedule — trade {} is intraday", tradeId);
            return false;
        }

        BrokerContext ctx = resolveBrokerContext(persisted.getBrokerCredentialsId(), persisted.getAppUserId());
        if (ctx == null || ctx.getBrokerName() == null) {
            log.warn("Unable to resolve broker context for trade {} while scheduling after-hours target", tradeId);
            return false;
        }

        Broker broker;
        try {
            broker = Broker.fromDisplayName(ctx.getBrokerName());
        } catch (Exception ex) {
            log.debug("Skipping after-hours reschedule — unsupported broker {} for trade {}", ctx.getBrokerName(), tradeId);
            return false;
        }

        if (broker != Broker.SHAREKHAN) {
            log.debug("Skipping after-hours reschedule — trade {} uses broker {}", tradeId, broker.getDisplayName());
            return false;
        }

        ZoneId zone = ZoneId.of("Asia/Kolkata");
        LocalDateTime lastPlaced = persisted.getExitOrderPlacedAt();
        if (lastPlaced != null) {
            LocalDate today = LocalDate.now(zone);
            if (today.equals(lastPlaced.toLocalDate())) {
                LocalTime afterHoursWindowStart = LocalTime.of(17, 0);
                if (!lastPlaced.toLocalTime().isBefore(afterHoursWindowStart)) {
                    log.debug("Skipping after-hours reschedule — trade {} exit order already refreshed after {}", tradeId, afterHoursWindowStart);
                    return false;
                }
                if (!lastPlaced.toLocalTime().isBefore(LocalTime.of(16, 0))) {
                    log.info("Reissuing after-hours target for trade {} (existing exit from {} placed post market close)", tradeId, lastPlaced);
                }
            }
        }

        Double targetPrice = pickTargetPrice(persisted);
        if (targetPrice == null || targetPrice <= 0) {
            log.warn("Unable to determine target price for after-hours reschedule on trade {}", tradeId);
            return false;
        }

        String previousOrderId = persisted.getExitOrderId();
        ExitDiagnostics exitDiagnostics = analyseExit(persisted, targetPrice, "TARGET_ORDER_AFTER_HOURS");
        logExitDiagnostics(persisted, exitDiagnostics, targetPrice);

        Double resolvedAfterHoursTargetPrice = exitDiagnostics.recommendedLimit() != null
                ? exitDiagnostics.recommendedLimit()
                : targetPrice;

        OrderPlacementResult result = placeExitOrderAndPersist(persisted, resolvedAfterHoursTargetPrice, "TARGET_ORDER_AFTER_HOURS", TriggeredTradeStatus.TARGET_ORDER_PLACED);
        if (result == null || !result.isSuccess()) {
            log.warn("Failed to place after-hours target exit for trade {}: {}", tradeId,
                    result != null ? result.getRejectionReason() : "No response");
            return false;
        }

        log.info("🌙 After-hours target exit order placed for trade {} (oldOrderId={}, newOrderId={})",
                tradeId, previousOrderId, result.getOrderId());
        return true;
    }

    private boolean isSpotTarget(TriggeredTradeSetupEntity trade) {
        if (trade == null) return false;
        if (Boolean.TRUE.equals(trade.getUseSpotForTarget())) {
            return true;
        }
        return trade.getUseSpotForTarget() == null && Boolean.TRUE.equals(trade.getUseSpotPrice());
    }

    private boolean isSpotStopLoss(TriggeredTradeSetupEntity trade) {
        if (trade == null) {
            return false;
        }
        if (Boolean.TRUE.equals(trade.getUseSpotForSl())) {
            return true;
        }
        return trade.getUseSpotForSl() == null && Boolean.TRUE.equals(trade.getUseSpotPrice());
    }

    private boolean isSimulatorBroker(TriggeredTradeSetupEntity trade) {
        if (trade == null || trade.getBrokerCredentialsId() == null) {
            return false;
        }
        return brokerCredentialsRepository.findById(trade.getBrokerCredentialsId())
                .map(creds -> creds.getBrokerName() != null &&
                        creds.getBrokerName().equalsIgnoreCase(Broker.SIMULATOR.getDisplayName()))
                .orElse(false);
    }

    SharekhanConnect createSharekhanExitClient(String apiKey, String accessToken) {
        return SharekhanConsoleSilencer.createClient(null, apiKey, accessToken);
    }

    private ModifyExitOrderResult modifyExistingExitOrder(TriggeredTradeSetupEntity trade,
                                                          double newPrice,
                                                          String exitReason,
                                                          TriggeredTradeStatus postStatus) {
        if (trade != null && coveredCallGuard != null && org.com.sharekhan.coveredcall.CoveredCallRules.owns(trade.getSource())) {
            try {coveredCallGuard.exitAllowed(trade);} catch(IllegalStateException ownedExit) {return new ModifyExitOrderResult(false,ownedExit.getMessage());}
        }

        if (trade != null && org.com.sharekhan.coveredcall.CoveredCallCloseSession.REASON.equals(trade.getExitReason()))
            return new ModifyExitOrderResult(false,"Reviewed combined-exit limits cannot be automatically changed");

        if (trade != null && AppNgTrading.managedBrokerLimit(trade))
            return new ModifyExitOrderResult(false, "Cancel the Sharekhan sell limit before placing a new one.");

        if (trade == null || trade.getExitOrderId() == null || trade.getExitOrderId().isBlank()) {
            String msg = String.format("Modify exit order skipped - no exitOrderId for trade %s", trade != null ? trade.getId() : null);
            log.warn(msg);
            return new ModifyExitOrderResult(false, "No exit order is currently active for this trade.");
        }

        if("EXIT_CHASE".equals(exitReason)) exitReason=trade.getExitReason();
        newPrice = applySpotTargetExitFloor(trade, newPrice, exitReason);
        Double safeNewPrice = sanitizeExitPriceCandidate(trade, newPrice, "EXIT_MODIFY_" + (exitReason != null ? exitReason : "UNKNOWN"));
        if (safeNewPrice == null) {
            String msg = String.format("Modify exit order skipped for trade %s due to implausible price %.2f", trade.getId(), newPrice);
            log.warn(msg);
            return new ModifyExitOrderResult(false, "Exit modify rejected: implausible price for this instrument.");
        }

        BrokerContext ctx = resolveBrokerContext(trade.getBrokerCredentialsId(), trade.getAppUserId());
        if (ctx == null || ctx.getBrokerName() == null) {
            String msg = String.format("Unable to resolve broker context for modifying exit order of trade %s", trade.getId());
            log.warn(msg);
            return new ModifyExitOrderResult(false, "Broker credentials not available for this trade.");
        }

        Broker broker;
        try {
            broker = Broker.fromDisplayName(ctx.getBrokerName());
        } catch (Exception e) {
            String msg = String.format("Unsupported broker %s for exit order modify on trade %s", ctx.getBrokerName(), trade.getId());
            log.warn(msg);
            return new ModifyExitOrderResult(false, "Broker " + ctx.getBrokerName() + " is not supported for exit order modification.");
        }

        if (broker == Broker.SIMULATOR) {
            TradeEventLogger.logOrderAttempt("EXIT", trade, 1, "MODIFY", safeNewPrice, trade.getExitOrderId());
            trade.setExitReason(exitReason);
            if (postStatus != null) {
                trade.setStatus(postStatus);
            }
            try {
                triggeredTradeRepo.save(trade);
            } catch (Exception e) {
                String msg = String.format("Failed to persist simulator exit modification for trade %s: %s", trade.getId(), e.getMessage());
                log.warn(msg);
                return new ModifyExitOrderResult(false, "Simulator exit modification failed to persist.");
            }
            log.info("✏️ Simulator exit order {} updated locally for trade {} to price {}", trade.getExitOrderId(), trade.getId(), safeNewPrice);
            return new ModifyExitOrderResult(true, "Simulator exit order price updated.");
        }

        if (broker != Broker.SHAREKHAN) {
            BrokerService brokerService = brokerServiceFactory.getService(ctx.getBrokerName());
            if (brokerService instanceof ModifiableEntryBrokerService modifiableBroker) {
                TradeEventLogger.logOrderAttempt("EXIT", trade, 1, "MODIFY", safeNewPrice, trade.getExitOrderId());
                OrderPlacementResult result = modifiableBroker.modifyEntryOrder(trade, ctx, trade.getExitOrderId(), safeNewPrice);
                if (result != null && result.isSuccess()) {
                    trade.setExitReason(exitReason);
                    if (postStatus != null) {
                        trade.setStatus(postStatus);
                    }
                    triggeredTradeRepo.save(trade);
                    log.info("✏️ {} exit order {} modify submitted for trade {} to price {}",
                            broker.getDisplayName(), trade.getExitOrderId(), trade.getId(), safeNewPrice);
                    return new ModifyExitOrderResult(true, broker.getDisplayName() + " modify submitted successfully.");
                }

                String reason = result != null && result.getRejectionReason() != null
                        ? result.getRejectionReason()
                        : "Broker returned no modify result";
                log.warn("{} modify rejected for trade {}: {}", broker.getDisplayName(), trade.getId(), reason);
                return new ModifyExitOrderResult(false, broker.getDisplayName() + " modify rejected: " + reason);
            }

            log.warn("Modify exit order currently unsupported for broker {}. Trade {}", broker.getDisplayName(), trade.getId());
            return new ModifyExitOrderResult(false, "Exit order modification is not yet supported for broker " + broker.getDisplayName() + ".");
        }

        try {
            String accessToken = tokenStoreService.getAccessToken(broker, ctx.getCustomerId());
            if (accessToken == null) {
                accessToken = tokenStoreService.getAccessToken(broker);
            }

            if (accessToken == null || ctx.getApiKey() == null) {
                String msg = String.format("Missing access token/api key for modifying exit order of trade %s", trade.getId());
                log.warn(msg);
                return new ModifyExitOrderResult(false, "Sharekhan token unavailable. Please re-authenticate and retry.");
            }

            TradeEventLogger.logOrderAttempt("EXIT", trade, 1, "MODIFY", safeNewPrice, trade.getExitOrderId());
            safeNewPrice = org.com.sharekhan.util.SharekhanTickPrices.round(
                    scriptMasterRepository, trade.getScripCode(), trade.getExchange(), safeNewPrice);
            com.sharekhan.SharekhanConnect sharekhanConnect = createSharekhanExitClient(ctx.getApiKey(), accessToken);
            JSONObject response = ShareKhanOrderUtil.modifyOrder(sharekhanConnect, trade, safeNewPrice, ctx.getCustomerId(), ctx.getClientCode());

            if (response == null) {
                String msg = String.format("Modify order returned null for trade %s", trade.getId());
                log.warn(msg);
                return new ModifyExitOrderResult(false, "Sharekhan returned an empty response while modifying the order.");
            }

            if (!ShareKhanOrderUtil.isModifyAccepted(response, trade.getExitOrderId())) {
                log.warn("Sharekhan did not acknowledge exit modification for trade {} order {}",
                        trade.getId(), trade.getExitOrderId());
                return new ModifyExitOrderResult(false, "Sharekhan did not acknowledge the exit modification.");
            }
            if (trade.getStatus() == TriggeredTradeStatus.EXIT_TRIGGERED
                    && postStatus == TriggeredTradeStatus.EXIT_ORDER_PLACED && "TARGET_HIT".equals(exitReason)) {
                if (triggeredTradeRepo.transitionClaimedTargetOrder(trade.getId(), trade.getExitOrderId(), postStatus.name()) == 0) {
                    return new ModifyExitOrderResult(false, "Target order state changed during modification.");
                }
                trade.setStatus(postStatus);
            } else {
                trade.setExitReason(exitReason);
                if (postStatus != null) {
                    trade.setStatus(postStatus);
                }
                triggeredTradeRepo.save(trade);
            }
            log.info("✏️ Modified exit order {} for trade {} to price {}", trade.getExitOrderId(), trade.getId(), safeNewPrice);
            return new ModifyExitOrderResult(true, "Sharekhan modify submitted successfully.");
        } catch (SharekhanAPIException e) {
            log.warn("Sharekhan modify rejected for trade {}: {}", trade.getId(), e.getMessage());
            return new ModifyExitOrderResult(false, "Sharekhan rejected modify request: " + e.getMessage());
        } catch (IOException e) {
            log.warn("I/O error while modifying exit order for trade {}: {}", trade.getId(), e.getMessage());
            return new ModifyExitOrderResult(false, "Network issue while talking to Sharekhan: " + e.getMessage());
        } catch (Exception e) {
            log.error("Failed to modify exit order for trade {}: {}", trade.getId(), e.getMessage(), e);
            return new ModifyExitOrderResult(false, "Sharekhan modify request failed: " + e.getMessage());
        }
    }

    public ModifyExitOrderResult modifyExitOrderPrice(Long tradeId, double newPrice, String reason) {
        TriggeredTradeSetupEntity trade = triggeredTradeRepo.findById(tradeId)
                .orElseThrow(() -> new RuntimeException("Trade not found: " + tradeId));
        // Repricing an active target does not change its purpose. Its confirmed
        // fill must still advance the stops on the remaining staged legs.
        if ("MANUAL_MODIFY".equalsIgnoreCase(reason)
                && trade.getStatus() == TriggeredTradeStatus.TARGET_ORDER_PLACED
                && isTargetExitReason(trade.getExitReason())) {
            reason = trade.getExitReason();
        }
        return modifyExistingExitOrder(trade, newPrice, reason, trade.getStatus());
    }

    public boolean modifyExitOrderForStop(TriggeredTradeSetupEntity trade, double newPrice) {
        return repriceExistingExitAndChase(trade, newPrice, "STOP_LOSS_HIT");
    }

    public boolean modifyExitOrderForProtectiveExit(TriggeredTradeSetupEntity trade,double newPrice,String reason) {
        if(!ProtectiveExitReasons.contains(reason,trade)) throw new IllegalArgumentException("Unsupported protective exit reason");
        return repriceExistingExitAndChase(trade,newPrice,reason);
    }

    private boolean repriceExistingExitAndChase(TriggeredTradeSetupEntity trade, double newPrice, String reason) {
        if (trade != null && org.com.sharekhan.coveredcall.CoveredCallCloseSession.REASON.equals(trade.getExitReason())) return false;
        if (trade == null || trade.getId() == null) return false;
        TriggeredTradeSetupEntity latest = triggeredTradeRepo.findById(trade.getId()).orElse(null);
        if (latest == null || AppNgTrading.managedBrokerLimit(latest)
                || latest.getExitOrderId() == null || latest.getExitOrderId().isBlank()
                || (latest.getStatus() != TriggeredTradeStatus.TARGET_ORDER_PLACED
                    && latest.getStatus() != TriggeredTradeStatus.EXIT_TRIGGERED
                    && latest.getStatus() != TriggeredTradeStatus.EXIT_ORDER_PLACED)) return false;
        if (coveredCallGuard != null && org.com.sharekhan.coveredcall.CoveredCallRules.owns(latest.getSource())) {
            try {coveredCallGuard.exitAllowed(latest);} catch(IllegalStateException ownedExit) {return false;}
        }
        // Persist closure intent before talking to the broker. A rejected or lost
        // acknowledgement must leave this same order eligible for status/chase.
        latest.setExitReason(reason);
        latest.setStatus(TriggeredTradeStatus.EXIT_ORDER_PLACED);
        triggeredTradeRepo.save(latest);
        try {
            ModifyExitOrderResult result = modifyExistingExitOrder(latest, newPrice, reason,
                    TriggeredTradeStatus.EXIT_ORDER_PLACED);
            if (!result.isSuccess()) {
                log.warn("Exit modify not acknowledged for trade {} order {}: {}. Retaining order for chase.",
                        latest.getId(), latest.getExitOrderId(), result.getMessage());
            }
            return result.isSuccess();
        } finally {
            scheduleExitOrderChase(latest);
            if (!exitChaseFutures.containsKey(latest.getId())) {
                reportExitIncomplete(latest, "Exit chase could not start; check broker configuration.");
            }
        }
    }

    private boolean isStopExit(TriggeredTradeSetupEntity trade) {
        return "STOP_LOSS_HIT".equals(trade.getExitReason()) || ProtectiveExitReasons.contains(trade.getExitReason(),trade);
    }

    public boolean modifyExitOrderForTarget(TriggeredTradeSetupEntity trade, double newPrice) {
        if (trade == null) {
            return false;
        }
        ModifyExitOrderResult result = modifyExistingExitOrder(trade, newPrice, "TARGET_HIT", TriggeredTradeStatus.EXIT_ORDER_PLACED);
        if (!result.isSuccess()) {
            log.warn("Target modify failed for trade {}: {}", trade.getId(), result.getMessage());
        } else {
            scheduleExitOrderChase(trade);
        }
        return result.isSuccess();
    }

    public boolean startIntradayExitChase(TriggeredTradeSetupEntity trade) {
        if (trade == null || trade.getId() == null) {
            return false;
        }
        TriggeredTradeSetupEntity latest = triggeredTradeRepo.findById(trade.getId()).orElse(null);
        if (latest == null || !Boolean.TRUE.equals(latest.getIntraday())
                || (latest.getStatus() != TriggeredTradeStatus.TARGET_ORDER_PLACED
                    && latest.getStatus() != TriggeredTradeStatus.EXIT_ORDER_PLACED)
                || latest.getScripCode() == null
                || latest.getExitOrderId() == null || latest.getExitOrderId().isBlank()) {
            return false;
        }
        if (intradayExitChaseExpired(latest, exitChaseClock.instant())) {
            reportExitIncomplete(latest, "Intraday exit deadline has passed; fill is not confirmed.");
            return false;
        }
        // Record closure intent before scheduling. A missing/stale quote must not
        // silently abandon closure, and existing broker target orders are reused.
        latest.setExitReason("INTRADAY_CLOSE");
        latest.setStatus(TriggeredTradeStatus.EXIT_ORDER_PLACED);
        triggeredTradeRepo.save(latest);
        scheduleExitOrderChase(latest);
        boolean started = exitChaseFutures.containsKey(latest.getId());
        if (!started) {
            reportExitIncomplete(latest, "Exit chase could not start; check broker configuration.");
        }
        return started;
    }

    private boolean intradayExitChaseExpired(TriggeredTradeSetupEntity trade, Instant startedAt) {
        java.time.ZonedDateTime now = exitChaseClock.instant().atZone(ZoneId.of("Asia/Kolkata"));
        LocalTime close = ("NF".equalsIgnoreCase(trade.getExchange()) || "NFO".equalsIgnoreCase(trade.getExchange())) ? LocalTime.of(15, 40)
                : "MX".equalsIgnoreCase(trade.getExchange()) ? LocalTime.of(23, 30) : LocalTime.of(15, 30);
        return now.getDayOfWeek() == java.time.DayOfWeek.SATURDAY
                || now.getDayOfWeek() == java.time.DayOfWeek.SUNDAY
                || now.toLocalTime().isBefore(LocalTime.of(9, 15))
                || !now.toLocalTime().isBefore(close)
                || !now.toLocalDate().equals(startedAt.atZone(ZoneId.of("Asia/Kolkata")).toLocalDate())
                || Duration.between(startedAt, now.toInstant()).compareTo(Duration.ofMinutes(5)) >= 0;
    }

    private void reportExitIncomplete(TriggeredTradeSetupEntity trade, String reason) {
        log.error("EXIT_INCOMPLETE | trade={} | order={} | quantity={} | reason={}",
                trade.getId(), trade.getExitOrderId(), trade.getQuantity(), reason);
        if(exitControls!=null) {
            exitControls.attention(trade,reason,exitChaseClock.instant());
            if(tradeAuditService!=null)tradeAuditService.record(TradeAuditEventEntity.builder()
                    .appUserId(trade.getAppUserId()).tradeId(trade.getId()).triggerRequestId(trade.getTriggerRequestId())
                    .symbol(trade.getSymbol()).source(trade.getSource()).eventType("EXIT_NEEDS_ATTENTION")
                    .outcome("PENDING").reason(reason).build());
            return;
        }
        try {
            telegramNotificationService.sendTradeMessageForBroker(trade.getAppUserId(), trade.getBrokerCredentialsId(),
                    isStopExit(trade) ? "Stop-loss exit needs attention" : "Intraday exit needs attention",
                    "Trade " + trade.getId() + " " + trade.getSymbol() + " order " + trade.getExitOrderId()
                            + ": " + reason + " Check broker remaining quantity and order history.");
        } catch (Exception e) {
            log.warn("Could not notify exit failure for trade {}", trade.getId());
        }
    }

    /** Restores the original same-order budget; it never places a new sell or resets a deadline. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=15000,initialDelay=15000)
    public void recoverExitChases() {
        if(exitControls==null)return;
        for(var trade:triggeredTradeRepo.findByStatus(TriggeredTradeStatus.EXIT_ORDER_PLACED)) {
            if(trade.getExitOrderId()==null || isExitOrderChaseActive(trade.getId()))continue;
            try {
                if(trade.getExitOrderPlacedAt()==null) {
                    reportExitIncomplete(trade,"Missing original exit time; verify broker order before resuming chase.");continue;
                }
                scheduleExitOrderChase(trade,true);
            } catch(Exception failure) { log.warn("Exit recovery unavailable for trade {}: {}",trade.getId(),failure.getClass().getSimpleName()); }
        }
        for(var alert:exitControls.dueAlerts(exitChaseClock.instant())) {
            try {
                var trade=triggeredTradeRepo.findById(alert.getTradeId()).orElse(null);
                if(trade==null)continue;
                if(trade.getStatus()==TriggeredTradeStatus.EXITED_SUCCESS || trade.getStatus()==TriggeredTradeStatus.COMPLETED) {
                    exitControls.complete(trade.getId(),alert.getOrderId());continue;
                }
                triggeredTradeRepo.markExitAttention(trade.getId(),alert.getAttention());
                if(telegramNotificationService.sendExitAttentionForBroker(trade.getAppUserId(), trade.getBrokerCredentialsId(),"Trade "+trade.getId()+" "+trade.getSymbol()+": "+alert.getAttention()))
                    exitControls.delivered(trade.getId(),alert.getAttention());
            } catch(Exception failure) { log.warn("Exit alert retry unavailable: {}",failure.getClass().getSimpleName()); }
        }
    }

    public void squareOffTrade(Long id, Double price) {
        squareOffTrade(id, price, TriggeredTradeStatus.EXIT_ORDER_PLACED);
    }

    public void squareOffTrade(Long id, Double price, TriggeredTradeStatus placedStatus) {
        TriggeredTradeSetupEntity tradeSetupEntity = triggeredTradeRepo.findById(id)
                .orElseThrow(() -> new RuntimeException("Trade not found"));

        double exitPrice;
        if (price != null) {
            exitPrice = price;
        } else {
            exitPrice = resolveEntryReferencePrice(tradeSetupEntity.getScripCode(), "manualSquareOff");
        }
        squareOff(tradeSetupEntity, exitPrice, "Manual Exit", placedStatus);
    }


    public enum TradeStatus {
        FULLY_EXECUTED,
        REJECTED,
        PENDING,
        NO_RECORDS
    }

    public enum EndOfDayExitResetResult {
        RESET,
        SKIPPED_NOT_ELIGIBLE,
        SKIPPED_FILLED,
        SKIPPED_BROKER_UNAVAILABLE
    }

    public TradeStatus evaluateOrderFinalStatus(TriggeredTradeSetupEntity tradeSetupEntity, JSONObject orderHistoryResponse) {
        if (orderHistoryResponse == null) {
            return TradeStatus.NO_RECORDS;
        }
        Object data = orderHistoryResponse.opt("data");

        if (data instanceof String && "no_records".equalsIgnoreCase((String) data)) {
            return TradeStatus.NO_RECORDS;
        }

        JSONArray trades = orderHistoryResponse.optJSONArray("data");
        if (trades == null) {
            return TradeStatus.NO_RECORDS;
        }

        Set<String> orderStatusSet = new HashSet<>();
        long filledQuantity = 0L;
        Double averageExecutionPrice = null;
        for (int i = 0; i < trades.length(); i++) {
            JSONObject trade = trades.getJSONObject(i);
            String statusRaw = firstNonBlankJsonString(trade, "orderStatus", "status");
            String status = statusRaw;
            String normalized = statusRaw.toLowerCase(Locale.ROOT);
            Long rowFilledQuantity = firstLongJsonValue(trade,
                    "filled_quantity", "filledQty", "execQty", "executedQuantity");
            if (rowFilledQuantity != null && rowFilledQuantity > filledQuantity) {
                filledQuantity = rowFilledQuantity;
            }
            Double rowAverageExecutionPrice = firstDoubleJsonValue(trade,
                    "avgPrice", "average_price", "execPrice");
            if (rowAverageExecutionPrice != null && rowAverageExecutionPrice > 0d) {
                averageExecutionPrice = rowAverageExecutionPrice;
            } else if (averageExecutionPrice == null && rowFilledQuantity != null && rowFilledQuantity > 0L) {
                Double fallbackExecutionPrice = firstDoubleJsonValue(trade, "orderPrice", "price");
                if (fallbackExecutionPrice != null && fallbackExecutionPrice > 0d) {
                    averageExecutionPrice = fallbackExecutionPrice;
                }
            }

            // Normalize known statuses
            if (isFullyExecutedBrokerStatus(statusRaw, trade)) {
                status = "Fully Executed";
            } else if (normalized.contains("reject") || normalized.contains("cancel")) {
                status = "Rejected";
            } else if (isPartiallyExecutedBrokerStatus(statusRaw, trade)) {
                status = "Pending"; // wait for a terminal fill or cancellation before marking EXECUTED
            } else if (normalized.contains("pending") || normalized.contains("process") || normalized.contains("trigger")) {
                status = "Pending";
            }else{
                status = "Pending"; // treat unknown as pending for safety
            }

            // If fully executed, use avgPrice if available else try orderPrice
            if ("Fully Executed".equals(status)) {
                Double price = firstDoubleJsonValue(trade,
                        "avgPrice", "average_price", "execPrice", "orderPrice", "price");

                if (price != null) {
                    if (TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION.equals(tradeSetupEntity.getStatus())) {
                        applyConfirmedEntryPrice(tradeSetupEntity, price);
                    } else if (TriggeredTradeStatus.EXIT_ORDER_PLACED.equals(tradeSetupEntity.getStatus())
                            || TriggeredTradeStatus.TARGET_ORDER_PLACED.equals(tradeSetupEntity.getStatus())) {
                        tradeSetupEntity.setExitPrice(price);
                        tradeSetupEntity.setExitedAt(LocalDateTime.now());

                        Double entryForPnl = resolveEntryPriceForPnl(tradeSetupEntity);
                        if (entryForPnl != null && tradeSetupEntity.getQuantity() != null) {
                            double pnl = TradeSide.sign(tradeSetupEntity) * (price - entryForPnl)
                                    * tradeSetupEntity.getQuantity();
                            // just keep integer part, positive/negative safe
                            pnl = pnl > 0 ? Math.floor(pnl) : Math.ceil(pnl);
                            tradeSetupEntity.setPnl(pnl);
                        }
                    }
                }
            }
            orderStatusSet.add(status);
        }

        if (orderStatusSet.contains("Fully Executed")) return TradeStatus.FULLY_EXECUTED;
        if (orderStatusSet.contains("Rejected")
                && filledQuantity > 0L
                && TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION.equals(tradeSetupEntity.getStatus())) {
            Integer executedLots = resolveExecutedLots(tradeSetupEntity, filledQuantity);
            tradeSetupEntity.setQuantity(filledQuantity);
            tradeSetupEntity.setLots(executedLots);
            applyConfirmedEntryPrice(tradeSetupEntity, averageExecutionPrice);
            log.warn("ENTRY_PARTIAL_FILL_CONFIRMED_AFTER_TERMINAL_STATUS | trade={} | executedQty={} | avgPrice={}",
                    tradeSetupEntity.getId(), filledQuantity, formatPrice(averageExecutionPrice));
            return TradeStatus.FULLY_EXECUTED;
        }
        if (orderStatusSet.contains("Rejected")) return TradeStatus.REJECTED;
        if (orderStatusSet.contains("Pending")) return TradeStatus.PENDING;

        // Still in progress or unknown status
        log.info("⏳ Order status set did not contain final state (seen={}): treating as NO_RECORDS/IN_PROGRESS", orderStatusSet);
        return TradeStatus.NO_RECORDS;
    }

    private void applyConfirmedEntryPrice(TriggeredTradeSetupEntity tradeSetupEntity, Double price) {
        if (tradeSetupEntity == null || price == null || price <= 0d) {
            return;
        }

        Double originalTriggerPrice = tradeSetupEntity.getEntryPrice();
        tradeSetupEntity.setActualEntryPrice(price);
        tradeSetupEntity.setEntryAt(LocalDateTime.now());

        boolean isSpotEntry = Boolean.TRUE.equals(tradeSetupEntity.getUseSpotForEntry())
                || (tradeSetupEntity.getUseSpotForEntry() == null && Boolean.TRUE.equals(tradeSetupEntity.getUseSpotPrice()));
        boolean sharekhanSource = isSharekhanSource(tradeSetupEntity.getSource());

        if (!isSpotEntry && !sharekhanSource && !org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(tradeSetupEntity.getSource())) {
            tradeSetupEntity.setEntryPrice(price);
            if (originalTriggerPrice != null) {
                double diff = price - originalTriggerPrice;
                if (Math.abs(diff) > 0.0001) {
                    log.info("Applying entry fill adjustments for trade {} due to entry price difference: {}. UseSpotForEntry={}, OriginalEntry={}, Executed={}",
                            tradeSetupEntity.getId(), diff, false, originalTriggerPrice, price);
                    if (tradeSetupEntity.getStopLoss() != null) {
                        tradeSetupEntity.setStopLoss(tradeSetupEntity.getStopLoss() + diff);
                    }
                    adjustTargetsForEntryPrice(tradeSetupEntity, diff);
                }
            }
        } else if (sharekhanSource) {
            log.info("Preserving Sharekhan source entry/SL/targets for trade {} after execution confirmation. OriginalEntry={}, Executed={}",
                    tradeSetupEntity.getId(), originalTriggerPrice, price);
        }
    }

    private boolean isPartiallyExecutedBrokerStatus(String statusRaw, JSONObject orderRow) {
        if (ShareKhanOrderUtil.isPartiallyExecutedStatus(statusRaw)) {
            return true;
        }
        String normalized = normalizeBrokerStatus(statusRaw);
        if (normalized.contains("partly") && normalized.contains("executed")) {
            return true;
        }
        Long filled = firstLongJsonValue(orderRow,
                "filled_quantity", "filledQty", "execQty", "executedQuantity");
        Long pending = firstLongJsonValue(orderRow,
                "pending_quantity", "pendingQty", "openQty");
        return filled != null && pending != null && filled > 0L && pending > 0L;
    }

    private boolean isFullyExecutedBrokerStatus(String statusRaw, JSONObject orderRow) {
        if (ShareKhanOrderUtil.isFullyExecutedStatus(statusRaw)) {
            return true;
        }
        String normalized = normalizeBrokerStatus(statusRaw);
        if ("complete".equals(normalized)
                || "completed".equals(normalized)
                || normalized.contains("complete")
                || normalized.contains("fully filled")) {
            return true;
        }

        Long filled = firstLongJsonValue(orderRow,
                "filled_quantity", "filledQty", "execQty", "executedQuantity");
        Long quantity = firstLongJsonValue(orderRow, "quantity", "orderQty");
        Long pending = firstLongJsonValue(orderRow,
                "pending_quantity", "pendingQty", "openQty");
        return filled != null
                && quantity != null
                && pending != null
                && quantity > 0L
                && filled >= quantity
                && pending == 0L;
    }

    private String firstNonBlankJsonString(JSONObject object, String... keys) {
        if (object == null || keys == null) {
            return "";
        }
        for (String key : keys) {
            if (key == null || !object.has(key) || object.isNull(key)) {
                continue;
            }
            String value = object.optString(key, "").trim();
            if (!value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private Double firstDoubleJsonValue(JSONObject object, String... keys) {
        if (object == null || keys == null) {
            return null;
        }
        for (String key : keys) {
            if (key == null || !object.has(key) || object.isNull(key)) {
                continue;
            }
            Object value = object.opt(key);
            if (value instanceof Number number) {
                return number.doubleValue();
            }
            String text = object.optString(key, "").trim();
            if (!text.isBlank()) {
                try {
                    return Double.parseDouble(text);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    private Long firstLongJsonValue(JSONObject object, String... keys) {
        if (object == null || keys == null) {
            return null;
        }
        for (String key : keys) {
            if (key == null || !object.has(key) || object.isNull(key)) {
                continue;
            }
            Object value = object.opt(key);
            if (value instanceof Number number) {
                return number.longValue();
            }
            String text = object.optString(key, "").trim();
            if (!text.isBlank()) {
                try {
                    return Long.parseLong(text);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null;
    }

    private String normalizeBrokerStatus(String statusRaw) {
        if (statusRaw == null) {
            return "";
        }
        return statusRaw.trim()
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    public List<TriggeredTradeSetupEntity> getRecentExecutions() {
        return triggeredTradeRepo.findTop10ByOrderByIdDesc();
    }

    // New helper to return pending trigger requests for UI/SPA
    public List<org.com.sharekhan.entity.TriggerTradeRequestEntity> getPendingRequests() {
        return triggerTradeRequestRepository.findByStatus(org.com.sharekhan.enums.TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION);
    }

    public List<TriggeredTradeSetupEntity> getRecentExecutionsForUser(Long userId) {
        return getRecentExecutionsForUser(userId, "own");
    }

    public List<TriggeredTradeSetupEntity> getRecentExecutionsForUser(Long userId, String scope) {
        if (isSimulatorDashboardScope(scope)) {
            return triggeredTradeRepo.findTop10BySimulatorOrderByIdDesc(Broker.SIMULATOR.getDisplayName());
        }
        if (userId == null) return getRecentExecutions();
        if (isUserDashboardScope(scope)) {
            return triggeredTradeRepo.findTop10ByAppUserIdOrderByIdDesc(userId);
        }
        if (isAllDashboardScope(scope)) {
            return triggeredTradeRepo.findTop10ByAppUserIdOrSimulatorOrderByIdDesc(userId, Broker.SIMULATOR.getDisplayName());
        }
        return triggeredTradeRepo.findTop10ByAppUserIdExcludingSimulatorOrderByIdDesc(userId, Broker.SIMULATOR.getDisplayName());
    }

    public Page<TriggeredTradeSetupEntity> getRecentExecutionsForUser(Long userId, List<String> statusList, Pageable pageable) {
        return getRecentExecutionsForUser(userId, statusList, pageable, "own");
    }

    public Page<TriggeredTradeSetupEntity> getRecentExecutionsForUser(Long userId, List<String> statusList, Pageable pageable, String scope) {
        List<TriggeredTradeStatus> statuses = null;
        if (statusList != null && !statusList.isEmpty()) {
            statuses = statusList.stream()
                    .map(s -> {
                        try { return TriggeredTradeStatus.valueOf(s.toUpperCase()); }
                        catch (Exception e) { return null; }
                    })
                    .filter(Objects::nonNull)
                    .collect(java.util.stream.Collectors.toList());
        }

        if (statuses != null && !statuses.isEmpty()) {
            List<String> statusNames = statuses.stream().map(Enum::name).collect(java.util.stream.Collectors.toList());
            if (isSimulatorDashboardScope(scope)) {
                return triggeredTradeRepo.findBySimulatorAndStatusIn(Broker.SIMULATOR.getDisplayName(), statusNames, unsortedPageable(pageable));
            }
            if (userId == null) {
                return triggeredTradeRepo.findByStatusIn(statuses, pageable);
            } else if (isUserDashboardScope(scope)) {
                return triggeredTradeRepo.findByAppUserIdAndStatusIn(userId, statuses, pageable);
            } else if (isAllDashboardScope(scope)) {
                return triggeredTradeRepo.findByAppUserIdOrSimulatorAndStatusIn(userId, Broker.SIMULATOR.getDisplayName(), statusNames, unsortedPageable(pageable));
            } else {
                return triggeredTradeRepo.findByAppUserIdExcludingSimulatorAndStatusIn(userId, Broker.SIMULATOR.getDisplayName(), statusNames, unsortedPageable(pageable));
            }
        } else {
            if (isSimulatorDashboardScope(scope)) {
                return triggeredTradeRepo.findBySimulator(Broker.SIMULATOR.getDisplayName(), unsortedPageable(pageable));
            }
            if (userId == null) {
                return triggeredTradeRepo.findAll(pageable);
            } else if (isUserDashboardScope(scope)) {
                return triggeredTradeRepo.findByAppUserId(userId, pageable);
            } else if (isAllDashboardScope(scope)) {
                return triggeredTradeRepo.findByAppUserIdOrSimulator(userId, Broker.SIMULATOR.getDisplayName(), unsortedPageable(pageable));
            } else {
                return triggeredTradeRepo.findByAppUserIdExcludingSimulator(userId, Broker.SIMULATOR.getDisplayName(), unsortedPageable(pageable));
            }
        }
    }

    public Page<TriggeredTradeSetupEntity> getRecentExecutionsForUser(Long userId,
                                                                        List<String> statusList,
                                                                        Pageable pageable,
                                                                        String scope,
                                                                        String source) {
        return getRecentExecutionsForUser(userId, statusList, pageable, scope, source, null);
    }

    public Page<TriggeredTradeSetupEntity> getRecentExecutionsForUser(Long userId, List<String> statusList,
            Pageable pageable, String scope, String source, java.time.LocalDate exitedOn) {
        if (source == null || source.isBlank()) {
            return getRecentExecutionsForUser(userId, statusList, pageable, scope);
        }
        boolean appNgScope = "app-ng-subscribers".equals(scope)
                && org.com.sharekhan.appng.AppNgTrading.owns(source);
        if (userId == null && !isSimulatorDashboardScope(scope) && !appNgScope) {
            return getRecentExecutionsForUser(userId, statusList, pageable, scope);
        }

        List<String> statusNames = (statusList == null || statusList.isEmpty()
                ? Arrays.stream(TriggeredTradeStatus.values()).map(Enum::name).toList()
                : statusList.stream()
                        .map(value -> {
                            try {
                                return TriggeredTradeStatus.valueOf(value.toUpperCase()).name();
                            } catch (Exception ignored) {
                                return null;
                            }
                        })
                        .filter(Objects::nonNull)
                        .toList());
        if (statusNames.isEmpty()) {
            return Page.empty(pageable);
        }

        String normalizedScope = appNgScope ? "app-ng-subscribers" : isSimulatorDashboardScope(scope) ? "simulator"
                : isUserDashboardScope(scope) ? "user"
                : isAllDashboardScope(scope) ? "all" : "own";
        return triggeredTradeRepo.findBySourceForDashboard(
                userId,
                Broker.SIMULATOR.getDisplayName(),
                normalizedScope,
                source.trim(),
                statusNames,
                exitedOn != null,
                (exitedOn == null ? java.time.LocalDate.EPOCH : exitedOn).atStartOfDay(),
                (exitedOn == null ? java.time.LocalDate.EPOCH : exitedOn.plusDays(1)).atStartOfDay(),
                unsortedPageable(pageable));
    }

    private Pageable unsortedPageable(Pageable pageable) {
        if (pageable == null || pageable.isUnpaged()) {
            return Pageable.unpaged();
        }
        return PageRequest.of(pageable.getPageNumber(), pageable.getPageSize());
    }

    private boolean isSimulatorDashboardScope(String scope) {
        return scope != null && "simulator".equalsIgnoreCase(scope.trim());
    }

    private boolean isAllDashboardScope(String scope) {
        return scope != null && "all".equalsIgnoreCase(scope.trim());
    }

    private boolean isUserDashboardScope(String scope) {
        return scope != null && "user".equalsIgnoreCase(scope.trim());
    }

    public void subscribeForOpenTrades() {
        log.info("🚀 Starting to monitor trades...");
        // 1. Subscribe to LTP for all pending trade requests
        List<TriggerTradeRequestEntity> pendingRequests = triggerTradeRequestRepo
                .findByStatus(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION);
        log.info("📄 Found {} pending trade requests", pendingRequests.size());

        for (TriggerTradeRequestEntity request : pendingRequests) {
            try {
                Integer scripCode = request.getScripCode(); // Assuming you store this or convert symbol to code
                String feedKey = request.getExchange() + scripCode;
                boolean didSub = webSocketSubscriptionService.subscribeToScrip(feedKey);
                if (didSub) {
                    log.info("🔁 Subscribed to LTP for scrip {}", scripCode);
                } else {
                    log.debug("Already subscribed to LTP for scrip {} (ref++)", scripCode);
                }

                // Nifty strategy/position spot demand is owned by its feed lifecycle manager.
                if (request.getSpotScripCode() != null && !org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.owns(request.getSource())) {
                    ScriptMasterEntity spotScript = scriptMasterRepository.findByScripCode(request.getSpotScripCode());
                    if (spotScript != null) {
                        String spotKey = spotFeedKey(spotScript);
                        if (isSharekhanIndexSpot(spotScript)
                                ? webSocketSubscriptionService.subscribeToScripLtp(spotKey)
                                : webSocketSubscriptionService.subscribeToScrip(spotKey)) {
                            log.info("🔁 Subscribed to spot LTP for request {} on scrip {} with spot key {}", request.getId(), scripCode, spotKey);
                        } else {
                            log.debug("Already subscribed to spot LTP for request {} on scrip {} with spot key {}", request.getId(), scripCode, spotKey);
                        }
                    } else {
                        log.warn("Could not find spot script master for scrip code {} on request {}", request.getSpotScripCode(), request.getId());
                    }
                }
            } catch (Exception e) {
                log.error("❌ Failed to subscribe LTP for trade request {}", request.getId(), e);
            }
        }

        // 2. Subscribe to ACK/LTP for all active trades and interrupted exit placements
        List<TriggeredTradeSetupEntity> executedTrades = triggeredTradeRepo.findByStatus(TriggeredTradeStatus.EXECUTED);
        List<TriggeredTradeSetupEntity> targetOrders = triggeredTradeRepo.findByStatus(TriggeredTradeStatus.TARGET_ORDER_PLACED);
        List<TriggeredTradeSetupEntity> exitTriggeredTrades = triggeredTradeRepo.findByStatus(TriggeredTradeStatus.EXIT_TRIGGERED);
        java.util.Set<Long> seenTradeIds = new java.util.HashSet<>();
        List<TriggeredTradeSetupEntity> activeTrades = new java.util.ArrayList<>();

        for (TriggeredTradeSetupEntity trade : executedTrades) {
            if (trade != null && trade.getId() != null && seenTradeIds.add(trade.getId())) {
                activeTrades.add(trade);
            }
        }
        for (TriggeredTradeSetupEntity trade : targetOrders) {
            if (trade != null && trade.getId() != null && seenTradeIds.add(trade.getId())) {
                activeTrades.add(trade);
            }
        }
        for (TriggeredTradeSetupEntity trade : exitTriggeredTrades) {
            if (trade != null && trade.getId() != null && seenTradeIds.add(trade.getId())) {
                activeTrades.add(trade);
            }
        }

        for(var status:List.of(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION,
                TriggeredTradeStatus.EXIT_ORDER_PLACED,TriggeredTradeStatus.EXIT_FAILED)) {
            for(var trade:triggeredTradeRepo.findByStatus(status))
                if(trade!=null && trade.getId()!=null
                    && (status!=TriggeredTradeStatus.EXIT_FAILED || (trade.getExitOrderId()!=null && !trade.getExitOrderId().isBlank()))
                    && seenTradeIds.add(trade.getId()))activeTrades.add(trade);
        }

        if (!activeTrades.isEmpty()) {
            log.info("📄 Found {} active trades (EXECUTED/TARGET_ORDER_PLACED/EXIT_TRIGGERED) for ACK monitoring", activeTrades.size());
            for (TriggeredTradeSetupEntity tradeSetupEntity : activeTrades) {
                try {
                    Integer scripCode = tradeSetupEntity.getScripCode(); // Assuming you store this or convert symbol to code
                    String feedKey = tradeSetupEntity.getExchange() + scripCode;
                    boolean didSub = webSocketSubscriptionService.subscribeToScrip(feedKey);
                    if (didSub) {
                        log.info("🔁 Subscribed to LTP for executed scrip {}", scripCode);
                    } else {
                        log.debug("Already subscribed to LTP for executed scrip {} (ref++)", scripCode);
                    }

                    // Nifty strategy/position spot demand is owned by its feed lifecycle manager.
                    if (tradeSetupEntity.getSpotScripCode() != null && !org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.owns(tradeSetupEntity.getSource())) {
                        ScriptMasterEntity spotScript = scriptMasterRepository.findByScripCode(tradeSetupEntity.getSpotScripCode());
                        if (spotScript != null) {
                            String spotKey = spotFeedKey(spotScript);
                            if (isSharekhanIndexSpot(spotScript)
                                    ? webSocketSubscriptionService.subscribeToScripLtp(spotKey)
                                    : webSocketSubscriptionService.subscribeToScrip(spotKey)) {
                                log.info("🔁 Subscribed to spot LTP for executed trade {} on scrip {} with spot key {}", tradeSetupEntity.getId(), scripCode, spotKey);
                            } else {
                                log.debug("Already subscribed to spot LTP for executed trade {} on scrip {} with spot key {}", tradeSetupEntity.getId(), scripCode, spotKey);
                            }
                        } else {
                            log.warn("Could not find spot script master for scrip code {} on executed trade {}", tradeSetupEntity.getSpotScripCode(), tradeSetupEntity.getId());
                        }
                    }
                } catch (Exception e) {
                    log.error("❌ Failed to subscribe LTP for trade request {}", tradeSetupEntity.getId(), e);
                }
            }
            java.util.Set<Long> ackCustomers = new java.util.HashSet<>();
            for (TriggeredTradeSetupEntity tradeSetupEntity : activeTrades) {
                try {
                    BrokerContext subCtx = resolveBrokerContext(tradeSetupEntity.getBrokerCredentialsId(), tradeSetupEntity.getAppUserId());
                    if (subCtx == null) {
                        continue;
                    }
                    if ("Simulator".equalsIgnoreCase(subCtx.getBrokerName())) {
                        continue;
                    }
                    try {
                        Broker broker = Broker.fromDisplayName(subCtx.getBrokerName());
                        if (broker != Broker.SHAREKHAN) {
                            continue;
                        }
                    } catch (Exception ignore) {
                        continue;
                    }
                    if (subCtx.getCustomerId() != null && ackCustomers.add(subCtx.getCustomerId())) {
                        webSocketSubscriptionService.subscribeToAck(String.valueOf(subCtx.getCustomerId()));
                        log.info("🔔 Subscribed to ACK feed for customer {}", subCtx.getCustomerId());
                    }
                } catch (Exception ackEx) {
                    log.warn("Failed subscribing to ACK for trade {}: {}", tradeSetupEntity.getId(), ackEx.getMessage());
                }
            }
            if (ackCustomers.isEmpty()) {
                log.debug("No eligible Sharekhan customers found for ACK subscription among {} active trades", activeTrades.size());
            }
        }

        log.info("✅ Monitoring setup complete.");

    }



    /**
     * Admin helper: execute a saved TriggerTradeRequestEntity (re-use existing execute flow)
     */
    public TriggeredTradeSetupEntity executeTradeFromEntity(TriggerTradeRequestEntity requestEntity) {
        return executeTradeFromEntity(requestEntity, false);
    }

    public TriggeredTradeSetupEntity executeTradeFromEntity(TriggerTradeRequestEntity requestEntity,
                                                            boolean chaseEntryUntilExecuted) {
        return executeTradeFromEntity(requestEntity, chaseEntryUntilExecuted, false);
    }

    private TriggeredTradeSetupEntity executeTradeFromEntity(TriggerTradeRequestEntity requestEntity,
                                                            boolean chaseEntryUntilExecuted,
                                                            boolean reportSimulatorWait) {
        if (!reportSimulatorWait && requestEntity.getStatus() == TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION
                && isFundsManagedOptionRequest(requestEntity)) {
            tryPlaceBrokerSideEntryOrder(requestEntity);
            return triggeredTradeRepo.findByTriggerRequestId(requestEntity.getId()).stream().findFirst().orElse(null);
        }
        if(runCoordinator!=null && !runCoordinator.isOpen(requestEntity.getStrategyRunId())) {
            triggerTradeRequestRepository.claimIfStatusEqualsWithOutcome(requestEntity.getId(),requestEntity.getStatus().name(),TriggeredTradeStatus.CANCELLED.name(),"STRATEGY_RUN_CLOSED","No entry submitted: strategy instance is closing/closed");
            return null;
        }
        if (org.com.sharekhan.strategy.straddle.ExpiryLongStraddleStrategy.owns(requestEntity.getSource())) {
            var entryNow = LocalDateTime.now(ZoneId.of("Asia/Kolkata"));
            if (!org.com.sharekhan.strategy.straddle.ExpiryStraddleRules.entryAllowed(requestEntity.getSource(),entryNow)) return null;
        }
        requireStrategyEntryAccount(requestEntity.getAppUserId(), requestEntity.getBrokerCredentialsId(), requestEntity.getSource());
        if (isIntradayRequest(requestEntity) && !isIntradayEntryWindowOpen(requestEntity.getSource())) {
            log.info("Blocking queued intraday entry request {} after the {} IST cutoff",
                    requestEntity != null ? requestEntity.getId() : null, INTRADAY_ENTRY_CUTOFF);
            return null;
        }
        // If the saved request is missing broker credentials, resolve a sensible default
        try {
            if (requestEntity.getBrokerCredentialsId() == null) {
                Long resolved = null;
                Long uid = requestEntity.getAppUserId();
                if (uid != null) {
                    List<BrokerCredentialsEntity> list = brokerCredentialsRepository.findByAppUserId(uid);
                    BrokerCredentialsEntity chosen = choosePreferredBrokerCredential(list);
                    if (chosen != null) {
                        resolved = chosen.getId();
                    }
                }
                if (resolved == null && uid == null) {
                    try {
                        List<BrokerCredentialsEntity> all = brokerCredentialsRepository.findAll();
                        BrokerCredentialsEntity chosen = choosePreferredBrokerCredential(all);
                        if (chosen != null) {
                            resolved = chosen.getId();
                        }
                    } catch (Exception ignore) { }
                }

                if (resolved != null) {
                    requestEntity.setBrokerCredentialsId(resolved);
                    // persist the resolution so subsequent actions don’t hit this path again
                    try { triggerTradeRequestRepository.save(requestEntity); } catch (Exception ignore) { }
                } else {
                    log.warn("No brokerCredentialsId on request {} and no suitable default could be resolved; proceeding without credentials.", requestEntity.getId());
                }
            }
        } catch (Exception e) {
            log.warn("Failed to resolve broker credentials for request {}: {}", requestEntity != null ? requestEntity.getId() : null, e.toString());
        }

        // attempt to fetch current LTP for the scrip
        Integer optionScripCode = requestEntity.getScripCode();
        Double ltp = null;
        String exchange = requestEntity.getExchange();
        boolean isMxExchange = exchange != null && exchange.equalsIgnoreCase("MX");

        var batmanPrice=batmanMarketEntry==null?java.util.OptionalDouble.empty():batmanMarketEntry.requestPrice(requestEntity);
        if(batmanPrice.isPresent())ltp=batmanPrice.getAsDouble();
        if(org.com.sharekhan.coveredcall.CoveredCallRules.owns(requestEntity.getSource())) ltp=requestEntity.getEntryPrice();
        boolean btst = org.com.sharekhan.strategy.FnoBtstRules.SOURCE.equalsIgnoreCase(requestEntity.getSource());
        if (btst) ltp = requestEntity.getEntryPrice();
        if (!isMxExchange && !btst && batmanPrice.isEmpty() && !org.com.sharekhan.coveredcall.CoveredCallRules.owns(requestEntity.getSource())) {
            ltp = resolveEntryReferencePrice(optionScripCode, "executeTradeFromEntity",
                    () -> entryQuoteWindowOpen(requestEntity.getSource()));

            if (ltp == null) {
                log.warn("Option LTP not found for scripCode {}. Skipping execution for trigger request {} this time.", optionScripCode, requestEntity.getId());
                if (reportSimulatorWait && isSimulatorBrokerRequest(requestEntity))
                    throw new EntryNotReadyException("Simulator waiting for a usable traded LTP; no order submitted.");
                if (reportSimulatorWait && isFnoOption(scriptMasterRepository.findByScripCode(optionScripCode)))
                    throw new OptionQuoteUnavailableException("No verified option premium after bounded Shoonya quote reads and exact-contract MStock lookup, or entry window elapsed; no broker order submitted.");
                return null; // Signal to the caller to skip and re-try later for equities.
            }

            if (!hasUsableTradedEntryPrice(requestEntity, ltp)) {
                log.warn("Entry delayed for trigger request {} because traded LTP {} looks like spot, not the traded option LTP. Waiting for correct option LTP.",
                        requestEntity.getId(), ltp);
                if (reportSimulatorWait && isSimulatorBrokerRequest(requestEntity))
                    throw new EntryNotReadyException("Simulator waiting for an option premium rather than a spot reference; no order submitted.");
                return null;
            }
        }

        if (ltp == null && isMxExchange) {
            Double manualEntry = requestEntity.getEntryPrice();
            if (manualEntry == null || manualEntry <= 0d) {
                log.warn("MX exchange request {} requires an entry price when LTP is unavailable. Skipping execution.", requestEntity.getId());
                return null;
            }
            ltp = manualEntry;
        }

        // Resolve flags considering legacy useSpotPrice
        boolean useSpotForEntry = Boolean.TRUE.equals(requestEntity.getUseSpotForEntry()) 
                || (requestEntity.getUseSpotForEntry() == null && Boolean.TRUE.equals(requestEntity.getUseSpotPrice()));
        
        boolean useSpotForSl = Boolean.TRUE.equals(requestEntity.getUseSpotForSl()) 
                || (requestEntity.getUseSpotForSl() == null && Boolean.TRUE.equals(requestEntity.getUseSpotPrice()));
        
        boolean useSpotForTarget = Boolean.TRUE.equals(requestEntity.getUseSpotForTarget()) 
                || (requestEntity.getUseSpotForTarget() == null && Boolean.TRUE.equals(requestEntity.getUseSpotPrice()));

        if (requestEntity.getSource() != null && (requestEntity.getSource().contains("STOCK_0925_MOVER_ATR_BREAKOUT")
                || requestEntity.getSource().contains("FNO_0925_MOVER_ATR_BREAKOUT"))) {
            log.info("MOVER_ENTRY_READINESS | triggerId={} | userId={} | brokerCredentialsId={} | checkedAt={} | requestCreatedAt={} | ltp={} | entry={} | useSpotForEntry={}",
                    requestEntity.getId(), requestEntity.getAppUserId(), requestEntity.getBrokerCredentialsId(),
                    LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")), requestEntity.getCreatedAt(),
                    ltp, requestEntity.getEntryPrice(), useSpotForEntry);
        }

        // The simulator fills immediately at the price passed to placeOrder.  It
        // must retain the directional trigger: BUY above, cash SELL below. A
        // direct/replayed call cannot authorize an entry on the wrong side.
        // Real brokers can hold a trigger order themselves; the simulator cannot.
        if (isSimulatorBrokerRequest(requestEntity)
                && batmanPrice.isEmpty()
                && !org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(requestEntity.getSource())
                && !org.com.sharekhan.strategy.mcx.NaturalGasAveragingStrategy.SOURCE.equalsIgnoreCase(requestEntity.getSource())
                && !chaseEntryUntilExecuted
                && !useSpotForEntry
                && requestEntity.getEntryPrice() != null
                && (TradeSide.isShort(requestEntity)
                    ? ltp - 0.000001d > requestEntity.getEntryPrice()
                    : ltp + 0.000001d < requestEntity.getEntryPrice())) {
            String side = TradeSide.isShort(requestEntity) ? "sell" : "buy";
            log.info("Simulator entry request {} remains pending: traded LTP {} has not reached {} trigger {}.",
                    requestEntity.getId(), formatPrice(ltp), side, formatPrice(requestEntity.getEntryPrice()));
            if (reportSimulatorWait)
                throw new EntryNotReadyException("Simulator waiting for traded LTP to reach the " + side + " trigger; no order submitted.");
            return null;
        }

        // build a temporary TriggeredTradeSetupEntity from the saved request so we can reuse the execute(...) method
        TriggeredTradeSetupEntity temp = new TriggeredTradeSetupEntity();
        temp.setTriggerRequestId(requestEntity.getId());
        temp.setScripCode(requestEntity.getScripCode());
        temp.setBrokerCredentialsId(requestEntity.getBrokerCredentialsId());
        temp.setAppUserId(requestEntity.getAppUserId());
        temp.setExchange(requestEntity.getExchange());
        temp.setSymbol(requestEntity.getSymbol());
        // Quantity in TriggeredTradeSetupEntity is Long; copy directly from request
        if (requestEntity.getQuantity() != null) {
            temp.setQuantity(requestEntity.getQuantity());
        }
        temp.setLots(requestEntity.getLots()); // Pass lots
        temp.setTslEnabled(resolveTslEnabled(requestEntity.getTslEnabled(), requestEntity.getSource(), requestEntity.getLots(),
                requestEntity.getTarget2(), requestEntity.getTarget3()));
        temp.setInstrumentType(requestEntity.getInstrumentType());
        temp.setStrikePrice(requestEntity.getStrikePrice());
        temp.setOptionType(requestEntity.getOptionType());
        temp.setExpiry(requestEntity.getExpiry());
        temp.setIntraday(requestEntity.getIntraday());
        temp.setEntryPrice(requestEntity.getEntryPrice());
        temp.setStopLoss(requestEntity.getStopLoss());
        temp.setTarget1(requestEntity.getTarget1());
        temp.setTarget2(requestEntity.getTarget2());
        temp.setTarget3(requestEntity.getTarget3());
        temp.setTrailingSl(requestEntity.getTrailingSl());
        temp.setComment(requestEntity.getComment());
        temp.setStrategyDecision(requestEntity.getStrategyDecision());
        temp.setExecutionSettings(requestEntity.getExecutionSettings()==null ? null : requestEntity.getExecutionSettings().copy());
        temp.setSource(requestEntity.getSource()); temp.setEntryAction(requestEntity.getEntryAction());
        temp.setStrategyRunId(requestEntity.getStrategyRunId());
        // This value decides whether Sharekhan submits the documented BKT
        // BIGTRADEPLUS payload or the normal INVESTMENT order.  Retain it when
        // converting a persisted price-trigger request into a broker trade.
        temp.setBrokerProductType(requestEntity.getBrokerProductType());
        
        temp.setUseSpotForEntry(useSpotForEntry);
        temp.setUseSpotForSl(useSpotForSl);
        temp.setUseSpotForTarget(useSpotForTarget);
        temp.setUseSpotPrice(requestEntity.getUseSpotPrice()); // Copy legacy flag

        temp.setSpotScripCode(requestEntity.getSpotScripCode());
        temp.setGapProtectionEnabled(requestEntity.getGapProtectionEnabled());
        temp.setGapDayOpen(requestEntity.getGapDayOpen());
        temp.setGapPreviousClose(requestEntity.getGapPreviousClose());
        temp.setGapStopLoss(requestEntity.getGapStopLoss());
        temp.setGapReentryCount(requestEntity.getGapReentryCount());

        // run execution using the converted entity
        final double executionLtp = ltp;
        String requestLockKey = buildEntryLockKey(requestEntity);
        try {
            return orderPlacementGuard.withLock(requestLockKey, ORDER_LOCK_TIMEOUT,
                    () -> entryQuoteWindowOpen(requestEntity.getSource())
                            ? execute(temp, executionLtp, java.time.LocalDateTime.now(), chaseEntryUntilExecuted) : null);
        } catch (OrderPlacementGuard.LockAcquisitionException e) {
            log.warn("⚠️ Duplicate entry placement prevented for request {} (symbol={}): {}",
                    requestEntity != null ? requestEntity.getId() : null,
                    requestEntity != null ? requestEntity.getSymbol() : "N/A",
                    e.getMessage());
            return null;
        }
    }

    private static boolean isMoverSource(String source) {
        return source != null && (source.contains("STOCK_0925_MOVER_ATR_BREAKOUT")
                || source.contains("FNO_0925_MOVER_ATR_BREAKOUT"));
    }

    private void requireStrategyEntryAccount(Long user, Long broker, String source) {
        if (onboardingAccess == null) return;
        if (org.com.sharekhan.strategy.FnoBtstRules.SOURCE.equalsIgnoreCase(source))
            onboardingAccess.requireBtstAccount(user, broker);
        else onboardingAccess.requireOnboardedReady(user, broker);
    }

    private boolean entryQuoteWindowOpen(String source) {
        if (org.com.sharekhan.strategy.FnoBtstRules.SOURCE.equalsIgnoreCase(source))
            return org.com.sharekhan.strategy.FnoBtstRules.entryWindow(LocalDateTime.now(entryClock).toLocalTime());
        if (org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(source))
            return org.com.sharekhan.strategy.adxdmi.AdxDmiEntryAdmission.entryWindow(LocalDateTime.now(entryClock));
        if (org.com.sharekhan.strategy.mcx.NaturalGasSession.owns(source))
            return org.com.sharekhan.strategy.mcx.NaturalGasSession.entryAllowed(LocalDateTime.now(entryClock));
        return !org.com.sharekhan.strategy.straddle.ExpiryLongStraddleStrategy.owns(source)
                || org.com.sharekhan.strategy.straddle.ExpiryStraddleRules.entryAllowed(source,
                        LocalDateTime.now(ZoneId.of("Asia/Kolkata")));
    }

    private static class OptionQuoteUnavailableException extends InvalidTradeRequestException {
        OptionQuoteUnavailableException(String message) { super(message); }
    }

    private boolean isSimulatorBrokerRequest(TriggerTradeRequestEntity requestEntity) {
        if (requestEntity == null || requestEntity.getBrokerCredentialsId() == null) {
            return false;
        }
        return brokerCredentialsRepository.findById(requestEntity.getBrokerCredentialsId())
                .map(credentials -> Broker.SIMULATOR.getDisplayName().equalsIgnoreCase(credentials.getBrokerName()))
                .orElse(false);
    }

    private Double fetchLtpViaMStockFallback(Integer scripCode, String context) {
        if (scripCode == null) {
            return null;
        }
        try {
            ScriptMasterEntity script = scriptMasterRepository.findByScripCode(scripCode);
            if (script == null) {
                log.debug("[{}] No script master row found for scrip {} while attempting MStock LTP fallback.", context, scripCode);
                return null;
            }
            Optional<String> instrumentKeyOpt = mStockInstrumentResolver.resolveInstrumentKey(script);
            if (instrumentKeyOpt.isEmpty()) {
                log.warn("[{}] Unable to resolve MStock instrument key for scrip {} (symbol={}, exchange={}) during fallback LTP fetch.", context, scripCode, script.getTradingSymbol(), script.getExchange());
                return null;
            }
            String instrumentKey = instrumentKeyOpt.get();
            log.debug("[{}] Attempting MStock LTP fetch for instrument {} (scrip {}).", context, instrumentKey, scripCode);
            Map<String, Object> payload = isFnoOption(script)
                    ? mStockLtpService.fetchLtpForInstrumentReadOnly(instrumentKey)
                    : mStockLtpService.fetchLtpForInstrument(instrumentKey);
            if (payload == null) {
                log.warn("[{}] MStock LTP API returned null data for instrument {} (scrip {}).", context, instrumentKey, scripCode);
                return null;
            }
            Object returnedToken = payload.get("instrument_token");
            if (isFnoOption(script) && !matchesRequestedOptionToken(script, returnedToken)) {
                String details = String.format(Locale.ROOT,
                        "provider=MSTOCK; requestedScrip=%s; requestedInstrument=%s; returnedInstrumentToken=%s; payload=%s",
                        script.getScripCode(), instrumentKey, returnedToken, payload);
                log.error("OPTION_QUOTE_IDENTITY_MISMATCH | context={} | {}", context, details);
                recordOptionQuoteAudit(script, context, "REJECTED", "OPTION_QUOTE_IDENTITY_MISMATCH", null, details);
                return null;
            }
            Object lastPriceObj = payload.get("last_price");
            if (lastPriceObj instanceof Number number) {
                double fetchedLtp = number.doubleValue();
                if (!isUsableMarketPrice(fetchedLtp)) return null;
                ltpCacheService.updateLtp(scripCode, fetchedLtp);
                log.info("[{}] Fetched verified LTP {} via MStock for scrip {} (instrument={}, returnedToken={}).",
                        context, fetchedLtp, scripCode, instrumentKey, returnedToken);
                return fetchedLtp;
            }
            log.warn("[{}] MStock LTP API returned missing last_price for instrument {} (scrip {}). Payload={}", context, instrumentKey, scripCode, payload);
        } catch (Exception ex) {
            log.warn("[{}] Failed to fetch fallback LTP from MStock for scrip {}: {}", context, scripCode, ex.getMessage());
            log.debug("[{}] MStock fallback stacktrace", context, ex);
        }
        return null;
    }

    private boolean matchesRequestedOptionToken(ScriptMasterEntity script, Object returnedToken) {
        if (script == null || script.getScripCode() == null || !(returnedToken instanceof Number number)) {
            return false;
        }
        return number.longValue() == script.getScripCode().longValue();
    }

    private String buildEntryLockKey(TriggerTradeRequestEntity request) {
        if (request == null) {
            return "ENTRY:REQ:NULL";
        }
        if (request.getId() != null) {
            return "ENTRY:REQ:" + request.getId();
        }
        return "ENTRY:REQ:" +
                Objects.toString(request.getAppUserId(), "NA") + ":" +
                Objects.toString(request.getSymbol(), "NA") + ":" +
                Objects.toString(request.getStrikePrice(), "NA") + ":" +
                Objects.toString(request.getOptionType(), "NA");
    }

    private String buildEntryLockKey(TriggeredTradeSetupEntity trade) {
        if (trade == null) {
            return "ENTRY:TRADE:NULL";
        }
        // A BIGTRADEPLUS strategy intentionally creates three independent
        // brackets for the same cash symbol.  While converting each persisted
        // request into a temporary trade, retain that request's lock identity;
        // otherwise all three legs collapse onto the generic symbol lock and
        // two are incorrectly discarded as duplicate entries.
        if ("BIGTRADEPLUS".equalsIgnoreCase(trade.getBrokerProductType())
                && trade.getTriggerRequestId() != null) {
            return "ENTRY:REQ:" + trade.getTriggerRequestId();
        }
        if (trade.getId() != null) {
            return "ENTRY:TRADE:" + trade.getId();
        }
        if (trade.getOrderId() != null && !trade.getOrderId().isBlank()) {
            return "ENTRY:ORDER:" + trade.getOrderId();
        }
        return "ENTRY:TRADE:" +
                Objects.toString(trade.getAppUserId(), "NA") + ":" +
                Objects.toString(trade.getSymbol(), "NA") + ":" +
                Objects.toString(trade.getStrikePrice(), "NA") + ":" +
                Objects.toString(trade.getOptionType(), "NA");
    }

    private String buildExitLockKey(TriggeredTradeSetupEntity trade) {
        if (trade == null) {
            return "EXIT:TRADE:NULL";
        }
        if (trade.getId() != null) {
            return "EXIT:TRADE:" + trade.getId();
        }
        if (trade.getExitOrderId() != null && !trade.getExitOrderId().isBlank()) {
            return "EXIT:ORDER:" + trade.getExitOrderId();
        }
        return "EXIT:TRADE:" +
                Objects.toString(trade.getAppUserId(), "NA") + ":" +
                Objects.toString(trade.getSymbol(), "NA") + ":" +
                Objects.toString(trade.getStrikePrice(), "NA") + ":" +
                Objects.toString(trade.getOptionType(), "NA");
    }

    private boolean isBrokerContextUsable(BrokerContext ctx) {
        if (ctx == null || ctx.getBrokerName() == null) {
            return false;
        }
        try {
            Broker broker = Broker.fromDisplayName(ctx.getBrokerName());
            if (broker == Broker.SIMULATOR) {
                return true;
            }
            if (broker == Broker.DHAN) {
                return ctx.getBrokerCredentialsId() != null && ctx.getClientCode() != null && !ctx.getClientCode().isBlank();
            }
            if (ctx.getApiKey() == null) {
                return false;
            }
            return broker != Broker.SHAREKHAN || ctx.getCustomerId() != null;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------- Broker context resolution ----------------
    @org.springframework.beans.factory.annotation.Autowired
    private org.com.sharekhan.onboarding.UserTradingAccess onboardingAccess;

    private BrokerContext resolveBrokerContext(Long brokerCredentialsId, Long appUserId) {
        try {
            org.com.sharekhan.entity.BrokerCredentialsEntity chosen = null;
            if (brokerCredentialsId != null) {
                chosen = brokerCredentialsRepository.findById(brokerCredentialsId).orElse(null);
            }
            if (brokerCredentialsId != null && (chosen == null || (appUserId != null && !appUserId.equals(chosen.getAppUserId())))) return null;
            if (chosen == null && appUserId != null) {
                java.util.List<org.com.sharekhan.entity.BrokerCredentialsEntity> list = brokerCredentialsRepository.findByAppUserId(appUserId);
                chosen = choosePreferredBrokerCredential(list);
            }
            if (chosen == null && appUserId != null) return null;
            if (chosen == null) {
                java.util.List<org.com.sharekhan.entity.BrokerCredentialsEntity> all = brokerCredentialsRepository.findAll();
                chosen = choosePreferredBrokerCredential(all);
            }
            if (chosen == null) return null;

            Long customerId = chosen.getCustomerId();
            String apiKey = null;
            String clientCode = null;
            try { apiKey = cryptoService.decrypt(chosen.getApiKey()); } catch (Exception e) { apiKey = chosen.getApiKey(); }
            try { clientCode = cryptoService.decrypt(chosen.getClientCode()); } catch (Exception e) { clientCode = chosen.getClientCode(); }
            return new BrokerContext(customerId, apiKey, clientCode, chosen.getBrokerName(), chosen.getId());
        } catch (Exception e) {
            log.warn("Failed to resolve broker context: {}", e.toString());
            return null;
        }
    }

    private BrokerCredentialsEntity choosePreferredBrokerCredential(List<BrokerCredentialsEntity> credentials) {
        if (credentials == null || credentials.isEmpty()) {
            return null;
        }
        BrokerCredentialsEntity defaultOrderBroker = credentials.stream()
                .filter(this::isActiveCredential)
                .filter(this::isOrderRoutingEnabled)
                .filter(credential -> Boolean.TRUE.equals(credential.getDefaultForOrders()))
                .findFirst()
                .orElse(null);
        if (defaultOrderBroker != null) {
            return defaultOrderBroker;
        }
        BrokerCredentialsEntity activeSharekhan = firstCredential(credentials, Broker.SHAREKHAN, true);
        if (activeSharekhan != null) {
            return activeSharekhan;
        }
        BrokerCredentialsEntity anySharekhan = firstCredential(credentials, Broker.SHAREKHAN, false);
        if (anySharekhan != null) {
            return anySharekhan;
        }
        for (BrokerCredentialsEntity credential : credentials) {
            if (credential != null && Boolean.TRUE.equals(credential.getActive())) {
                return credential;
            }
        }
        return credentials.stream().filter(Objects::nonNull).findFirst().orElse(null);
    }

    private BrokerCredentialsEntity firstCredential(List<BrokerCredentialsEntity> credentials,
                                                    Broker broker,
                                                    boolean activeOnly) {
        for (BrokerCredentialsEntity credential : credentials) {
            if (credential == null || credential.getBrokerName() == null) {
                continue;
            }
            if (credential.getBrokerName().equalsIgnoreCase(broker.getDisplayName())
                    && (!activeOnly || Boolean.TRUE.equals(credential.getActive()))) {
                return credential;
            }
        }
        return null;
    }

    private boolean isActiveCredential(BrokerCredentialsEntity credential) {
        return credential != null && !Boolean.FALSE.equals(credential.getActive());
    }

    private boolean isOrderRoutingEnabled(BrokerCredentialsEntity credential) {
        if (!isActiveCredential(credential)) {
            return false;
        }
        if (credential.getTradingEnabled() != null) {
            return credential.getTradingEnabled();
        }
        try {
            Broker broker = Broker.fromDisplayName(credential.getBrokerName());
            return broker == Broker.SHAREKHAN || broker == Broker.SIMULATOR;
        } catch (Exception e) {
            return false;
        }
    }
}
