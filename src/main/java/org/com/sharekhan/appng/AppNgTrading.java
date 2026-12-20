package org.com.sharekhan.appng;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import org.com.sharekhan.dto.TriggerRequest;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.entity.TriggerTradeRequestEntity;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.enums.Broker;
import org.com.sharekhan.repository.AppUserRepository;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.repository.TriggerTradeRequestRepository;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.com.sharekhan.service.BrokerRoutingService;
import org.com.sharekhan.service.broker.BrokerServiceFactory;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.com.sharekhan.appng.AppNgMarket.MARKET_ZONE;
import static org.com.sharekhan.enums.TriggeredTradeStatus.EXECUTED;
import static org.com.sharekhan.enums.TriggeredTradeStatus.ENTRY_SUBMITTING;
import static org.com.sharekhan.enums.TriggeredTradeStatus.EXIT_TRIGGERED;
import static org.com.sharekhan.enums.TriggeredTradeStatus.EXIT_ORDER_PLACED;
import static org.com.sharekhan.enums.TriggeredTradeStatus.EXIT_FAILED;
import static org.com.sharekhan.enums.TriggeredTradeStatus.EXITED_SUCCESS;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;

@Service
@RequiredArgsConstructor
public class AppNgTrading {
    public static final String SOURCE = "app_ng";
    public static final String MARKET_EXIT = "APP_NG_MARKET";
    public static final String LIMIT_EXIT = "APP_NG_LIMIT";
    public static final String BROKER_LIMIT_EXIT = "APP_NG_SHAREKHAN_LIMIT";
    static final String BROKER_LIMIT_MEMBER = "APP_NG_SHAREKHAN_LIMIT_MEMBER";
    public static final String CANCEL_QUEUED = "APP_NG_LIMIT_CANCEL_QUEUED";
    public static final String CANCEL_SUBMITTED = "APP_NG_LIMIT_CANCEL_SUBMITTED";

    public static boolean brokerLimit(TriggeredTradeSetupEntity leg) {
        return owns(leg.getSource()) && BROKER_LIMIT_EXIT.equals(leg.getExitReason());
    }

    public static boolean managedBrokerLimit(TriggeredTradeSetupEntity leg) {
        return brokerLimit(leg) || (owns(leg.getSource()) && BROKER_LIMIT_MEMBER.equals(leg.getExitReason()));
    }

    public static boolean confirmedBrokerOrderId(String id) {
        return id != null && !id.isBlank() && !id.startsWith("SK-UNKNOWN-");
    }

    private static boolean cancelPending(TriggeredTradeSetupEntity leg) {
        return CANCEL_QUEUED.equals(leg.getReason()) || CANCEL_SUBMITTED.equals(leg.getReason());
    }

    private static boolean canCancelBrokerLimit(TriggeredTradeSetupEntity leg) {
        return brokerLimit(leg) && leg.getStatus() == EXIT_ORDER_PLACED
                && confirmedBrokerOrderId(leg.getExitOrderId()) && !cancelPending(leg);
    }

    private java.time.Clock marketClock = java.time.Clock.system(MARKET_ZONE);
    private final AppNgMarket market;
    private final org.springframework.context.ApplicationEventPublisher events;
    private final ScriptMasterRepository scripts;
    private final TriggeredTradeSetupRepository trades;
    private final AppNgActions actions;
    private final TriggerTradeRequestRepository requests;
    private final BrokerServiceFactory brokers;
    private final BrokerRoutingService routing;
    private final TradingMessageService sourceSubscriptions;
    private final BrokerCredentialsRepository credentials;
    private final AppUserRepository users;
    private final TradeExecutionService execution;
    @PersistenceContext private EntityManager entityManager;

