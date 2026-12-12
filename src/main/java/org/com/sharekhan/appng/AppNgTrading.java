package org.com.sharekhan.appng;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import org.com.sharekhan.dto.TriggerRequest;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.enums.Broker;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.com.sharekhan.service.BrokerRoutingService;
import org.com.sharekhan.service.TradingMessageService;
import org.com.sharekhan.service.TradeExecutionService;
import org.com.sharekhan.strategy.mcx.NaturalGasContracts;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.com.sharekhan.appng.AppNgMarket.EXCHANGE;
import static org.com.sharekhan.appng.AppNgMarket.MARKET_ZONE;
import static org.com.sharekhan.appng.AppNgMarket.SYMBOL;
import static org.com.sharekhan.enums.TriggeredTradeStatus.EXECUTED;
import static org.com.sharekhan.enums.TriggeredTradeStatus.EXITED_SUCCESS;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;

@Service
@RequiredArgsConstructor
public class AppNgTrading {
    public static final String SOURCE = "app_ng";
    public static final String MARKET_EXIT = "APP_NG_MARKET";
    public static final String LIMIT_EXIT = "APP_NG_LIMIT";

    private final AppNgMarket market;
    private final org.springframework.context.ApplicationEventPublisher events;
    private final ScriptMasterRepository scripts;
    private final TriggeredTradeSetupRepository trades;
    private final AppNgActions actions;
    private final BrokerRoutingService routing;
    private final TradingMessageService sourceSubscriptions;
    private final BrokerCredentialsRepository credentials;
    private final TradeExecutionService execution;
    @PersistenceContext private EntityManager entityManager;

    record Ticket(int optionId, double strike, String side, String expiry, Double cmp, boolean add, boolean ready, long revision) {}
    record Snapshot(AppNgMarket.Price futuresPrice, List<Ticket> atm, List<Ticket> tickets, int simulatorAccounts, List<Ticket> positionTickets) {}
    public record Buy(UUID actionId, int futureId, int optionId, String side, int lots, boolean add, long revision) {}
    record Close(UUID actionId, int futureId, int optionId, long revision, Double limit, UUID limitId) {}
    public record Result(String message) {}

    public static boolean owns(String source) {
        return source != null && SOURCE.equalsIgnoreCase(source.trim());
    }

    private List<BrokerCredentialsEntity> targets() {
        TriggerRequest request = new TriggerRequest();
        request.setBrokerName(Broker.SIMULATOR.getDisplayName());
        request.setSource(SOURCE);
        return routing.resolveFanOutTargets(request).stream()
                .filter(account -> sourceSubscriptions.isSourceEnabledForUser(account.getAppUserId(), SOURCE))
                .toList();
    }

    Snapshot snapshot(int futureId) {
        var chain = market.chain();
        var future = market.future(chain, futureId);
        market.watchFuture(futureId);
        AppNgMarket.Price futuresPrice = market.price(futureId);
        List<TriggeredTradeSetupEntity> open = trades.findBySourceAndStatusIn(SOURCE, List.of(EXECUTED));
        open.stream().map(TriggeredTradeSetupEntity::getScripCode).distinct().forEach(market::watch);
        var accounts = targets();
        var accountIds = accounts.stream().map(BrokerCredentialsEntity::getId).collect(Collectors.toSet());
        var heldByCode = open.stream()
                .filter(leg -> Objects.equals(leg.getSpotScripCode(), futureId))
                .collect(Collectors.groupingBy(TriggeredTradeSetupEntity::getScripCode));
        var positionTickets = heldByCode.entrySet().stream().map(entry -> {
            var held = entry.getValue();
            var option = market.option(chain, entry.getKey());
            return ticket(option, true, canAdd(held, accountIds)
                    && NaturalGasContracts.expiry(option).isAfter(LocalDate.now(MARKET_ZONE)), revision(held));
        }).toList();
        var atm = atmTickets(chain, future, futuresPrice, heldByCode, accountIds);
        // Older Android versions still expect the quick button to add to the held contract.
        var tickets = List.of("CE", "PE").stream().map(side -> {
            var held = positionTickets.stream().filter(t -> t.side().equals(side)).toList();
            if (held.size() == 1) return held.getFirst();
            return atm.stream().filter(t -> t.side().equals(side)).findFirst().orElse(null);
        }).filter(Objects::nonNull).toList();
        return new Snapshot(futuresPrice, atm, tickets, accounts.size(), positionTickets);
    }

