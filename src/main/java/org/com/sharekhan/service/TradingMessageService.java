package org.com.sharekhan.service;

import org.com.sharekhan.dto.TriggerRequest;
import org.com.sharekhan.dto.StockAtrTradeRequest;
import org.com.sharekhan.dto.CloseTradesRequest;
import org.com.sharekhan.dto.CloseTradesResponse;
import org.com.sharekhan.parser.*;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.entity.TriggerTradeRequestEntity;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.repository.TriggerTradeRequestRepository;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class TradingMessageService {

    @Autowired
    private TradeExecutionService tradingExecutorService;

    @Autowired
    private BrokerRoutingService brokerRoutingService;

    @Autowired
    private UserConfigService userConfigService;

    @Autowired(required = false)
    private TelegramNotificationService telegramNotificationService;

    @Autowired
    private TriggerTradeRequestRepository triggerTradeRequestRepository;

    @Autowired
    private TriggeredTradeSetupRepository triggeredTradeSetupRepository;

    @Autowired
    private TradeCloseService tradeCloseService;

    @Autowired
    private StockAtrTradeService stockAtrTradeService;

    @Autowired
    private ScriptMasterRepository scriptMasterRepository;

    private final TradingSignalParser parserChain = new ParserChain(
            new StockAtrSignalParser(),
            new SpotTelegramSignalParser(),
            new TelegramSignalParser(),
            new WhatsappSignalParser(),
            new AartiSignalParser(),
            new SharekhanSignalParser()
    );

    // Simple in-memory dedupe store to prevent duplicate processing of the same Telegram message
    // key: uniqueId (e.g., "telegram:<chatId>:<messageId>") -> timestamp millis when processed
    private final ConcurrentMap<String, Long> processedMessageIds = new ConcurrentHashMap<>();
    private static final long DEDUPE_TTL_MS = 5 * 60 * 1000L; // keep dedupe keys for 5 minutes
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter CONTRACT_EXPIRY_FORMAT = DateTimeFormatter
            .ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT);
    private static final double INVALID_OPTION_TARGET_FALLBACK_GAIN_PERCENT = 10.0d;
    private static final double OPTION_PRICE_TICK = 0.05d;

    // Covers concurrent webhook deliveries on this application instance. The database check below
    // remains the durable guard across restarts and deployments.
    private final Set<String> acceptedStockBazaariSignals = ConcurrentHashMap.newKeySet();

    // Scheduled cleanup to prune old entries
    @Scheduled(fixedDelay = 60_000)
    public void cleanupProcessedMessageIds() {
        long cutoff = System.currentTimeMillis() - DEDUPE_TTL_MS;
        List<String> toRemove = processedMessageIds.entrySet().stream()
                .filter(e -> e.getValue() < cutoff)
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());
        toRemove.forEach(processedMessageIds::remove);
    }

    /**
     * Backwards-compatible handler (no unique id). This will always attempt parsing.
     */
    public void handleRawMessage(String message, String source) {
        handleRawMessage(message, source, null);
    }

    /**
     * Primary handler that supports optional uniqueId for idempotency.
     * uniqueId should be of form: "telegram:<chatId>:<messageId>". If provided,
     * duplicate messages within a short TTL will be ignored.
     */
    public void handleRawMessage(String message, String source, String uniqueId) {
        if (uniqueId != null) {
            long now = System.currentTimeMillis();
            Long prev = processedMessageIds.putIfAbsent(uniqueId, now);
            if (prev != null) {
                // already processed recently
                long age = now - prev;
                if (age <= DEDUPE_TTL_MS) {
                    System.out.println("⏭️ Duplicate message ignored for uniqueId=" + uniqueId + " ageMs=" + age);
                    return;
                } else {
                    // stale entry, replace
                    processedMessageIds.replace(uniqueId, prev, now);
                }
            }
        }

        if (handleSharekhanUpdateClose(message, uniqueId)) {
            return;
        }

        Map<String, Object> parsed = parserChain.parse(message);
        if (parsed != null) {
            System.out.println("✅ Parsed message: " + parsed);
            if (Boolean.TRUE.equals(parsed.get("stockAtrTrade"))) {
                boolean handled = handleStockAtrMessage(parsed);
                System.out.println((handled ? "✅ ATR stock message handled" : "⚠️ ATR stock message skipped")
                        + (uniqueId != null ? " (uid=" + uniqueId + ")" : ""));
                return;
            }
            TriggerRequest base = mapToTriggerRequest(parsed);
            // Provider templates identify their own source. Preserve that
            // identity even when Telegram supplies a channel/display name.
            if (source != null && !isProviderSource(parsed.get("source"))) {
                base.setSource(source);
            }

            // Place order for eligible broker credentials: create a separate request per broker credentials row
            try {
                if (parsed.get("expiryMonth") instanceof Integer month) {
                    Integer year = (Integer) parsed.get("expiryYear");
                    if (!resolveListedExpiry(base, month, year, LocalDate.now(MARKET_ZONE))) {
                        System.err.println("No eligible listed monthly option expiry for " + base.getInstrument()
                                + " " + base.getOptionType() + " in month " + month
                                + (year == null ? "" : "/" + year));
                        return;
                    }
                }
                if (isSameDayStockBazaariDuplicate(base)) {
                    System.out.println("⏭️ Skipping duplicate StockBazaari signal for all users: "
                            + base.getInstrument() + " " + base.getOptionType());
                    return;
                }
                placeForEligibleBrokerCredentials(base);
            } catch (Exception e) {
                System.err.println("Failed to place order for eligible broker credentials: " + e.getMessage());
            }

            // Note: Do NOT place a generic trade here without appUser context.
            // All telegram-triggered placements are handled per-user in placeForEligibleBrokerCredentials()
            System.out.println("✅ Parsed message handled" + (uniqueId != null ? " (uid=" + uniqueId + ")" : ""));
        } else {
            System.out.println("⚠️ No parser matched message" + (uniqueId != null ? " (uid=" + uniqueId + ")" : ""));
        }
    }

    boolean resolveListedExpiry(TriggerRequest request, int month, Integer year, LocalDate today) {
        int expiryYear = year == null ? today.getYear() + (month < today.getMonthValue() ? 1 : 0) : year;
        YearMonth expiryMonth = YearMonth.of(expiryYear, month);
        // Use the underlying's listed dates so a missing monthly strike cannot select a weekly series.
        Optional<LocalDate> expiry = scriptMasterRepository
                .findAllOptionExpiriesByTradingSymbolAndOptionType(request.getInstrument(), request.getOptionType())
                .stream()
                .map(TradingMessageService::parseContractExpiry)
                .filter(Objects::nonNull)
                .filter(date -> YearMonth.from(date).equals(expiryMonth) && !date.isBefore(today))
                .max(Comparator.naturalOrder());
        expiry.ifPresent(date -> request.setExpiry(date.format(CONTRACT_EXPIRY_FORMAT)));
        return expiry.isPresent();
    }

    private static LocalDate parseContractExpiry(String expiry) {
        try {
            return LocalDate.parse(expiry, CONTRACT_EXPIRY_FORMAT);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private boolean handleStockAtrMessage(Map<String, Object> parsed) {
        StockAtrTradeRequest request = new StockAtrTradeRequest();
        request.setStock((String) parsed.get("stock"));
        request.setEntryPrice(parseDouble(parsed.get("entry")));
        Object direction = parsed.get("direction");
        if (direction != null) {
            request.setDirection(direction.toString());
        }
        Object quantity = parsed.get("quantity");
        if (quantity instanceof Number num) {
            request.setLots(num.intValue());
        } else if (quantity != null) {
            try {
                request.setLots(Integer.parseInt(quantity.toString()));
            } catch (NumberFormatException ignored) {
            }
        }
        Object expiryMonth = parsed.get("expiryMonth");
        if (expiryMonth instanceof Number num) {
            request.setExpiryMonth(num.intValue());
        } else if (expiryMonth != null) {
            try {
                request.setExpiryMonth(Integer.parseInt(expiryMonth.toString()));
            } catch (NumberFormatException ignored) {
            }
        }
        request.setIntraday(true);
        Object parsedSource = parsed.get("source");
        request.setSource(parsedSource != null ? parsedSource.toString() : "atr-signal");

        try {
            TriggerRequest triggerRequest = stockAtrTradeService.buildTriggerRequest(request);
            placeForEligibleBrokerCredentials(triggerRequest);
            return true;
        } catch (IllegalArgumentException e) {
            System.err.println("ATR stock signal skipped: " + e.getMessage());
            notifyStockAtrFailure(request, e.getMessage());
        } catch (Exception e) {
            System.err.println("ATR stock signal failed: " + e.getMessage());
            notifyStockAtrFailure(request, e.getMessage());
        }
        return false;
    }

    private void notifyStockAtrFailure(StockAtrTradeRequest request, String reason) {
        if (telegramNotificationService == null) {
            return;
        }
        try {
            telegramNotificationService.sendTradeMessage(
                    "ATR Stock Signal Skipped",
                    "Stock: " + (request != null ? request.getStock() : null)
                            + "\nDirection: " + (request != null ? request.getDirection() : null)
                            + "\nEntry: " + (request != null ? request.getEntryPrice() : null)
                            + "\nReason: " + reason
            );
        } catch (Exception ignored) {}
    }

    private boolean handleSharekhanUpdateClose(String message, String uniqueId) {
        Optional<CloseTradesRequest> closeRequestOpt = extractUpdateCloseRequest(message);
        if (closeRequestOpt.isEmpty()) {
            return false;
        }

        CloseTradesRequest closeRequest = closeRequestOpt.get();
        try {
            closeRequest.setReason("Sharekhan UPDATE notification");
            closeRequest.setSource("Sharekhan");
            CloseTradesResponse response = tradeCloseService.closeAllByContract(closeRequest);
            System.out.println("✅ Sharekhan UPDATE close handled for " + closeRequest.getInstrument() + " response=" + response);
            notifyCloseUpdate(response, uniqueId);
        } catch (Exception e) {
            System.err.println("Failed handling Sharekhan UPDATE close for " + closeRequest.getInstrument() + ": " + e.getMessage());
            if (telegramNotificationService != null) {
                try {
                    telegramNotificationService.sendTradeMessage(
                            "Sharekhan UPDATE Close Failed",
                            "Instrument: " + closeRequest.getInstrument()
                                    + "\nOption: " + closeRequest.getOptionType()
                                    + "\nStrike: " + closeRequest.getStrikePrice()
                                    + "\nExpiry: " + closeRequest.getExpiry()
                                    + "\nReason: " + e.getMessage()
                    );
                } catch (Exception ignored) {}
            }
        }
        return true;
    }

    private Optional<CloseTradesRequest> extractUpdateCloseRequest(String message) {
        if (message == null || message.isBlank()) {
            return Optional.empty();
        }

        String upper = message.toUpperCase(Locale.ROOT);
        boolean updateIntent = Pattern.compile("\\bACTION\\s*[=:]\\s*UPDATE\\b", Pattern.CASE_INSENSITIVE)
                .matcher(message)
                .find()
                || upper.startsWith("UPDATE")
                || upper.contains("SHAREKHAN UPDATE")
                || upper.contains("UPDATE NOTIFICATION");

        if (!updateIntent) {
            return Optional.empty();
        }

        return extractKeyValueUpdateContract(message)
                .or(() -> extractPlainUpdateContract(message));
    }

    private Optional<CloseTradesRequest> extractKeyValueUpdateContract(String message) {
        Map<String, String> data = new HashMap<>();
        Matcher matcher = Pattern.compile("\\b([A-Za-z][A-Za-z0-9_]*)\\s*[=:]\\s*([^,}\\n]+)")
                .matcher(message);
        while (matcher.find()) {
            data.put(matcher.group(1).trim().toLowerCase(Locale.ROOT), matcher.group(2).trim());
        }

        String symbol = firstPresent(data, "symbol", "instrument", "tradingsymbol");
        String optionType = firstPresent(data, "optiontype", "option", "type");
        String strike = firstPresent(data, "strike", "strikeprice");
        String expiry = firstPresent(data, "expiry", "expirydate");
        if (symbol == null || optionType == null || strike == null || expiry == null) {
            return Optional.empty();
        }
        return buildCloseRequest(symbol, optionType, strike, expiry);
    }

    private Optional<CloseTradesRequest> extractPlainUpdateContract(String message) {
        String normalized = message
                .replaceAll("(?i)\\bSHAREKHAN\\b", " ")
                .replaceAll("(?i)\\bSIGNAL\\b", " ")
                .replaceAll("(?i)\\bNOTIFICATION\\b", " ")
                .replaceAll("(?i)\\bACTION\\b", " ")
                .replaceAll("(?i)\\bUPDATE\\b", " ")
                .replaceAll("[{}=,:]", " ")
                .replaceAll("\\s+", " ")
                .trim();

        Matcher matcher = Pattern.compile("\\b([A-Z][A-Z0-9_\\-]*)\\s+(CE|PE|CALL|PUT)\\s+([0-9]+(?:\\.[0-9]+)?)\\s+(.+)$",
                Pattern.CASE_INSENSITIVE).matcher(normalized);
        if (!matcher.find()) {
            return Optional.empty();
        }

        String expiry = matcher.group(4).trim();
        expiry = expiry.replaceAll("(?i)\\b(close|exit|square|off|now|trade|trades)\\b", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return buildCloseRequest(matcher.group(1), matcher.group(2), matcher.group(3), expiry);
    }

    private Optional<CloseTradesRequest> buildCloseRequest(String symbol, String optionType, String strike, String expiry) {
        try {
            CloseTradesRequest request = new CloseTradesRequest();
            request.setInstrument(symbol.trim().toUpperCase(Locale.ROOT));
            String normalizedOption = optionType.trim().toUpperCase(Locale.ROOT);
            if ("CALL".equals(normalizedOption)) {
                normalizedOption = "CE";
            } else if ("PUT".equals(normalizedOption)) {
                normalizedOption = "PE";
            }
            request.setOptionType(normalizedOption);
            request.setStrikePrice(Double.parseDouble(strike.trim()));
            request.setExpiry(expiry.trim());
            return Optional.of(request);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private String firstPresent(Map<String, String> data, String... keys) {
        for (String key : keys) {
            String value = data.get(key);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private void notifyCloseUpdate(CloseTradesResponse response, String uniqueId) {
        if (telegramNotificationService == null || response == null) {
            return;
        }
        try {
            String body = "Instrument: " + response.getInstrument() + "\n"
                    + "Option: " + response.getOptionType() + "\n"
                    + "Strike: " + response.getStrikePrice() + "\n"
                    + "Expiry: " + response.getExpiry() + "\n"
                    + "Pending requests cancelled: " + response.getCancelledRequests() + "\n"
                    + "Executed trades square-off initiated: " + response.getSquareOffInitiated() + "\n"
                    + "Skipped: " + response.getSkipped() + "\n"
                    + "Errors: " + response.getErrors()
                    + (uniqueId != null ? "\nUpdate: " + uniqueId : "");
            telegramNotificationService.sendTradeMessage("Sharekhan UPDATE Close Triggered", body);
        } catch (Exception ignored) {}
    }

    private boolean isDuplicateTrade(TriggerRequest req, Long appUserId, Long brokerCredentialsId) {
        if (!isDuplicateProtectedSource(req.getSource())) {
            return false;
        }

        Double requestedStrike = req.getStrikePrice();
        String requestedOptionType = normalizeOption(req.getOptionType());

        List<TriggerTradeRequestEntity> pendingRequests =
                triggerTradeRequestRepository.findBySymbolAndAppUserIdAndStatus(
                        req.getInstrument(),
                        appUserId,
                        TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION
                );

        if (pendingRequests != null && pendingRequests.stream()
                .filter(p -> sameBrokerCredential(p.getBrokerCredentialsId(), brokerCredentialsId))
                .anyMatch(p -> matchesContract(requestedStrike, requestedOptionType,
                        p.getStrikePrice(), p.getOptionType()))) {
            return true;
        }

        List<TriggeredTradeSetupEntity> activeTrades = triggeredTradeSetupRepository
                .findBySymbolAndAppUserIdAndStatusIn(
                        req.getInstrument(),
                        appUserId,
                        List.of(
                                TriggeredTradeStatus.EXECUTED,
                                TriggeredTradeStatus.TARGET_ORDER_PLACED,
                                TriggeredTradeStatus.EXIT_ORDER_PLACED
                        )
                );

        return activeTrades != null && activeTrades.stream()
                .filter(t -> sameBrokerCredential(t.getBrokerCredentialsId(), brokerCredentialsId))
                .anyMatch(t -> matchesContract(requestedStrike, requestedOptionType,
                        t.getStrikePrice(), t.getOptionType()));
    }

    /**
     * StockBazaari repeats must never fan out to any user on the same IST trading day.
     * The provider-level signal identity intentionally excludes strike and expiry: a refreshed
     * contract for the same underlying and direction is still a repeat of the original call.
     */
    private boolean isSameDayStockBazaariDuplicate(TriggerRequest request) {
        if (request == null || !"StockBazaari".equalsIgnoreCase(request.getSource())
                || !hasText(request.getInstrument()) || !hasText(request.getOptionType())) {
            return false;
        }

        LocalDate day = LocalDate.now(MARKET_ZONE);
        String symbol = request.getInstrument().trim().toUpperCase(Locale.ROOT);
        String optionType = normalizeOption(request.getOptionType());
        String key = day + "|stockbazaari|" + symbol + "|" + optionType;
        LocalDateTime start = day.atStartOfDay();

        if (triggerTradeRequestRepository.countBySourceSymbolAndOptionTypeCreatedBetween(
                "StockBazaari", symbol, optionType, start, start.plusDays(1)) > 0) {
            return true;
        }
        return !acceptedStockBazaariSignals.add(key);
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Signal providers that can send a repeated entry for the same contract.
     * Keep this list narrow so sources that intentionally support repeated
     * entries continue to retain their current behavior.
     */
    static boolean isDuplicateProtectedSource(String source) {
        return "Sharekhan".equalsIgnoreCase(source)
                || "StockBazaari".equalsIgnoreCase(source);
    }

    private boolean sameBrokerCredential(Long existingBrokerCredentialsId, Long requestedBrokerCredentialsId) {
        if (requestedBrokerCredentialsId == null) {
            return true;
        }
        return Objects.equals(existingBrokerCredentialsId, requestedBrokerCredentialsId);
    }

    private boolean matchesContract(Double reqStrike, String reqOptionType,
                                    Double entityStrike, String entityOptionType) {
        if (reqStrike == null && reqOptionType == null) {
            // For equities/indices without option legs, symbol match is enough
            return true;
        }

        if (!Objects.equals(reqStrike, entityStrike)) {
            return false;
        }

        return Objects.equals(reqOptionType, normalizeOption(entityOptionType));
    }

    private String normalizeOption(String optionType) {
        if (optionType == null) {
            return null;
        }
        String trimmed = optionType.trim();
        return trimmed.isEmpty() ? null : trimmed.toUpperCase(Locale.ROOT);
    }

    public void placeForAllSharekhanCustomers(TriggerRequest base) {
        placeForEligibleBrokerCredentials(base);
    }

    public void placeForEligibleBrokerCredentials(TriggerRequest base) {
        if (base != null && "Sharekhan".equalsIgnoreCase(base.getSource())) {
            Double sl = base.getStopLoss();
            if (sl != null && sl < 1.0d) {
                System.out.println("⏭️ Skipping Sharekhan trade due to stop loss < 1.0: SL=" + sl);
                return;
            }
        }
        List<BrokerCredentialsEntity> creds = brokerRoutingService.resolveFanOutTargets(base);
        if (creds == null || creds.isEmpty()) return;

        // Create an executor that uses virtual threads if available; otherwise fallback to cached thread pool
        ExecutorService executor = null;
        try {
            executor = createVirtualThreadExecutor();
            List<CompletableFuture<Void>> futures = new ArrayList<>();

            for (BrokerCredentialsEntity c : creds) {
                if (c == null) continue;
                // Only active credentials
                if (c.getActive() != null && !c.getActive()) continue;

                // Clone the base request so we don't share mutable state across threads/users
                TriggerRequest req = cloneRequest(base);
                // Attach broker credential id and app user id so backend uses the right token/customer when placing
                req.setBrokerCredentialsId(c.getId());
                req.setUserId(c.getAppUserId());
                canonicalizeKnownSource(req);

                if (!isSourceEnabledForUser(c.getAppUserId(), req.getSource())) {
                    notifySourceDisabled(c.getAppUserId(), req);
                    continue;
                }
                if (!applyStockBazaariEquityConfiguration(req)) {
                    continue;
                }
                applySourceDefaultLots(req);

                if (isDuplicateTrade(req, c.getAppUserId(), c.getId())) {
                    System.out.println("⏭️ Skipping duplicate trade for user #" + c.getAppUserId()
                            + " brokerCredential #" + c.getId() + " and instrument " + req.getInstrument());
                    try {
                        if (telegramNotificationService != null) {
                            String title = "Duplicate Trade Skipped";
                            String body = "Trade ignored as a similar trade is already active.\n" +
                                    "Instrument: " + (req.getInstrument()) +
                                    (req.getStrikePrice()!=null?(" "+req.getStrikePrice()):"") +
                                    (req.getOptionType()!=null?(" "+req.getOptionType()):"");
                            telegramNotificationService.sendTradeMessageForBroker(c.getAppUserId(), c.getId(), title, body);
                        }
                    } catch (Exception ignored) {}
                    continue;
                }

                // Submit placement concurrently
                CompletableFuture<Void> f = CompletableFuture.runAsync(() -> {
                    try {
                        if (Boolean.TRUE.equals(req.getQuickTrade())) {
                            tradingExecutorService.executeQuickTrade(req);
                        } else {
                            tradingExecutorService.executeTrade(req);
                        }
                    } catch (Exception ex) {
                        System.err.println("Failed to place order for broker credential id " + (c != null ? c.getId() : "null") + ": " + ex.getMessage());
                    }
                }, executor);

                futures.add(f);
            }

            // Wait for all placements to complete (join all futures)
            try {
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
            } catch (CompletionException ce) {
                // log and continue
                System.err.println("One or more order placements failed: " + ce.getMessage());
            }

        } catch (Exception e) {
            // If executor creation fails, fallback to sequential placement
            System.err.println("Executor failure - falling back to sequential placement: " + e.getMessage());
            for (BrokerCredentialsEntity c : creds) {
                try {
                    if (c == null) continue;
                    if (c.getActive() != null && !c.getActive()) continue;
                    TriggerRequest req = cloneRequest(base);
                    req.setBrokerCredentialsId(c.getId());
                    req.setUserId(c.getAppUserId());
                    canonicalizeKnownSource(req);
                    if (!isSourceEnabledForUser(c.getAppUserId(), req.getSource())) {
                        notifySourceDisabled(c.getAppUserId(), req);
                        continue;
                    }
                    if (!applyStockBazaariEquityConfiguration(req)) {
                        continue;
                    }
                    applySourceDefaultLots(req);

                    if (isDuplicateTrade(req, c.getAppUserId(), c.getId())) {
                        System.out.println("⏭️ Skipping duplicate trade for user #" + c.getAppUserId()
                                + " brokerCredential #" + c.getId() + " and instrument " + req.getInstrument());
                        try {
                            if (telegramNotificationService != null) {
                                String title = "Duplicate Trade Skipped";
                                String body = "Trade ignored as a similar trade is already active.\n" +
                                        "Instrument: " + (req.getInstrument()) +
                                        (req.getStrikePrice()!=null?(" "+req.getStrikePrice()):"") +
                                        (req.getOptionType()!=null?(" "+req.getOptionType()):"");
                                telegramNotificationService.sendTradeMessageForBroker(c.getAppUserId(), c.getId(), title, body);
                            }
                        } catch (Exception ignored) {}
                        continue;
                    }

                    if (Boolean.TRUE.equals(req.getQuickTrade())) {
                        tradingExecutorService.executeQuickTrade(req);
                    } else {
                        tradingExecutorService.executeTrade(req);
                    }
                } catch (Exception ex) {
                    System.err.println("Failed to place order for broker credential id " + (c != null ? c.getId() : "null") + ": " + ex.getMessage());
                }
            }

        } finally {
            if (executor != null) {
                shutdownExecutor(executor);
            }
        }
    }

    /**
     * A signal source is opt-in for every user.  The configuration key is the
     * source value carried by the request (for example {@code atr-signal}) and
     * its value must be a truthy boolean.  Disabled configurations are ignored
     * by UserConfigService, so they also reject the source.
     */
    public boolean isSourceEnabledForUser(Long appUserId, String source) {
        if (appUserId == null || source == null || source.isBlank()) {
            return false;
        }
        try {
            String configKey = normalizeSource(source);
            return configKey != null
                    && isTruthy(userConfigService.getConfig(appUserId, configKey, "false"));
        } catch (Exception e) {
            System.err.println("Unable to read source configuration for user #" + appUserId
                    + ", source=" + source + ": " + e.getMessage());
            return false;
        }
    }

    private boolean isTruthy(String value) {
        if (value == null) {
            return false;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "true", "1", "yes", "on" -> true;
            default -> false;
        };
    }

    private boolean isProviderSource(Object parsedSource) {
        if (parsedSource == null) {
            return false;
        }
        String source = parsedSource.toString();
        return "StockBazaari".equalsIgnoreCase(source) || "awr".equalsIgnoreCase(source);
    }

    /**
     * Applies a per-source lot default only when the signal did not specify a
     * lot count. A user can override the built-in value with the configuration
     * key {@code source_default_lots.<source>}; source names are normalized to
     * lower case so, for example, StockBazaari uses
     * {@code source_default_lots.stockbazaari}. This keeps a provider's
     * explicit "LOTS" instruction authoritative.
     */
    private void applySourceDefaultLots(TriggerRequest request) {
        if (request == null || hasPositiveLots(request)) {
            return;
        }

        String normalizedSource = normalizeSource(request.getSource());
        if (normalizedSource == null) {
            return;
        }

        int defaultLots = "stockbazaari".equals(normalizedSource) ? 3 : -1;
        try {
            String configuredLots = userConfigService.getConfig(
                    request.getUserId(), "source_default_lots." + normalizedSource, null);
            int parsedLots = parsePositiveInt(configuredLots);
            if (parsedLots > 0) {
                defaultLots = parsedLots;
            }
        } catch (Exception e) {
            System.err.println("Unable to read source lot configuration for user #" + request.getUserId()
                    + ", source=" + request.getSource() + ": " + e.getMessage());
        }

        if (defaultLots > 0) {
            request.setQuantity(defaultLots);
            request.setLots(defaultLots);
        }
    }

    /**
     * Equity calls are intentionally a separate opt-in from StockBazaari's
     * option calls. The configured amount is converted to whole NSE shares at
     * the provider's trigger price, so no equity trade can use option lots or
     * the generic risk-sizing defaults.
     */
    private boolean applyStockBazaariEquityConfiguration(TriggerRequest request) {
        if (!isStockBazaariEquity(request)) {
            return true;
        }

        // API integrations identify cash equities as NSE/BSE, while the
        // script-master/execution layer uses NC/BC for those same segments.
        request.setExchange("BSE".equalsIgnoreCase(request.getExchange()) ? "BC" : "NC");

        Long userId = request.getUserId();
        boolean enabled;
        int amount;
        try {
            enabled = isTruthy(userConfigService.getConfig(userId, "stockbazaari.equity_enabled", "false"));
            amount = parsePositiveInt(userConfigService.getConfig(userId, "stockbazaari.equity_amount", null));
        } catch (Exception e) {
            System.err.println("Unable to read StockBazaari equity configuration for user #" + userId + ": " + e.getMessage());
            return false;
        }

        Double entryPrice = request.getEntryPrice();
        if (!enabled || amount <= 0 || entryPrice == null || entryPrice <= 0d) {
            System.out.println("⏭️ Skipping StockBazaari equity trade for user #" + userId
                    + " because equity is disabled, amount is invalid, or trigger price is missing.");
            return false;
        }

        int shares = (int) Math.floor(amount / entryPrice);
        if (shares <= 0) {
            System.out.println("⏭️ Skipping StockBazaari equity trade for user #" + userId
                    + " because configured amount " + amount + " cannot buy one share at " + entryPrice + ".");
            return false;
        }
        request.setQuantity(shares);
        request.setLots(null);
        request.setIntraday(false);
        request.setTslEnabled(true);
        return true;
    }

    private boolean isStockBazaariEquity(TriggerRequest request) {
        return request != null
                && "StockBazaari".equalsIgnoreCase(request.getSource())
                && !hasOptionLeg(request)
                && ("NC".equalsIgnoreCase(request.getExchange())
                    || "BC".equalsIgnoreCase(request.getExchange())
                    || "NSE".equalsIgnoreCase(request.getExchange())
                    || "BSE".equalsIgnoreCase(request.getExchange()));
    }

    private void canonicalizeKnownSource(TriggerRequest request) {
        if (request != null && "stockbazaari".equalsIgnoreCase(request.getSource())) {
            request.setSource("StockBazaari");
        }
    }

    private boolean hasOptionLeg(TriggerRequest request) {
        return request.getOptionType() != null && !request.getOptionType().isBlank();
    }

    private boolean hasPositiveLots(TriggerRequest request) {
        return (request.getQuantity() != null && request.getQuantity() > 0)
                || (request.getLots() != null && request.getLots() > 0);
    }

    private String normalizeSource(String source) {
        if (source == null || source.isBlank()) {
            return null;
        }
        return source.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "_");
    }

    private int parsePositiveInt(String value) {
        if (value == null || value.isBlank()) {
            return -1;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed > 0 ? parsed : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private void notifySourceDisabled(Long appUserId, TriggerRequest request) {
        String source = request.getSource() == null ? "(missing)" : request.getSource().trim();
        String skipReason = "source configuration '" + source + "' is not enabled";
        System.out.println("⏭️ Skipping trade for user #" + appUserId + " because " + skipReason);
    }

    // Gracefully shutdown executor
    private void shutdownExecutor(ExecutorService exec) {
        try {
            exec.shutdown();
            if (!exec.awaitTermination(5, TimeUnit.SECONDS)) {
                exec.shutdownNow();
            }
        } catch (InterruptedException ie) {
            exec.shutdownNow();
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {}
    }

    /**
     * Try to create a virtual-thread-per-task executor using reflection (so code compiles on older JDKs).
     * If not available, return a cached thread pool.
     */
    private ExecutorService createVirtualThreadExecutor() {
        try {
            Method m = Executors.class.getMethod("newVirtualThreadPerTaskExecutor");
            Object exec = m.invoke(null);
            if (exec instanceof ExecutorService) return (ExecutorService) exec;
        } catch (Throwable ignored) {
            // fallback
        }
        return Executors.newCachedThreadPool();
    }

    private TriggerRequest cloneRequest(TriggerRequest src) {
        TriggerRequest t = new TriggerRequest();
        t.setInstrument(src.getInstrument());
        t.setStrikePrice(src.getStrikePrice());
        t.setOptionType(src.getOptionType());
        t.setEntryPrice(src.getEntryPrice());
        t.setTarget1(src.getTarget1());
        t.setTarget2(src.getTarget2());
        t.setTarget3(src.getTarget3());
        t.setStopLoss(src.getStopLoss());
        t.setExpiry(src.getExpiry());
        t.setExchange(src.getExchange());
        t.setIntraday(src.getIntraday());
        t.setTrailingSl(src.getTrailingSl());
        t.setQuantity(src.getQuantity());
        t.setSource(src.getSource());
        t.setStrategyRunId(src.getStrategyRunId());
        t.setStrategyDecision(src.getStrategyDecision());
        t.setExecutionSettings(src.getExecutionSettings()==null ? null : src.getExecutionSettings().copy());
        t.setUseSpotPrice(src.getUseSpotPrice());
        t.setUseSpotForEntry(src.getUseSpotForEntry());
        t.setUseSpotForSl(src.getUseSpotForSl());
        t.setUseSpotForTarget(src.getUseSpotForTarget());
        t.setSpotScripCode(src.getSpotScripCode());
        t.setTslEnabled(src.getTslEnabled());
        t.setLots(src.getLots());
        t.setQuickTrade(src.getQuickTrade());
        t.setAction(src.getAction());
        t.setRoutingMode(src.getRoutingMode());
        t.setBrokerName(src.getBrokerName());
        t.setTargetBrokerCredentialsIds(src.getTargetBrokerCredentialsIds() != null
                ? new ArrayList<>(src.getTargetBrokerCredentialsIds())
                : null);
        // userId and brokerCredentialsId intentionally left null here; caller sets them
        return t;
    }


    private TriggerRequest mapToTriggerRequest(Map<String, Object> parsed) {
        TriggerRequest request = new TriggerRequest();
        Object source = parsed.get("source");
        if (source != null && !source.toString().isBlank()) {
            request.setSource(source.toString().trim());
        }
        //request.setAction((String) parsed.get("action"));
        request.setInstrument((String) parsed.get("symbol"));
        request.setStrikePrice(parseDouble(parsed.get("strike")));
        request.setOptionType((String) parsed.get("optionType"));
        request.setEntryPrice(parseDouble(parsed.get("entry")));
        request.setTarget1(parseDouble(parsed.get("target1")));
        request.setTarget2(parseDouble(parsed.get("target2")));
        request.setTarget3(parseDouble(parsed.get("target3")));
        request.setStopLoss(parseDouble(parsed.get("stopLoss")));
        request.setExpiry((String) parsed.get("expiry"));
        request.setExchange((String) parsed.get("exchange"));
        request.setIntraday(parseBoolean(parsed.get("intraday")));
        request.setTslEnabled(parseBoolean(parsed.get("tslEnabled")));
        request.setUseSpotPrice(parseBoolean(parsed.get("useSpotPrice")));
        request.setUseSpotForEntry(parseBoolean(parsed.get("useSpotForEntry")));
        request.setUseSpotForSl(parseBoolean(parsed.get("useSpotForSl")));
        request.setUseSpotForTarget(parseBoolean(parsed.get("useSpotForTarget")));
        correctInvalidOptionPremiumTargets(request);
        Object action = parsed.get("action");
        if (action != null) {
            request.setAction(action.toString().trim().toUpperCase(Locale.ROOT));
        }
        Object quick = parsed.get("quickTrade");
        if (quick instanceof Boolean) {
            request.setQuickTrade((Boolean) quick);
        } else if (quick != null) {
            request.setQuickTrade(Boolean.parseBoolean(quick.toString()));
        }
        // Quantity may be present in parsed map as 'quantity' or 'qty'
        Integer q = null;
        try {
            Object qv = parsed.get("quantity");
            if (qv == null) qv = parsed.get("qty");
            if (qv instanceof Number) q = ((Number) qv).intValue();
            else if (qv != null) q = Integer.parseInt(qv.toString());
        } catch (Exception ignored){}
        request.setQuantity(q);
        return request;
    }

    /**
     * Telegram option calls are long premium trades unless they explicitly use
     * spot targets. A target at or below entry would already be satisfied and
     * cause an immediate exit, so repair it while the message is being parsed.
     */
    private void correctInvalidOptionPremiumTargets(TriggerRequest request) {
        if (request == null || !hasOptionLeg(request)
                || Boolean.TRUE.equals(request.getUseSpotPrice())
                || Boolean.TRUE.equals(request.getUseSpotForTarget())) {
            return;
        }

        Double entry = request.getEntryPrice();
        if (entry == null || !Double.isFinite(entry) || entry <= 0d) {
            return;
        }

        Double[] targets = {request.getTarget1(), request.getTarget2(), request.getTarget3()};
        Double previous = null;
        boolean corrected = false;
        for (int index = 0; index < targets.length; index++) {
            Double target = targets[index];
            if (target == null || !Double.isFinite(target) || target <= 0d) {
                continue;
            }
            if (target <= entry || (previous != null && target <= previous)) {
                double minimum = entry * (1d + INVALID_OPTION_TARGET_FALLBACK_GAIN_PERCENT / 100d);
                if (previous != null) {
                    minimum = Math.max(minimum, previous + OPTION_PRICE_TICK);
                }
                targets[index] = roundToOptionTick(minimum);
                corrected = true;
            }
            previous = targets[index];
        }

        if (!corrected) {
            return;
        }
        request.setTarget1(targets[0]);
        request.setTarget2(targets[1]);
        request.setTarget3(targets[2]);
        System.out.println("⚠️ Corrected invalid option-premium target(s) while parsing Telegram signal: "
                + "entry=" + entry + ", targets=" + Arrays.toString(targets));
    }

    private double roundToOptionTick(double value) {
        return Math.round(value / OPTION_PRICE_TICK) * OPTION_PRICE_TICK;
    }

    private Double parseDouble(Object val) {
        if (val instanceof Number) return ((Number) val).doubleValue();
        try {
            if (val == null) return null;
            return Double.parseDouble(val.toString());
        } catch (Exception e) {
            return null;
        }
    }

    private Boolean parseBoolean(Object val) {
        if (val instanceof Boolean) return (Boolean) val;
        if (val == null) return null;
        String normalized = val.toString().trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) return null;
        return normalized.equals("true") || normalized.equals("1") || normalized.equals("yes") || normalized.equals("on");
    }

}