    record Ticket(int optionId, double strike, String side, String expiry, Double cmp, boolean add, boolean ready, long revision) {}
    private record Owner(Long userId, Long accountId) {
        static Owner of(TriggeredTradeSetupEntity fill) {
            return new Owner(fill.getAppUserId(), fill.getBrokerCredentialsId());
        }
        static Owner of(BrokerCredentialsEntity account) {
            return new Owner(account.getAppUserId(), account.getId());
        }
    }
    record AccountTicket(long appUserId, long brokerAccountId, Ticket ticket) {}
    record Account(long brokerAccountId, long userId, String userLabel, String brokerLabel) {}
    record BrokerEntry(long requestId, String brokerLabel, String status) {}
    record Snapshot(AppNgMarket.Price futuresPrice, List<Ticket> atm, List<Ticket> tickets, int simulatorAccounts,
                    List<Ticket> positionTickets, List<Account> accounts, List<AccountTicket> accountAtm,
                    List<AccountTicket> accountPositions, List<Ticket> subscriberAtm, int eligibleAccounts, List<BrokerEntry> brokerEntries) {
        Snapshot(AppNgMarket.Price price, List<Ticket> atm, List<Ticket> tickets, int accounts, List<Ticket> positions) {
            this(price, atm, tickets, accounts, positions, List.of(), List.of(), List.of(), List.of(), accounts, List.of());
        }
    }
    public record Buy(UUID actionId, int futureId, int optionId, String side, int lots, boolean add, long revision,
                      String displayedExpiry, Double displayedStrike) {
        public Buy(UUID actionId, int futureId, int optionId, String side, int lots, boolean add, long revision) {
            this(actionId, futureId, optionId, side, lots, add, revision, null, null);
        }

        // Keep signatures from earlier Android releases valid across a backend upgrade.
        String signature() {
            String value = "Buy[actionId=" + actionId + ", futureId=" + futureId + ", optionId=" + optionId
                    + ", side=" + side + ", lots=" + lots + ", add=" + add + ", revision=" + revision + "]";
            return AppInstrument.of(futureId).spot == 0 ? value : value + ":" + displayedExpiry + ":" + displayedStrike;
        }
    }
    record Close(UUID actionId, int futureId, int optionId, long revision, Double limit, UUID limitId) {}
    public record Result(String message) {}

    public static boolean owns(String source) {
        return source != null && java.util.Arrays.stream(AppInstrument.values()).anyMatch(i -> i.source.equalsIgnoreCase(source.trim()));
    }

    public static boolean supports(org.com.sharekhan.service.broker.BrokerService broker, String source) {
        if (broker == null || !owns(source)) return false;
        return SOURCE.equalsIgnoreCase(source) ? broker.supportsMcxOptions()
                : broker.getBroker() == Broker.SIMULATOR || broker.getBroker() == Broker.SHAREKHAN;
    }

    private List<BrokerCredentialsEntity> targets(String source) {
        TriggerRequest request = new TriggerRequest();
        request.setSource(source);
        return routing.resolveFanOutTargets(request).stream()
                .filter(account -> {
                    var broker = brokers.getService(account.getBrokerName());
                    return supports(broker, source);
                })
                .filter(account -> sourceSubscriptions.isSourceEnabledForUser(account.getAppUserId(), source))
                .toList();
    }

    private static final List<org.com.sharekhan.enums.TriggeredTradeStatus> VISIBLE =
            List.of(EXECUTED, EXIT_TRIGGERED, EXIT_ORDER_PLACED, EXIT_FAILED);

    Snapshot snapshot(int futureId) {
        return snapshot(futureId, null);
    }