    private List<Ticket> atmTickets(List<ScriptMasterEntity> chain, ScriptMasterEntity future, AppNgMarket.Price price,
                                    Map<Integer, List<TriggeredTradeSetupEntity>> heldByCode, Set<Long> accountIds) {
        if (price == null) return List.of();
        var expiry = AppNgMarket.optionExpiry(chain, future, LocalDate.now(MARKET_ZONE));
        if (expiry.isEmpty()) return List.of();
        try {
            return List.of("CE", "PE").stream().map(side -> {
                var option = NaturalGasContracts.atm(chain, expiry.get(), side, price.amount());
                var held = heldByCode.getOrDefault(option.getScripCode(), List.of());
                boolean add = !held.isEmpty();
                boolean ready = price.fresh() && (add ? canAdd(held, accountIds) : !accountIds.isEmpty());
                return ticket(option, add, ready, add ? revision(held) : 0);
            }).toList();
        } catch (IllegalArgumentException invalidChain) {
            return List.of();
        }
    }

    private static boolean canAdd(List<TriggeredTradeSetupEntity> held, Set<Long> accountIds) {
        return held.stream().noneMatch(leg -> leg.getAppNgLimitPrice() != null)
                && held.stream().anyMatch(leg -> accountIds.contains(leg.getBrokerCredentialsId()));
    }

    private Ticket ticket(ScriptMasterEntity option, boolean add, boolean ready, long revision) {
        int code = option.getScripCode();
        market.watch(code);
        AppNgMarket.Price price = market.price(code);
        return new Ticket(code, option.getStrikePrice(), option.getOptionType(), option.getExpiry(),
                price == null ? null : price.amount(), add, ready && market.book(code).isPresent(), revision);
    }

    @Transactional
    public Result buy(Buy order) {
        return buy(order, false);
    }

    @Transactional
    public Result buy(Buy order, boolean currentAtm) {
        if (order.lots() < 1 || order.lots() > 3 || !("CE".equals(order.side()) || "PE".equals(order.side()))) {
            throw new ResponseStatusException(BAD_REQUEST, "Choose CE or PE and 1 to 3 lots");
        }
        return mutate(order.actionId(), order.futureId(), order.toString() + (currentAtm ? ":ATM" : ""), () -> {
            var chain = market.chain();
            var future = market.future(chain, order.futureId());
            var option = market.option(chain, order.optionId());
            var expiry = AppNgMarket.optionExpiry(chain, future, LocalDate.now(MARKET_ZONE));
            if (!order.side().equals(option.getOptionType()) || expiry.filter(NaturalGasContracts.expiry(option)::equals).isEmpty())
                throw conflict("Option expiry changed. Refresh and try again.");

            var held = openForFuture(order.futureId()).stream()
                    .filter(leg -> leg.getScripCode() == order.optionId()).toList();
            if (order.add() != !held.isEmpty()) throw conflict("Position changed. Review the updated ticket.");
            List<BrokerCredentialsEntity> accounts = targets();
            if (order.add()) {
                if (revision(held) != order.revision()) throw conflict("Position changed. Review the updated lots.");
                if (held.stream().anyMatch(leg -> leg.getAppNgLimitPrice() != null))
                    throw conflict("Held contract changed or already has a working exit.");
                Set<Long> owners = new HashSet<>();
                held.forEach(leg -> owners.add(leg.getBrokerCredentialsId()));
                accounts = accounts.stream().filter(account -> owners.contains(account.getId())).toList();
            }
            if (currentAtm || !order.add()) {
                AppNgMarket.Price futurePrice = market.price(order.futureId());
                if (futurePrice == null || !futurePrice.fresh()) throw conflict("Waiting for a fresh futures quote.");
                int atmCode;
                try {
                    atmCode = NaturalGasContracts.atm(chain, expiry.orElseThrow(), order.side(), futurePrice.amount()).getScripCode();
                } catch (IllegalArgumentException unavailable) {
                    throw conflict("ATM contract is unavailable.");
                }
                if (atmCode != order.optionId()) throw conflict("ATM moved. Review the updated strike and tap again.");
            }
            if (accounts.isEmpty()) throw conflict("No eligible Simulator account subscribes to app_ng.");
            if (option.getLotSize() == null || option.getLotSize() <= 0) throw conflict("Lot size is unavailable.");
            double ask = market.book(order.optionId()).orElseThrow(() -> conflict("Waiting for a fresh option ask.")).getBestAsk();
            accounts.forEach(account -> fillEntry(account, option, order, ask));
            return (order.add() ? "Add filled" : "Buy filled") + " in Simulator";
        });
    }

