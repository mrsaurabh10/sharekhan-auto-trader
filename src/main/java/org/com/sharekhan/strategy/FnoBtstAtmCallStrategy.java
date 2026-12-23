package org.com.sharekhan.strategy;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.dto.StrategyApplyRequest;
import org.com.sharekhan.dto.StrategyApplyResponse;
import org.com.sharekhan.dto.TriggerRequest;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.onboarding.UserTradingAccess;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.repository.StrategyRunRepository;
import org.com.sharekhan.service.NseMarketCalendar;
import org.com.sharekhan.service.TradeExecutionService;
import org.com.sharekhan.strategy.batman.BatmanBooks;
import org.com.sharekhan.strategy.run.StrategyRunCoordinator;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.ArrayList;

@Component
@RequiredArgsConstructor
@Slf4j
public class FnoBtstAtmCallStrategy implements StrategyEvaluator {
    private static final String UNIVERSE = "FNO_UNIVERSE";
    private static final String CE = "CE";
    private static final StrategyMetadata METADATA = new StrategyMetadata(FnoBtstRules.TEMPLATE_ID,
            "F&O BTST ATM Call",
            "Scans NSE F&O stocks at 15:15 IST using daily EMA, RSI, MACD, Supertrend, unusual volume and rising Stoch RSI. Buys ATM calls for up to five qualifying stocks ranked by traded volume and exits the same contract from 09:20 on the next NSE trading day.", CE);

    private final FnoBtstScanner scanner;
    private final StrategySupport support;
    private final SharedMarketDecisions decisions;
    private final NseMarketCalendar calendar;
    private final ScriptMasterRepository scripts;
    private final UserTradingAccess tradingAccess;
    private final StrategyRunCoordinator coordinator;
    private final StrategyRunRepository runs;
    private final BatmanBooks books;
    private final TradeExecutionService execution;

    @Override
    public StrategyMetadata metadata() { return METADATA; }

    public static void configure(StrategyApplyRequest request) {
        request.setSymbol(UNIVERSE);
        request.setExchange(null);
        request.setIntraday(false);
        request.setRiskSettings(null);
        request.setSource(FnoBtstRules.SOURCE);
    }

    public void validateAccount(StrategyApplyRequest request) {
        tradingAccess.requireBtstAccount(request.getUserId(), request.getBrokerCredentialsId());
    }