    Snapshot snapshot(int futureId, LocalDate selected) {
        var instrument = AppInstrument.of(futureId);
        var chain = instrument.spot == 0 ? market.chain() : market.indexChain(futureId, false);
        var future = market.future(chain, futureId);
        market.watchFuture(futureId);
        AppNgMarket.Price futuresPrice = market.price(futureId);
        List<TriggeredTradeSetupEntity> open = trades.findBySourceAndStatusIn(instrument.source, VISIBLE);
        open.stream().map(TriggeredTradeSetupEntity::getScripCode).distinct().forEach(market::watch);
        var accounts = targets(instrument.source);
        boolean session = instrument.spot == 0 || AppInstrument.indexSession(LocalDateTime.now(marketClock));
        var pendingEntries = requests.findBySourceAndStatusIn(AppInstrument.of(futureId).source, List.of(ENTRY_SUBMITTING)).stream()
                .filter(entry -> Objects.equals(entry.getSpotScripCode(), futureId)).toList();
        var accountIds = accounts.stream().map(BrokerCredentialsEntity::getId).collect(Collectors.toSet());
        var heldByCode = open.stream()
                .filter(leg -> Objects.equals(leg.getSpotScripCode(), futureId) && leg.getBrokerCredentialsId() != null && leg.getAppUserId() != null)
                .collect(Collectors.groupingBy(TriggeredTradeSetupEntity::getScripCode));
        var positionTickets = heldByCode.entrySet().stream().map(entry -> {
            var held = entry.getValue();
            var option = market.option(chain, entry.getKey());
            return ticket(option, true, canAdd(held, accountIds)
                    && (instrument.spot == 0 ? NaturalGasContracts.expiry(option).isAfter(LocalDate.now(marketClock))
                    : !NaturalGasContracts.expiry(option).isBefore(LocalDate.now(marketClock))), revision(held));
        }).toList();
        var atm = atmTickets(chain, future, futuresPrice, heldByCode, accountIds, selected);
        // Older Android versions still expect the quick button to add to the held contract.
        var tickets = List.of("CE", "PE").stream().map(side -> {
            var held = positionTickets.stream().filter(t -> t.side().equals(side)).toList();
            if (held.size() == 1) return held.getFirst();
            return atm.stream().filter(t -> t.side().equals(side)).findFirst().orElse(null);
        }).filter(Objects::nonNull).toList();
        var eligible = accounts.stream().map(Owner::of).collect(Collectors.toSet());
        var accountPositions = positionTickets.stream().flatMap(quote -> heldByCode.get(quote.optionId()).stream()
                .collect(Collectors.groupingBy(Owner::of))
                .entrySet().stream().map(entry -> scoped(quote, entry.getKey(), entry.getValue(), session && !hasPendingEntry(pendingEntries, quote.optionId(), Set.of(entry.getKey())), eligible))).toList();
        var accountAtm = accounts.stream().flatMap(account -> atm.stream().map(quote -> scoped(quote, Owner.of(account),
                heldByCode.getOrDefault(quote.optionId(), List.of()).stream()
                        .filter(leg -> Owner.of(account).equals(Owner.of(leg))).toList(),
                session && futuresPrice.fresh(), eligible))).toList();
        var subscriberAtm = atm.stream().map(quote -> {
            var held = heldByCode.getOrDefault(quote.optionId(), List.of());
            boolean workingExit = hasSubscriberExit(held, eligible);
            boolean submitting = hasPendingEntry(pendingEntries, quote.optionId(), eligible);
            return new Ticket(quote.optionId(), quote.strike(), quote.side(), quote.expiry(), quote.cmp(), false,
                    session && futuresPrice.fresh() && !eligible.isEmpty() && !workingExit && !submitting && market.book(quote.optionId()).isPresent(), 0);
        }).toList();
        int simulatorCount = (int) accounts.stream().filter(AppNgTrading::simulator).count();
        return new Snapshot(futuresPrice, atm, tickets, simulatorCount, positionTickets,
                labels(accounts), accountAtm, accountPositions, subscriberAtm, accounts.size(), brokerEntries(futureId));
    }

    private List<BrokerEntry> brokerEntries(int futureId) {
        var recent = requests.findTop10BySourceAndSpotScripCodeAndCreatedAtGreaterThanEqualOrderByIdDesc(
                AppInstrument.of(futureId).source, futureId, LocalDate.now(marketClock).atStartOfDay());
        if (recent.isEmpty()) return List.of();
        var labels = credentials.findAllById(recent.stream().map(TriggerTradeRequestEntity::getBrokerCredentialsId)
                        .filter(Objects::nonNull).distinct().toList()).stream()
                .collect(Collectors.toMap(BrokerCredentialsEntity::getId, AppNgTrading::label));
        return recent.stream().map(entry -> new BrokerEntry(entry.getId(),
                labels.getOrDefault(entry.getBrokerCredentialsId(), "Broker #" + entry.getBrokerCredentialsId()),
                entry.getStatus().name())).toList();
    }

    private AccountTicket scoped(Ticket quote, Owner owner, List<TriggeredTradeSetupEntity> held,
                                 boolean current, Set<Owner> eligible) {
        boolean ready = current && eligible.contains(owner) && market.book(quote.optionId()).isPresent()
                && !NaturalGasContracts.expiry(quote.expiry()).isBefore(LocalDate.now(marketClock))
                && held.stream().noneMatch(AppNgTrading::hasWorkingExit);
        var ticket = new Ticket(quote.optionId(), quote.strike(), quote.side(), quote.expiry(), quote.cmp(),
                !held.isEmpty(), ready, held.isEmpty() ? 0 : revision(held));
        return new AccountTicket(owner.userId(), owner.accountId(), ticket);
    }

    private List<Account> labels(List<BrokerCredentialsEntity> accounts) {
        if (accounts.isEmpty()) return List.of();
        var names = users.findAllById(accounts.stream().map(BrokerCredentialsEntity::getAppUserId).distinct().toList())
                .stream().collect(Collectors.toMap(org.com.sharekhan.entity.AppUser::getId, org.com.sharekhan.entity.AppUser::getUsername));
        return accounts.stream().map(account -> new Account(account.getId(), account.getAppUserId(),
                names.getOrDefault(account.getAppUserId(), "User #" + account.getAppUserId()),
                label(account))).toList();
    }