    private void fillEntry(BrokerCredentialsEntity account, ScriptMasterEntity option, Buy order, double ask) {
        var leg = TriggeredTradeSetupEntity.builder()
                .appUserId(account.getAppUserId()).brokerCredentialsId(account.getId())
                .source(SOURCE).symbol(SYMBOL).exchange(EXCHANGE).entryAction("BUY")
                .scripCode(option.getScripCode()).spotScripCode(order.futureId()).instrumentType(option.getInstrumentType())
                .expiry(option.getExpiry()).strikePrice(option.getStrikePrice()).optionType(option.getOptionType())
                .lots(order.lots()).originalLots(order.lots()).quantity((long) option.getLotSize() * order.lots())
                .entryPrice(ask).intraday(false).tslEnabled(false).useSpotForEntry(false)
                .build();
        var filled = execution.execute(leg, ask, LocalDateTime.now(MARKET_ZONE));
        if (filled == null || filled.getStatus() != EXECUTED || !AppNgMarket.positive(filled.getActualEntryPrice()))
            throw conflict("Simulator did not fill the buy.");
    }

    @Transactional
    public Result squareOff(long tradeId, UUID actionId, Double limit, UUID limitId, boolean cancelLimit) {
        var trade = trades.findById(tradeId).filter(leg -> SOURCE.equals(leg.getSource()))
                .orElseThrow(() -> conflict("This trade does not belong to app_ng."));
        var order = new Close(actionId, trade.getSpotScripCode(), trade.getScripCode(), tradeId, limit, limitId);
        // Re-read mutable position state after acquiring the futures lock.
        entityManager.detach(trade);
        if (cancelLimit && limit != null) throw new ResponseStatusException(BAD_REQUEST, "Cancel a limit without a new price.");
        return cancelLimit ? cancel(order) : close(order);
    }

    private Result close(Close order) {
        return mutate(order.actionId(), order.futureId(), order.toString(), () -> {
            var legs = requirePosition(order);
            if (legs.stream().anyMatch(leg -> leg.getAppNgLimitPrice() != null))
                throw conflict("Cancel the working limit before placing another exit.");
            if (order.limit() != null) {
                var option = market.option(market.chain(), order.optionId());
                validateLimit(order.limit(), option.getTickSize());
                legs.forEach(leg -> {
                    leg.setAppNgLimitPrice(order.limit());
                    leg.setAppNgLimitId(order.actionId());
                });
                trades.saveAll(legs);
                return "Sell limit working";
            }
            double bid = market.book(order.optionId()).orElseThrow(() -> conflict("Waiting for a fresh option bid.")).getBestBid();
            legs.forEach(leg -> fillExit(leg, bid, MARKET_EXIT));
            return "Market exit filled in Simulator";
        });
    }

    private Result cancel(Close order) {
        return mutate(order.actionId(), order.futureId(), "cancel:" + order, () -> {
            var legs = requirePosition(order);
            if (order.limitId() == null || legs.stream().anyMatch(leg -> !order.limitId().equals(leg.getAppNgLimitId())))
                throw conflict("The working limit changed. Review the position.");
            legs.forEach(leg -> {
                leg.setAppNgLimitPrice(null);
                leg.setAppNgLimitId(null);
            });
            trades.saveAll(legs);
            return "Sell limit cancelled";
        });
    }