    @Override
    public StrategyApplyResponse apply(StrategyApplyRequest request) {
        validateAccount(request);
        var now = LocalDateTime.now(StrategySupport.MARKET_ZONE);
        if (!FnoBtstRules.tradingDay(calendar, now.toLocalDate()) || !FnoBtstRules.entryWindow(now.toLocalTime()))
            return waiting("Waiting for the 15:15 IST scan on the next NSE trading day.");
        if (request.getSubscriptionId() == null) return waiting("Start a background subscription for F&O BTST.");
        if (!runs.findByAppUserIdAndBrokerCredentialsIdAndTemplateIdAndTradingDayOrderByCreatedAtAsc(
                request.getUserId(), request.getBrokerCredentialsId(), METADATA.id(), now.toLocalDate()).isEmpty())
            return waiting("This account already attempted the 15:15 BTST entry today.");
        if (runs.findByTemplateIdAndStatusIn(METADATA.id(), List.of("OPEN", "CLOSING")).stream().anyMatch(run ->
                Objects.equals(run.getAppUserId(), request.getUserId())
                        && Objects.equals(run.getBrokerCredentialsId(), request.getBrokerCredentialsId())))
            return waiting("F&O BTST already has an active or unresolved run on this account.");
        var scan = decisions.share(METADATA.id(), UNIVERSE, "DAILY", now, () -> scanner.scan(now));
        if (scan.marketRejected()) return waiting("Nifty is down more than 1%; no entry today.");
        String coverage = "Evaluated " + scan.evaluated() + "/" + scan.universe() + " NSE F&O stocks. ";
        if (scan.evaluated() == 0) return waiting(coverage + "No stocks had verified prior-session candles and a fresh quote.");
        if (scan.signals().isEmpty()) {
            log.info("BTST_SCAN | day={} | subscription={} | coverage={} / {} | ranked=[]",
                    now.toLocalDate(), request.getSubscriptionId(), scan.evaluated(), scan.universe());
            return waiting(coverage + "No stocks with usable data passed all filters.");
        }

        int lots = request.getLots() == null ? 1 : request.getLots();
        LocalDate exitDay = nextSession(now.toLocalDate());
        LocalDate minimumExpiry = exitDay;
        for (int i = 0; i < 5; i++) minimumExpiry = nextSession(minimumExpiry);
        var selected = scan.signals();
        var results = selected.stream().map(signal -> signal.symbol() + " (" + signal.volume() + " shares)").toList();
        log.info("BTST_SCAN | day={} | subscription={} | coverage={} / {} | ranked={}", now.toLocalDate(),
                request.getSubscriptionId(), scan.evaluated(), scan.universe(), results);
        var options = new LinkedHashMap<String, ScriptMasterEntity>();
        for (var signal : selected) {
            var option = contract(signal, minimumExpiry);
            if (option != null) options.put(signal.symbol(), option);
        }
        books.prepare(List.copyOf(options.values()));
        var filled = new ArrayList<String>();
        var pending = new ArrayList<String>();
        var skipped = new ArrayList<String>();
        org.com.sharekhan.entity.TriggerTradeRequestEntity first = null;
        boolean claimed = false;
        for (var signal : selected) {
            if (!FnoBtstRules.entryWindow(LocalTime.now(StrategySupport.MARKET_ZONE)) || !decisions.executionFresh()) {
                skipped.add(signal.symbol() + " (entry window closed)");
                continue;
            }
            var option = options.get(signal.symbol());
            if (option == null) {
                skipped.add(signal.symbol() + " (no eligible expiry)");
                continue;
            }
            long units = (long) option.getLotSize() * lots;
            var book = books.book(option.getScripCode(), option.getExchange(), true, units);
            if (!BatmanBooks.valid(book, Instant.now()) || book.getAskQuantity() < units) {
                skipped.add(signal.symbol() + " (option book unavailable)");
                continue;
            }
            if (!FnoBtstRules.entryWindow(LocalTime.now(StrategySupport.MARKET_ZONE)) || !decisions.executionFresh()) {
                skipped.add(signal.symbol() + " (entry window closed)");
                continue;
            }
            if (!claimed) {
                String id = coordinator.ensureCurrentRun();
                if (runs.claimBtstEntry(id) != 1) return waiting(coverage + "Today's entry was already attempted.");
                claimed = true;
            }
            TriggerRequest trigger = new TriggerRequest();
            trigger.setInstrument(signal.symbol());
            trigger.setExchange(option.getExchange());
            trigger.setStrikePrice(option.getStrikePrice());
            trigger.setExpiry(option.getExpiry());
            trigger.setOptionType(CE);
            trigger.setAction("BUY");
            trigger.setIntraday(false);
            trigger.setTslEnabled(false);
            trigger.setEntryPrice(book.getBestAsk());
            trigger.setQuantity(lots);
            trigger.setLots(lots);
            trigger.setSource(FnoBtstRules.SOURCE);
            trigger.setUserId(request.getUserId());
            trigger.setBrokerCredentialsId(request.getBrokerCredentialsId());
            try {
                var order = execution.executeTriggeredTrade(trigger);
                if (order != null && order.getStatus() == TriggeredTradeStatus.EXECUTED) {
                    if (first == null) first = order;
                    filled.add(signal.symbol() + " " + option.getStrikePrice() + " CE " + option.getExpiry());
                } else if (order != null && (order.getStatus() == TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION
                        || order.getStatus() == TriggeredTradeStatus.ENTRY_SUBMITTING)) {
                    if (first == null) first = order;
                    pending.add(signal.symbol() + " " + option.getStrikePrice() + " CE " + option.getExpiry());
                } else {
                    skipped.add(signal.symbol() + " (entry unfilled)");
                }
            } catch (RuntimeException failure) {
                log.warn("BTST entry failed for {} on subscription {}: {}",
                        signal.symbol(), request.getSubscriptionId(), failure.getMessage());
                skipped.add(signal.symbol() + " (entry unavailable)");
            }
        }
        return StrategyApplyResponse.builder().status(first == null ? "waiting" : "triggered")
                .templateId(METADATA.id()).symbol(UNIVERSE).direction(CE).tradeRequest(first)
                .message(coverage + "Top by volume: " + results + ". Fills: " + filled + ". Pending: " + pending + ". Skipped: " + skipped + ".").build();

    }

    private StrategyApplyResponse waiting(String message) { return support.waiting(METADATA, UNIVERSE, message); }

    private LocalDate nextSession(LocalDate day) {
        do { day = day.plusDays(1); } while (!FnoBtstRules.tradingDay(calendar, day));
        return day;
    }

    private ScriptMasterEntity contract(FnoBtstScanner.Signal signal, LocalDate minimumExpiry) {
        return scripts.findBtstStockCalls(signal.symbol()).stream()
                .filter(row -> row.getStrikePrice() != null && row.getStrikePrice() > 0
                        && row.getLotSize() != null && row.getLotSize() > 0)
                .filter(row -> {
                    var expiry = support.parseExpiry(row.getExpiry());
                    return expiry != null && !expiry.isBefore(minimumExpiry);
                })
                .min(Comparator.comparing((ScriptMasterEntity row) -> support.parseExpiry(row.getExpiry()))
                        .thenComparingDouble(row -> Math.abs(row.getStrikePrice() - signal.spot()))
                        .thenComparingDouble(ScriptMasterEntity::getStrikePrice)).orElse(null);
    }
}