    private List<Ticket> atmTickets(List<ScriptMasterEntity> chain, ScriptMasterEntity future, AppNgMarket.Price price,
                                    Map<Integer, List<TriggeredTradeSetupEntity>> heldByCode, Set<Long> accountIds, LocalDate selected) {
        if (price == null) return List.of();
        var index = AppInstrument.of(future.getScripCode()).spot != 0;
        var expiry = index ? AppInstrument.expiries(chain, LocalDateTime.now(marketClock)).stream()
                .filter(date -> selected == null || date.equals(selected)).findFirst()
                : AppNgMarket.optionExpiry(chain, future, LocalDate.now(marketClock));
        if (expiry.isEmpty()) return List.of();
        try {
            return List.of("CE", "PE").stream().map(side -> {
                var option = index ? AppInstrument.atm(chain, expiry.get(), side, price.amount())
                        : NaturalGasContracts.atm(chain, expiry.get(), side, price.amount());
                var held = heldByCode.getOrDefault(option.getScripCode(), List.of());
                boolean add = !held.isEmpty();
                boolean ready = price.fresh() && (add ? canAdd(held, accountIds) : !accountIds.isEmpty());
                return ticket(option, add, ready, add ? revision(held) : 0);
            }).toList();
        } catch (IllegalArgumentException invalidChain) {
            return List.of();
        }
    }

    private static boolean hasSubscriberExit(List<TriggeredTradeSetupEntity> held, Set<Owner> eligible) {
        return held.stream().anyMatch(leg -> eligible.contains(Owner.of(leg)) && hasWorkingExit(leg));
    }

    private static boolean hasWorkingExit(TriggeredTradeSetupEntity leg) {
        return leg.getAppNgLimitPrice() != null || leg.getStatus() != EXECUTED;
    }

    private static boolean simulator(BrokerCredentialsEntity account) {
        return Broker.SIMULATOR.getDisplayName().equalsIgnoreCase(account.getBrokerName());
    }

    private static String label(BrokerCredentialsEntity account) {
        return account.getBrokerName() + " #" + account.getId();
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
        return buy(order, currentAtm, null);
    }

    @Transactional
    public Result buy(Buy order, boolean currentAtm, Long brokerAccountId) {
        return buyForAccount(order, currentAtm, brokerAccountId, false);
    }

    @Transactional
    public Result buyForAccount(Buy order, boolean currentAtm, Long brokerAccountId, boolean liveRouting) {
        return placeBuy(order, currentAtm, brokerAccountId, false, liveRouting);
    }

    @Transactional
    public Result buyForSubscribers(Buy order) {
        return buyForSubscribers(order, false);
    }

    @Transactional
    public Result buyForSubscribers(Buy order, boolean liveRouting) {
        if (order.add() || order.revision() != 0)
            throw new ResponseStatusException(BAD_REQUEST, "Subscriber buys must use the current ATM contract.");
        return placeBuy(order, true, null, true, liveRouting);
    }