    @Transactional
    public void checkLimits(int futureId) {
        scripts.lockByScripCode(futureId);
        for (var leg : openForFuture(futureId)) {
            if (leg.getAppNgLimitPrice() == null) continue;
            market.watch(leg.getScripCode());
            var book = market.book(leg.getScripCode());
            if (book.isPresent() && book.get().getBestBid() >= leg.getAppNgLimitPrice()) {
                fillExit(leg, book.get().getBestBid(), LIMIT_EXIT);
                events.publishEvent(new AppNgStream.PositionChanged());
            }
        }
    }

    private void fillExit(TriggeredTradeSetupEntity leg, double bid, String reason) {
        credentials.findById(leg.getBrokerCredentialsId())
                .filter(account -> Broker.SIMULATOR.getDisplayName().equalsIgnoreCase(account.getBrokerName()))
                .filter(account -> Objects.equals(account.getAppUserId(), leg.getAppUserId()))
                .orElseThrow(() -> conflict("The original Simulator credential is unavailable."));
        var limit = leg.getAppNgLimitPrice();
        leg.setAppNgLimitPrice(null);
        leg.setAppNgLimitId(null);
        trades.saveAndFlush(leg);
        execution.squareOff(leg, bid, reason);
        var closed = trades.findById(leg.getId()).orElseThrow();
        if (closed.getStatus() != EXITED_SUCCESS || !AppNgMarket.positive(closed.getExitPrice())
                || (limit != null && closed.getExitPrice() < limit))
            throw conflict("Simulator did not fill the requested exit.");
    }

    private Result mutate(UUID id, int futureId, String signature, Supplier<String> mutation) {
        if (id == null) throw new ResponseStatusException(BAD_REQUEST, "Action ID is required");
        scripts.lockByScripCode(futureId).orElseThrow(() -> conflict("Futures contract is unavailable."));
        var previous = actions.findById(id);
        if (previous.isPresent()) {
            if (!previous.get().getSignature().equals(signature)) throw conflict("Action ID already used.");
            return new Result(previous.get().getResult());
        }
        var action = new AppNgAction(id, signature, "", Instant.now());
        entityManager.persist(action);
        entityManager.flush();
        String result = mutation.get();
        actions.findById(id).orElseThrow().complete(result);
        events.publishEvent(new AppNgStream.PositionChanged());
        return new Result(result);
    }

    record OpenFill(long id, int scripCode, double strikePrice, String optionType,
                    String expiry, long quantity, int lots, Double actualEntryPrice,
                    Double appNgLimitPrice, UUID appNgLimitId) {}

    List<OpenFill> streamFills(int futureId) {
        return openForFuture(futureId).stream().map(fill -> new OpenFill(fill.getId(), fill.getScripCode(),
                fill.getStrikePrice(), fill.getOptionType(), fill.getExpiry(), fill.getQuantity(), fill.getLots(),
                fill.getActualEntryPrice(), fill.getAppNgLimitPrice(), fill.getAppNgLimitId())).toList();
    }

    private List<TriggeredTradeSetupEntity> openForFuture(int futureId) {
        return trades.findBySourceAndStatusIn(SOURCE, List.of(EXECUTED)).stream()
                .filter(leg -> Objects.equals(leg.getSpotScripCode(), futureId)).toList();
    }

    private List<TriggeredTradeSetupEntity> requirePosition(Close order) {
        var legs = openForFuture(order.futureId()).stream().filter(leg -> leg.getScripCode() == order.optionId()).toList();
        if (legs.isEmpty() || revision(legs) != order.revision()) throw conflict("Position changed. Review the updated lots.");
        return legs;
    }

    private static long revision(List<TriggeredTradeSetupEntity> legs) {
        return legs.stream().mapToLong(TriggeredTradeSetupEntity::getId).max().orElseThrow();
    }

    static void validateLimit(double limit, Double tickSize) {
        if (!AppNgMarket.positive(limit) || !AppNgMarket.positive(tickSize)
                || BigDecimal.valueOf(limit).remainder(BigDecimal.valueOf(tickSize)).signum() != 0) {
            throw new ResponseStatusException(BAD_REQUEST, "Enter a positive option price aligned to tick size " + tickSize);
        }
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(CONFLICT, reason);
    }
}