    private Result placeBuy(Buy order, boolean currentAtm, Long brokerAccountId, boolean allSubscribers, boolean liveRouting) {
        if (order.lots() < 1 || order.lots() > 3 || !("CE".equals(order.side()) || "PE".equals(order.side()))) {
            throw new ResponseStatusException(BAD_REQUEST, "Choose CE or PE and 1 to 3 lots");
        }
        return mutate(order.actionId(), order.futureId(), order.signature() + (currentAtm ? ":ATM" : "")
                + (brokerAccountId == null ? "" : ":account:" + brokerAccountId)
                + (allSubscribers ? ":subscribers" : "") + (liveRouting ? ":brokers" : ""), () -> {
            var instrument = AppInstrument.of(order.futureId());
            boolean index = instrument.spot != 0;
            if (index && !AppInstrument.indexSession(LocalDateTime.now(marketClock)))
                throw conflict("Index market is closed.");
            var chain = index ? market.indexChain(order.futureId(), true) : market.chain();
            var future = market.future(chain, order.futureId());
            var option = market.option(chain, order.optionId());
            if (index && (!Objects.equals(order.displayedExpiry(), option.getExpiry())
                    || !Objects.equals(order.displayedStrike(), option.getStrikePrice())))
                throw conflict("The displayed option has changed. Review the contract and try again.");
            var expiry = index ? AppInstrument.expiries(chain, LocalDateTime.now(marketClock)).stream()
                    .filter(date -> date.equals(NaturalGasContracts.expiry(option))).findFirst()
                    : AppNgMarket.optionExpiry(chain, future, LocalDate.now(marketClock));
            if (!order.side().equals(option.getOptionType()) || expiry.filter(NaturalGasContracts.expiry(option)::equals).isEmpty())
                throw conflict("Option expiry changed. Refresh and try again.");

            var accounts = buyAccounts(order, brokerAccountId, allSubscribers, liveRouting);
            if (currentAtm || !order.add()) {
                AppNgMarket.Price futurePrice = market.price(order.futureId());
                if (futurePrice == null || !futurePrice.fresh()) throw conflict("Waiting for a fresh underlying quote.");
                int atmCode;
                try {
                    atmCode = (index ? AppInstrument.atm(chain, expiry.orElseThrow(), order.side(), futurePrice.amount())
                            : NaturalGasContracts.atm(chain, expiry.orElseThrow(), order.side(), futurePrice.amount())).getScripCode();
                } catch (IllegalArgumentException unavailable) {
                    throw conflict("ATM contract is unavailable.");
                }
                if (atmCode != order.optionId()) throw conflict("ATM moved. Review the updated strike and tap again.");
            }
            if (option.getLotSize() == null || option.getLotSize() <= 0) throw conflict("Lot size is unavailable.");
            double ask = market.book(order.optionId()).orElseThrow(() -> conflict("Waiting for a fresh option ask.")).getBestAsk();
            int live = 0;
            for (var account : accounts) {
                if (simulator(account)) fillEntry(account, option, order, ask);
                else {
                    queueLiveEntry(account, option, order, ask);
                    live++;
                }
            }
            if (live > 0) {
                int simulated = accounts.size() - live;
                return live + (live != 1 ? " live orders queued" : " live order queued")
                        + (simulated == 0 ? "" : " · " + simulated + (simulated == 1 ? " Simulator fill" : " Simulator fills"));
            }
            if (allSubscribers)
                return "ATM buy filled in " + accounts.size() + (accounts.size() != 1 ? " Simulator accounts" : " Simulator account");
            return (order.add() ? "Add filled" : "Buy filled") + " in Simulator";
        });
    }

    private List<BrokerCredentialsEntity> buyAccounts(Buy order, Long brokerAccountId, boolean allSubscribers, boolean liveRouting) {
        var available = targets(AppInstrument.of(order.futureId()).source).stream().filter(account -> liveRouting || simulator(account)).toList();
        var allHeld = visibleForFuture(order.futureId()).stream().filter(leg -> leg.getScripCode() == order.optionId()).toList();
        if (allSubscribers) {
            if (available.isEmpty()) throw conflict("No eligible broker account subscribes to this instrument.");
            var eligible = available.stream().map(Owner::of).collect(Collectors.toSet());
            checkLiveEntries(order, eligible);
            if (hasSubscriberExit(allHeld, eligible))
                throw conflict("A subscribed account has a working exit on this option. Cancel it before buying for all subscribers.");
            return available;
        }
        if (brokerAccountId == null && available.size() > 1)
            throw conflict("Choose a Simulator account in the updated app.");
        var account = available.stream().filter(candidate -> brokerAccountId == null || brokerAccountId.equals(candidate.getId()))
                .findFirst().orElseThrow(() -> conflict("No eligible broker account subscribes to this instrument."));
        var buyer = Owner.of(account);
        checkLiveEntries(order, Set.of(buyer));
        if (brokerAccountId == null && allHeld.stream().anyMatch(leg -> !buyer.equals(Owner.of(leg))))
            throw conflict("Choose a Simulator account in the updated app.");
        var held = allHeld.stream().filter(leg -> buyer.equals(Owner.of(leg))).toList();
        if (order.add() != !held.isEmpty()) throw conflict("Position changed. Review the updated ticket.");
        if (order.add()) {
            if (revision(held) != order.revision()) throw conflict("Position changed. Review the updated lots.");
            if (held.stream().anyMatch(AppNgTrading::hasWorkingExit))
                throw conflict("This account already has a working exit.");
        }
        return List.of(account);
    }

    private static boolean hasPendingEntry(List<TriggerTradeRequestEntity> entries, int option, Set<Owner> owners) {
        return entries.stream().anyMatch(entry -> Objects.equals(entry.getScripCode(), option)
                && owners.contains(new Owner(entry.getAppUserId(), entry.getBrokerCredentialsId())));
    }

    private void checkLiveEntries(Buy order, Set<Owner> owners) {
        int futureId = order.futureId();
        var pending = requests.findBySourceAndStatusIn(AppInstrument.of(futureId).source, List.of(ENTRY_SUBMITTING)).stream()
                .filter(entry -> Objects.equals(entry.getSpotScripCode(), order.futureId())).toList();
        if (hasPendingEntry(pending, order.optionId(), owners))
            throw conflict("A broker entry for this option is still awaiting confirmation.");
    }

    private void queueLiveEntry(BrokerCredentialsEntity account, ScriptMasterEntity option, Buy order, double ask) {
        var request = TriggerTradeRequestEntity.builder()
                .status(ENTRY_SUBMITTING).reason(AppNgBrokerOrders.QUEUED).createdAt(LocalDateTime.now(marketClock))
                .appUserId(account.getAppUserId()).brokerCredentialsId(account.getId())
                .source(AppInstrument.of(order.futureId()).source).symbol(option.getTradingSymbol()).exchange(option.getExchange()).entryAction("BUY")
                .scripCode(option.getScripCode()).spotScripCode(order.futureId()).instrumentType(option.getInstrumentType())
                .expiry(option.getExpiry()).strikePrice(option.getStrikePrice()).optionType(option.getOptionType())
                .lots(order.lots()).quantity((long) option.getLotSize() * order.lots())
                .entryPrice(ask).intraday(false).tslEnabled(false).useSpotForEntry(false)
                .build();
        events.publishEvent(new AppNgBrokerOrders.Entry(requests.saveAndFlush(request).getId()));
    }

    private void fillEntry(BrokerCredentialsEntity account, ScriptMasterEntity option, Buy order, double ask) {
        var leg = TriggeredTradeSetupEntity.builder()
                .appUserId(account.getAppUserId()).brokerCredentialsId(account.getId())
                .source(AppInstrument.of(order.futureId()).source).symbol(option.getTradingSymbol()).exchange(option.getExchange()).entryAction("BUY")
                .scripCode(option.getScripCode()).spotScripCode(order.futureId()).instrumentType(option.getInstrumentType())
                .expiry(option.getExpiry()).strikePrice(option.getStrikePrice()).optionType(option.getOptionType())
                .lots(order.lots()).originalLots(order.lots()).quantity((long) option.getLotSize() * order.lots())
                .entryPrice(ask).intraday(false).tslEnabled(false).useSpotForEntry(false)
                .build();
        var filled = execution.execute(leg, ask, LocalDateTime.now(marketClock));
        if (filled == null || filled.getStatus() != EXECUTED || !AppNgMarket.positive(filled.getActualEntryPrice()))
            throw conflict("Simulator did not fill the buy.");
    }

    @Transactional
    public Result squareOff(long tradeId, UUID actionId, Double limit, UUID limitId, boolean cancelLimit) {
        return squareOff(tradeId, actionId, limit, limitId, cancelLimit, null);
    }

    @Transactional
    public Result squareOff(long tradeId, UUID actionId, Double limit, UUID limitId, boolean cancelLimit, Long brokerAccountId) {
        return squareOff(tradeId, actionId, limit, limitId, cancelLimit, brokerAccountId, false);
    }

    @Transactional
    public Result squareOff(long tradeId, UUID actionId, Double limit, UUID limitId, boolean cancelLimit,
                            Long brokerAccountId, boolean liveRouting) {
        var trade = trades.findById(tradeId).filter(leg -> owns(leg.getSource()) && leg.getSpotScripCode() != null
                && AppInstrument.of(leg.getSpotScripCode()).source.equals(leg.getSource()))
                .orElseThrow(() -> conflict("This trade does not belong to app_ng."));
        var order = new Close(actionId, trade.getSpotScripCode(), trade.getScripCode(), tradeId, limit, limitId);
        var owner = Owner.of(trade);
        if (owner.accountId() == null || owner.userId() == null
                || (brokerAccountId != null && !brokerAccountId.equals(owner.accountId())))
            throw conflict("The position belongs to a different broker account.");
        if (!liveRouting && credentials.findById(owner.accountId()).filter(AppNgTrading::simulator).isEmpty())
            throw conflict("Update the app to manage a live broker position.");
        // Re-read mutable position state after acquiring the futures lock.
        entityManager.detach(trade);
        if (cancelLimit && limit != null) throw new ResponseStatusException(BAD_REQUEST, "Cancel a limit without a new price.");
        return cancelLimit ? cancel(order, owner, brokerAccountId) : close(order, owner, brokerAccountId);
    }

    private Result close(Close order, Owner owner, Long requestedAccount) {
        return mutate(order.actionId(), order.futureId(), order.toString() + accountSuffix(requestedAccount), () -> {
            if (AppInstrument.of(order.futureId()).spot != 0 && !AppInstrument.indexSession(LocalDateTime.now(marketClock)))
                throw conflict("Index market is closed.");
            var legs = requirePosition(order, owner, requestedAccount == null, false);
            if (legs.stream().anyMatch(leg -> leg.getAppNgLimitPrice() != null))
                throw conflict("Cancel the working limit before placing another exit.");
            if (order.limit() != null) {
                var option = market.option(AppInstrument.of(order.futureId()).spot == 0 ? market.chain()
                        : market.indexChain(order.futureId(), true), order.optionId());
                validateLimit(order.limit(), "BF".equals(option.getExchange()) && option.getTickSize() == null
                        ? Double.valueOf(0.05) : option.getTickSize());
                var account = originalAccount(legs.getFirst());
                boolean sharekhan = Broker.SHAREKHAN.getDisplayName().equalsIgnoreCase(account.getBrokerName());
                for (var leg : legs) {
                    leg.setAppNgLimitPrice(order.limit());
                    leg.setAppNgLimitId(order.actionId());
                    if (sharekhan && leg.getId() != order.revision()) {
                        leg.setStatus(EXIT_TRIGGERED);
                        leg.setExitReason(BROKER_LIMIT_MEMBER);
                    }
                }
                trades.saveAll(legs);
                if (sharekhan) {
                    var anchor = legs.stream().filter(leg -> leg.getId() == order.revision()).findFirst().orElseThrow();
                    queueLiveExit(anchor, BROKER_LIMIT_EXIT);
                    return "Sell limit queued for Sharekhan";
                }
                return "Sell limit working";
            }
            double bid = market.book(order.optionId()).orElseThrow(() -> conflict("Waiting for a fresh option bid.")).getBestBid();
            boolean live = false;
            for (var leg : legs) live |= requestExit(leg, bid, MARKET_EXIT);
            return live ? "Market exit queued for the broker" : "Market exit filled in Simulator";
        });
    }

    private Result cancel(Close order, Owner owner, Long requestedAccount) {
        return mutate(order.actionId(), order.futureId(), "cancel:" + order + accountSuffix(requestedAccount), () -> {
            var legs = requirePosition(order, owner, requestedAccount == null, true);
            if (legs.stream().anyMatch(AppNgTrading::brokerLimit)) {
                var matching = legs.stream().filter(AppNgTrading::canCancelBrokerLimit)
                        .filter(leg -> order.limitId() != null && order.limitId().equals(leg.getAppNgLimitId())).toList();
                int queued = 0;
                for (var leg : matching) {
                    if (trades.queueAppNgLimitCancel(leg.getId(), leg.getExitOrderId(), order.limitId()) == 1) {
                        events.publishEvent(new AppNgBrokerOrders.Cancel(leg.getId(), leg.getExitOrderId()));
                        queued++;
                    }
                }
                if (queued == 0) throw conflict("No confirmed Sharekhan order is available to cancel for this limit.");
                return "Limit cancellation queued for Sharekhan";
            }
            if (legs.stream().anyMatch(leg -> leg.getStatus() != EXECUTED))
                throw conflict("An exit on this account is awaiting confirmation or reconciliation.");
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
            if (leg.getAppNgLimitPrice() == null || brokerLimit(leg)) continue;
            market.watch(leg.getScripCode());
            var book = market.book(leg.getScripCode());
            if (book.isPresent() && book.get().getBestBid() >= leg.getAppNgLimitPrice()) {
                requestExit(leg, book.get().getBestBid(), LIMIT_EXIT);
                events.publishEvent(new AppNgStream.PositionChanged());
            }
        }
    }

    private BrokerCredentialsEntity originalAccount(TriggeredTradeSetupEntity leg) {
        return credentials.findById(leg.getBrokerCredentialsId())
                .filter(candidate -> Objects.equals(candidate.getAppUserId(), leg.getAppUserId()))
                .filter(candidate -> brokers.getService(candidate.getBrokerName()) != null)
                .orElseThrow(() -> conflict("The original broker account is unavailable."));
    }

    private boolean requestExit(TriggeredTradeSetupEntity leg, double bid, String reason) {
        if (!simulator(originalAccount(leg))) {
            queueLiveExit(leg, reason);
            return true;
        }
        fillSimulatorExit(leg, bid, reason);
        return false;
    }

    private void queueLiveExit(TriggeredTradeSetupEntity leg, String reason) {
        leg.setStatus(EXIT_TRIGGERED);
        leg.setExitReason(reason);
        leg.setReason(AppNgBrokerOrders.QUEUED);
        leg.setExitClaimedAt(LocalDateTime.now(marketClock));
        trades.saveAndFlush(leg);
        events.publishEvent(new AppNgBrokerOrders.Exit(leg.getId()));
    }

    private void fillSimulatorExit(TriggeredTradeSetupEntity leg, double bid, String reason) {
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

    record OpenFill(long id, long appUserId, long brokerAccountId, String userLabel, String brokerLabel, String status,
                    int scripCode, double strikePrice, String optionType,
                    String expiry, long quantity, int lots, Double actualEntryPrice,
                    Double appNgLimitPrice, UUID appNgLimitId, boolean brokerLimit,
                    boolean brokerLimitCancellable, boolean brokerCancelPending, String brokerLimitOrderId) {}

    List<OpenFill> streamFills(int futureId) {
        var fills = visibleForFuture(futureId);
        var names = users.findAllById(fills.stream().map(TriggeredTradeSetupEntity::getAppUserId)
                        .filter(Objects::nonNull).distinct().toList()).stream()
                .collect(Collectors.toMap(org.com.sharekhan.entity.AppUser::getId, org.com.sharekhan.entity.AppUser::getUsername));
        var accounts = credentials.findAllById(fills.stream().map(TriggeredTradeSetupEntity::getBrokerCredentialsId)
                        .filter(Objects::nonNull).distinct().toList()).stream()
                .collect(Collectors.toMap(BrokerCredentialsEntity::getId, AppNgTrading::label));
        return fills.stream().filter(fill -> fill.getBrokerCredentialsId() != null && fill.getAppUserId() != null)
                .map(fill -> new OpenFill(fill.getId(), fill.getAppUserId(), fill.getBrokerCredentialsId(),
                        names.getOrDefault(fill.getAppUserId(), "User #" + fill.getAppUserId()),
                        accounts.getOrDefault(fill.getBrokerCredentialsId(), "Broker #" + fill.getBrokerCredentialsId()),
                        fill.getStatus().name(), fill.getScripCode(), fill.getStrikePrice(),
                        fill.getOptionType(), fill.getExpiry(), fill.getQuantity(), fill.getLots(),
                        fill.getActualEntryPrice(), fill.getAppNgLimitPrice(), fill.getAppNgLimitId(),
                        brokerLimit(fill), canCancelBrokerLimit(fill), cancelPending(fill),
                        brokerLimit(fill) && confirmedBrokerOrderId(fill.getExitOrderId()) ? fill.getExitOrderId() : null)).toList();
    }

    private static String accountSuffix(Long account) {
        return account == null ? "" : ":account:" + account;
    }

    private List<TriggeredTradeSetupEntity> visibleForFuture(int futureId) {
        return trades.findBySourceAndStatusIn(AppInstrument.of(futureId).source, VISIBLE).stream()
                .filter(leg -> Objects.equals(leg.getSpotScripCode(), futureId)).toList();
    }

    private List<TriggeredTradeSetupEntity> openForFuture(int futureId) {
        return trades.findBySourceAndStatusIn(AppInstrument.of(futureId).source, List.of(EXECUTED)).stream()
                .filter(leg -> Objects.equals(leg.getSpotScripCode(), futureId)).toList();
    }

    private List<TriggeredTradeSetupEntity> requirePosition(Close order, Owner owner, boolean legacy, boolean cancelling) {
        var contract = visibleForFuture(order.futureId()).stream().filter(leg -> leg.getScripCode() == order.optionId()).toList();
        if (legacy && contract.stream().anyMatch(leg -> !Owner.of(leg).equals(owner)))
            throw conflict("Choose a Simulator account in the updated app.");
        var legs = contract.stream().filter(leg -> Owner.of(leg).equals(owner)).toList();
        if (!cancelling && legs.stream().anyMatch(leg -> leg.getStatus() != EXECUTED))
            throw conflict("An exit on this account is awaiting confirmation or reconciliation.");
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
