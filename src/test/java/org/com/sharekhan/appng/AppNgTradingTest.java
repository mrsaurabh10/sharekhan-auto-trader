package org.com.sharekhan.appng;

import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.repository.TriggerTradeRequestRepository;
import org.com.sharekhan.service.TradeExecutionService;
import org.com.sharekhan.service.BrokerExitSubmissionStore;
import org.com.sharekhan.service.broker.SharekhanBrokerService;
import org.com.sharekhan.service.OrderPlacementGuard;
import org.com.sharekhan.service.broker.BrokerServiceFactory;
import org.springframework.test.util.ReflectionTestUtils;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.List;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.com.sharekhan.service.BrokerRoutingService;
import org.com.sharekhan.service.SourceBrokerPolicy;
import org.com.sharekhan.service.TradingMessageService;
import org.com.sharekhan.service.UserConfigService;
import org.com.sharekhan.service.broker.SimulatorBrokerService;
import org.com.sharekhan.strategy.adxdmi.AdxDmiMarketData;
import org.com.sharekhan.strategy.batman.BatmanBooks;
import org.com.sharekhan.strategy.batman.BatmanMarketEntry;
import org.com.sharekhan.strategy.mcx.NaturalGasMarketData;
import org.com.sharekhan.ws.WebSocketSubscriptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyDouble;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.argThat;
import static org.mockito.Mockito.verify;

@DataJpaTest(properties = {"spring.jpa.show-sql=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
@Import({AppNgTrading.class, AppNgMarket.class, QuoteCacheService.class, SimulatorBrokerService.class,
        BrokerRoutingService.class, SourceBrokerPolicy.class, UserConfigService.class, AppNgLimitGroup.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AppNgTradingTest {
    private static final int FUTURE = 9_001;
    private static final int CALL_290 = 9_002;
    private static final int PUT_290 = 9_003;
    private static final int CALL_300 = 9_004;
    private static final int PUT_300 = 9_005;

    @Autowired AppNgTrading trading;
    @Autowired ScriptMasterRepository scripts;
    @Autowired TriggeredTradeSetupRepository trades;
    @Autowired AppNgActions actions;
    @Autowired BrokerCredentialsRepository credentials;
    @Autowired QuoteCacheService quotes;
    @Autowired TriggerTradeRequestRepository requests;
    @Autowired SimulatorBrokerService simulator;
    @PersistenceContext EntityManager entityManager;
    @MockBean TradeExecutionService execution;
    @MockBean BrokerExitSubmissionStore exitSubmissions;
    @Autowired AppNgLimitGroup limitGroup;
    @MockBean BrokerServiceFactory brokers;
    private TradeExecutionService engine;
    @Autowired UserConfigService configs;
    @MockBean TradingMessageService sources;
    @MockBean AppChartData charts;
    @MockBean NaturalGasMarketData candles;
    @MockBean WebSocketSubscriptionService subscriptions;
    @MockBean AdxDmiMarketData adx;
    @MockBean BatmanBooks batmanBooks;
    @MockBean BatmanMarketEntry batmanEntry;

    @BeforeEach
    void seed() {
        when(brokers.getService("Simulator")).thenReturn(simulator);
        // Drive the actual shared execution engine against JPA and the real Simulator adapter.
        engine = new TradeExecutionService(trades, requests, mock(org.com.sharekhan.auth.TokenStoreService.class),
                mock(org.com.sharekhan.cache.LtpCacheService.class), quotes,
                mock(org.springframework.context.ApplicationEventPublisher.class), subscriptions,
                mock(org.com.sharekhan.ws.WebSocketSubscriptionHelper.class), scripts,
                mock(org.com.sharekhan.service.MStockInstrumentResolver.class), mock(org.com.sharekhan.service.MStockLtpService.class),
                requests, credentials, new BrokerServiceFactory(List.of(simulator)), new OrderPlacementGuard(),
                mock(org.com.sharekhan.util.CryptoService.class));
        ReflectionTestUtils.setField(engine, "entityManager", entityManager);
        ReflectionTestUtils.setField(engine, "appNgLimitGroup", limitGroup);
        when(execution.execute(any(TriggeredTradeSetupEntity.class), anyDouble(), any())).thenAnswer(call ->
                engine.execute(call.getArgument(0), call.<Double>getArgument(1), call.getArgument(2)));
        doAnswer(call -> {
            engine.squareOff(call.getArgument(0), call.<Double>getArgument(1), call.getArgument(2));
            return null;
        }).when(execution).squareOff(any(TriggeredTradeSetupEntity.class), anyDouble(), anyString());
        trades.deleteAll();
        requests.deleteAll();
        actions.deleteAll();
        scripts.deleteAll();
        credentials.deleteAll();
        quotes.clear();
        saveAccount(1, "Simulator");
        saveAccount(2, "Simulator");
        saveAccount(3, "Sharekhan");
        saveAccount(4, "Simulator");
        when(sources.isSourceEnabledForUser(1L, "app_ng")).thenReturn(true);
        when(sources.isSourceEnabledForUser(3L, "app_ng")).thenReturn(true);
        when(sources.isSourceEnabledForUser(4L, "app_ng")).thenReturn(true);
        configs.setConfig(4L, "source_broker.app_ng.simulator", "false", true);

        var month = YearMonth.from(LocalDate.now(AppNgMarket.MARKET_ZONE)).plusMonths(1);
        var expiry = month.atEndOfMonth();
        saveScript(FUTURE, "FUT", null, null, expiry);
        saveScript(CALL_290, "OPT", "CE", 290d, expiry.minusDays(2));
        saveScript(PUT_290, "OPT", "PE", 290d, expiry.minusDays(2));
        saveScript(CALL_300, "OPT", "CE", 300d, expiry.minusDays(2));
        saveScript(PUT_300, "OPT", "PE", 300d, expiry.minusDays(2));
        tick(FUTURE, 291.8, 291.75, 291.85);
        tick(CALL_290, 14.2, 14.15, 14.25);
        tick(PUT_290, 12.55, 12.5, 12.6);
        tick(CALL_300, 10.1, 10.05, 10.15);
        tick(PUT_300, 15.3, 15.25, 15.35);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=AppInstrument.class, names={"NIFTY","BANKNIFTY","SENSEX"})
    void indexSourceRoutesOnlySelectedExpiryAndSubscribedAccount(AppInstrument index) {
        var day = LocalDate.now(AppNgMarket.MARKET_ZONE).with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.MONDAY));
        var now = day.atTime(11,0).atZone(AppNgMarket.MARKET_ZONE);
        ReflectionTestUtils.setField(trading, "marketClock", java.time.Clock.fixed(now.toInstant(),AppNgMarket.MARKET_ZONE));
        try {
            scripts.save(ScriptMasterEntity.builder().scripCode(index.spot).tradingSymbol(index.alias)
                    .exchange(index.cash).instrumentType("EQ").build());
            quotes.recordQuote(index.spot,null,null,25010d,"SHAREKHAN_WS",index.cash,"scrip:"+index.spot,null,null);
            for (int n=0;n<4;n++) {
                int code=50001+n;
                scripts.save(ScriptMasterEntity.builder().scripCode(code).tradingSymbol(index.name()).instrumentType("OI")
                        .exchange(index.derivatives).expiry(day.plusDays(n<2?0:7).format(DateTimeFormatter.ofPattern("dd/MM/uuuu")))
                        .strikePrice(25000d).optionType(n%2==0?"CE":"PE").lotSize(20)
                        .tickSize(index==AppInstrument.SENSEX?null:0.05).build());
                quotes.recordQuote(code,100d,101d,100.5,"SHAREKHAN_WS",index.derivatives,"scrip:"+code,100d,100d);
            }
            when(sources.isSourceEnabledForUser(2L,index.source)).thenReturn(true);
            var selected=trading.snapshot(index.spot,day.plusDays(7));
            assertThat(selected.eligibleAccounts()).isEqualTo(1);
            assertThat(selected.subscriberAtm()).extracting(AppNgTrading.Ticket::optionId).containsExactly(50003,50004);
            assertThat(selected.subscriberAtm()).allMatch(AppNgTrading.Ticket::ready);
            var stale = new AppNgTrading.Buy(UUID.randomUUID(),index.spot,50003,"CE",1,false,0,
                    day.format(DateTimeFormatter.ofPattern("dd/MM/uuuu")),25000d);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> trading.buyForSubscribers(stale,true))
                    .hasMessageContaining("displayed option");
            assertThat(trades.findBySource(index.source)).isEmpty();
            trading.buyForSubscribers(new AppNgTrading.Buy(UUID.randomUUID(),index.spot,50003,"CE",1,false,0,
                    selected.subscriberAtm().getFirst().expiry(),25000d),true);
            var leg=trades.findBySource(index.source).getFirst();
            assertThat(leg.getAppUserId()).isEqualTo(2L);
            assertThat(leg.getExchange()).isEqualTo(index.derivatives);
            assertThat(leg.getSymbol()).isEqualTo(index.name());
            assertThat(trading.snapshot(index.spot,day).positionTickets().getFirst().optionId()).isEqualTo(50003);
            trading.squareOff(leg.getId(),java.util.UUID.randomUUID(),110d,null,false,leg.getBrokerCredentialsId(),true);
            assertThat(trades.findById(leg.getId()).orElseThrow().getAppNgLimitPrice()).isEqualTo(110d);
            assertThat(trades.findBySource("app_ng")).isEmpty();
        } finally {
            ReflectionTestUtils.setField(trading, "marketClock", java.time.Clock.system(AppNgMarket.MARKET_ZONE));
        }
    }

    @Test
    void subscribesOnlyEligibleSimulatorAccountsAndMatchesTheDisplayedContract() {
        assertThat(trading.snapshot(FUTURE).simulatorAccounts()).isEqualTo(1);
        var first = buy(CALL_290, false, 0);
        trading.buy(first);
        trading.buy(first);
        var initial = onlyPosition();
        assertThat(initial.getLots()).isEqualTo(1);
        assertThat(initial.getActualEntryPrice()).isEqualTo(14.25);
        assertThat(initial.getOrderId()).startsWith("SIM-");
        assertThat(trades.findBySource("app_ng")).allMatch(leg -> leg.getAppUserId().equals(1L));
        var unrelated = TriggeredTradeSetupEntity.builder().source("awr").brokerCredentialsId(initial.getBrokerCredentialsId())
                .appUserId(1L).status(TriggeredTradeStatus.EXECUTED).build();
        trades.save(unrelated);
        var listed = engine.getRecentExecutionsForUser(null, List.of("EXECUTED"),
                org.springframework.data.domain.PageRequest.of(0, 10), "simulator", "app_ng");
        assertThat(listed.getContent()).extracting(TriggeredTradeSetupEntity::getId).containsExactly(initial.getId());

        tick(FUTURE, 298.2, 298.15, 298.25);
        var moved = trading.snapshot(FUTURE);
        assertThat(moved.atm()).extracting(AppNgTrading.Ticket::optionId).containsExactly(CALL_300, PUT_300);
        assertThat(moved.tickets()).extracting(AppNgTrading.Ticket::optionId).containsExactly(CALL_290, PUT_300);
        assertThat(moved.atm().getFirst().cmp()).isEqualTo(10.1);
        assertThat(moved.tickets().getFirst().cmp()).isEqualTo(14.2);
        var add = buy(CALL_290, true, initial.getId());
        trading.buy(add);
        assertThat(open()).hasSize(2).allMatch(leg -> leg.getScripCode() == CALL_290);
        assertThatThrownBy(() -> trading.buy(buy(CALL_290, true, initial.getId())))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("Position changed");

        long newest = open().stream().mapToLong(TriggeredTradeSetupEntity::getId).max().orElseThrow();
        trading.squareOff(newest, UUID.randomUUID(), null, null, false);
        assertThat(open()).isEmpty();
        assertThatThrownBy(() -> trading.buy(buy(CALL_290, false, 0)))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("ATM moved");
        trading.buy(buy(CALL_300, false, 0));
        assertThat(onlyPosition().getScripCode()).isEqualTo(CALL_300);
    }

    @Test
    void currentAtmAndPositionAddActOnExactContractsAndClosedHistoryUsesExitDate() {
        trading.buy(buy(CALL_290, false, 0), true);
        var current = trading.snapshot(FUTURE).atm().getFirst();
        assertThat(current.add()).isTrue();
        trading.buy(buy(CALL_290, true, current.revision()), true);

        tick(FUTURE, 298.2, 298.15, 298.25);
        long heldRevision = trading.snapshot(FUTURE).positionTickets().getFirst().revision();
        assertThatThrownBy(() -> trading.buy(buy(CALL_290, true, heldRevision), true))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("ATM moved");
        trading.buy(buy(CALL_290, true, heldRevision));
        trading.buy(buy(CALL_300, false, 0), true);

        assertThat(trading.snapshot(FUTURE).positionTickets())
                .extracting(AppNgTrading.Ticket::optionId).containsExactlyInAnyOrder(CALL_290, CALL_300);
        long closeRevision = open().stream().filter(leg -> leg.getScripCode() == CALL_290)
                .mapToLong(TriggeredTradeSetupEntity::getId).max().orElseThrow();
        trading.squareOff(closeRevision, UUID.randomUUID(), null, null, false);
        assertThat(onlyPosition().getScripCode()).isEqualTo(CALL_300);

        var page = org.springframework.data.domain.PageRequest.of(0, 2);
        List<String> closed = List.of("EXITED_SUCCESS");
        var today = LocalDate.now();
        var exits = engine.getRecentExecutionsForUser(null, closed, page, "simulator", "app_ng", today);
        assertThat(exits.getTotalElements()).isEqualTo(3);
        assertThat(exits.getContent()).hasSize(2).allMatch(leg -> leg.getScripCode() == CALL_290);
        assertThat(engine.getRecentExecutionsForUser(null, closed, page, "simulator", "app_ng", today.minusDays(1)))
                .isEmpty();
    }

    @Test
    void sameContractHasIndependentAccountFillsAddsAndExits() {
        when(sources.isSourceEnabledForUser(2L, "app_ng")).thenReturn(true);
        long firstAccount = credentials.findByAppUserId(1L).getFirst().getId();
        long secondAccount = credentials.findByAppUserId(2L).getFirst().getId();
        assertThatThrownBy(() -> trading.buy(buy(CALL_290, false, 0), true))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("Choose a Simulator account");
        trading.buy(buy(CALL_290, false, 0), true, firstAccount);
        tick(CALL_290, 15.2, 15.15, 15.25);
        trading.buy(buy(CALL_290, false, 0), true, secondAccount);

        var snapshot = trading.snapshot(FUTURE);
        assertThat(snapshot.accountPositions()).extracting(AppNgTrading.AccountTicket::brokerAccountId)
                .containsExactlyInAnyOrder(firstAccount, secondAccount);
        var fills = trading.streamFills(FUTURE);
        var first = fills.stream().filter(fill -> fill.brokerAccountId() == firstAccount).findFirst().orElseThrow();
        var second = fills.stream().filter(fill -> fill.brokerAccountId() == secondAccount).findFirst().orElseThrow();
        assertThat(first.actualEntryPrice()).isEqualTo(14.25);
        assertThat(second.actualEntryPrice()).isEqualTo(15.25);
        assertThatThrownBy(() -> trading.buy(buy(CALL_290, true, second.id()), false, firstAccount))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("Position changed");
        trading.buy(buy(CALL_290, true, first.id()), false, firstAccount);
        long anchor = open().stream().filter(fill -> fill.getBrokerCredentialsId().equals(firstAccount))
                .mapToLong(TriggeredTradeSetupEntity::getId).max().orElseThrow();
        assertThatThrownBy(() -> trading.squareOff(anchor, UUID.randomUUID(), null, null, false, secondAccount))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("different broker account");
        assertThatThrownBy(() -> trading.squareOff(anchor, UUID.randomUUID(), null, null, false))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("Choose a Simulator account");

        UUID limit = UUID.randomUUID();
        trading.squareOff(anchor, limit, 16.0, null, false, firstAccount);
        assertThat(open()).filteredOn(fill -> fill.getBrokerCredentialsId().equals(firstAccount))
                .hasSize(2).allMatch(fill -> limit.equals(fill.getAppNgLimitId()));
        assertThat(trades.findById(second.id()).orElseThrow().getAppNgLimitId()).isNull();
        trading.squareOff(anchor, UUID.randomUUID(), null, limit, true, firstAccount);
        trading.squareOff(anchor, UUID.randomUUID(), null, null, false, firstAccount);
        assertThat(onlyPosition().getId()).isEqualTo(second.id());
    }

    @Test
    void quickAtmBuysForEveryEligibleSubscriberWhetherTheyHoldTheStrikeOrNot() {
        when(sources.isSourceEnabledForUser(2L, "app_ng")).thenReturn(true);
        long firstAccount = credentials.findByAppUserId(1L).getFirst().getId();
        trading.buy(buy(CALL_290, false, 0), true, firstAccount);
        tick(CALL_290, 15.2, 15.15, 15.25);
        var quick = buy(CALL_290, false, 0);
        assertThat(trading.snapshot(FUTURE).subscriberAtm().getFirst().ready()).isTrue();
        assertThat(trading.buyForSubscribers(quick).message()).contains("2 Simulator accounts");
        assertThat(trading.buyForSubscribers(quick).message()).contains("2 Simulator accounts");
        assertThat(open()).hasSize(3);
        assertThat(open()).filteredOn(fill -> fill.getAppUserId() == 1L).hasSize(2);
        assertThat(open()).filteredOn(fill -> fill.getAppUserId() == 2L).hasSize(1);
        assertThat(open()).allMatch(fill -> fill.getAppUserId() == 1L || fill.getAppUserId() == 2L);

        long anchor = open().stream().filter(fill -> fill.getBrokerCredentialsId().equals(firstAccount))
                .mapToLong(TriggeredTradeSetupEntity::getId).max().orElseThrow();
        trading.squareOff(anchor, UUID.randomUUID(), 16.0, null, false, firstAccount);
        assertThat(trading.snapshot(FUTURE).subscriberAtm().getFirst().ready()).isFalse();
        assertThatThrownBy(() -> trading.buyForSubscribers(buy(CALL_290, false, 0)))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("working exit");
        assertThat(open()).hasSize(3);
        tick(FUTURE, 298.2, 298.15, 298.25);
        assertThat(trading.buyForSubscribers(buy(CALL_300, false, 0)).message()).contains("2 Simulator accounts");
        assertThat(open()).filteredOn(fill -> fill.getScripCode() == CALL_300).hasSize(2);
    }

    @Test
    void optInUsesAccountBrokerAndLiveAdmissionDoesNotClaimAFill() {
        var liveAdapter = mock(org.com.sharekhan.service.broker.BrokerService.class);
        when(liveAdapter.supportsMcxOptions()).thenReturn(true);
        when(brokers.getService("Sharekhan")).thenReturn(liveAdapter);

        var old = new AppNgTrading.Buy(UUID.randomUUID(), FUTURE, PUT_290, "PE", 1, false, 0);
        assertThat(trading.buyForSubscribers(old).message()).contains("1 Simulator account");
        assertThat(requests.findBySourceAndStatusIn("app_ng", List.of(TriggeredTradeStatus.ENTRY_SUBMITTING))).isEmpty();
        trades.deleteAll();
        var order = buy(CALL_290, false, 0);
        assertThat(trading.snapshot(FUTURE).eligibleAccounts()).isEqualTo(2);
        assertThat(trading.buyForSubscribers(order, true).message()).isEqualTo("1 live order queued · 1 Simulator fill");
        assertThat(trading.buyForSubscribers(order, true).message()).contains("1 live order queued");
        assertThat(onlyPosition().getAppUserId()).isEqualTo(1L);
        var pending = requests.findBySourceAndStatusIn("app_ng", List.of(TriggeredTradeStatus.ENTRY_SUBMITTING));
        assertThat(pending).singleElement().satisfies(req -> {
            assertThat(req.getAppUserId()).isEqualTo(3L);
            assertThat(req.getBrokerCredentialsId()).isEqualTo(credentials.findByAppUserId(3L).getFirst().getId());
            assertThat(req.getScripCode()).isEqualTo(CALL_290);
        });
        var first = onlyPosition();
        var secondAccount = credentials.findByAppUserId(3L).getFirst();
        var live = trades.saveAndFlush(TriggeredTradeSetupEntity.builder()
                .source("app_ng").status(TriggeredTradeStatus.EXECUTED).appUserId(3L)
                .brokerCredentialsId(secondAccount.getId()).scripCode(CALL_290).spotScripCode(FUTURE)
                .symbol("NATURALGAS").exchange("MX").strikePrice(290d).optionType("CE")
                .quantity(1250L).lots(1).actualEntryPrice(14.25).build());
        assertThatThrownBy(() -> trading.squareOff(live.getId(), UUID.randomUUID(), null, null, false, secondAccount.getId()))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("Update the app");
        trading.squareOff(live.getId(), UUID.randomUUID(), null, null, false, secondAccount.getId(), true);
        assertThat(trades.findById(live.getId()).orElseThrow().getStatus()).isEqualTo(TriggeredTradeStatus.EXIT_TRIGGERED);
        assertThat(trades.findById(first.getId()).orElseThrow().getStatus()).isEqualTo(TriggeredTradeStatus.EXECUTED);
        var entries = engine.getRecentExecutionsForUser(null, List.of("EXECUTED", "EXIT_TRIGGERED"),
                org.springframework.data.domain.PageRequest.of(0, 10), "app-ng-subscribers", "app_ng");
        assertThat(entries.getContent()).extracting(TriggeredTradeSetupEntity::getId)
                .containsExactlyInAnyOrder(first.getId(), live.getId());
        assertThat(trading.snapshot(FUTURE).subscriberAtm().getFirst().ready()).isFalse();
        assertThatThrownBy(() -> trading.buyForSubscribers(buy(CALL_290, false, 0), true))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("awaiting confirmation");
    }

    @Test
    void limitSurvivesAReadAndFillsOnlyWhenExecutableBidReachesTheLimit() {
        trading.buy(buy(CALL_290, false, 0));
        long held = onlyPosition().getId();
        assertThatThrownBy(() -> trading.squareOff(held, UUID.randomUUID(), 15.01, null, false))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("tick size");
        UUID limitAction = UUID.randomUUID();
        trading.squareOff(held, limitAction, 15.5, null, false);
        assertThat(onlyPosition().getAppNgLimitPrice()).isEqualTo(15.5);
        assertThat(onlyPosition().getAppNgLimitId()).isEqualTo(limitAction);
        assertThatThrownBy(() -> trading.squareOff(held, UUID.randomUUID(), null, null, false))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("working limit");
        assertThatThrownBy(() -> trading.squareOff(held, UUID.randomUUID(), null, UUID.randomUUID(), true))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("working limit changed");

        tick(CALL_290, 15.55, 15.45, 15.55);
        trading.checkLimits(FUTURE);
        assertThat(onlyPosition().getAppNgLimitPrice()).isEqualTo(15.5);
        trading.squareOff(held, UUID.randomUUID(), null, limitAction, true);
        assertThat(onlyPosition().getAppNgLimitPrice()).isNull();
        trading.squareOff(held, UUID.randomUUID(), 15.5, null, false);
        tick(CALL_290, 15.55, 15.5, 15.6);
        trading.checkLimits(FUTURE);
        assertThat(open()).isEmpty();
        assertThat(trades.findBySource("app_ng")).singleElement().satisfies(leg -> {
            assertThat(leg.getStatus()).isEqualTo(TriggeredTradeStatus.EXITED_SUCCESS);
            assertThat(leg.getExitPrice()).isEqualTo(15.5);
            assertThat(leg.getPnl()).isEqualTo(1_562.50);
        });
    }

    @Test
    void sharekhanLimitQueuesANewSellAndOnlyCancelsTheSelectedAccountOrder() {
        var sharekhan = configureSharekhan();
        trading.buy(buy(CALL_290, false, 0));
        long simulatorId = onlyPosition().getId();
        var account = credentials.findByAppUserId(3L).getFirst();
        var live = trades.saveAndFlush(TriggeredTradeSetupEntity.builder()
                .source("app_ng").status(TriggeredTradeStatus.EXECUTED).appUserId(3L)
                .brokerCredentialsId(account.getId()).scripCode(CALL_290).spotScripCode(FUTURE)
                .symbol("NATURALGAS").exchange("MX").strikePrice(290d).optionType("CE")
                .quantity(1250L).lots(1).actualEntryPrice(14.25).build());
        var limitId = UUID.randomUUID();
        assertThat(trading.squareOff(live.getId(), limitId, 50.0, null, false, account.getId(), true).message())
                .contains("queued for Sharekhan");
        var queued = trades.findById(live.getId()).orElseThrow();
        assertThat(queued.getStatus()).isEqualTo(TriggeredTradeStatus.EXIT_TRIGGERED);
        assertThat(queued.getExitReason()).isEqualTo(AppNgTrading.BROKER_LIMIT_EXIT);
        assertThat(queued.getAppNgLimitId()).isEqualTo(limitId);
        assertThat(trades.findById(simulatorId).orElseThrow().getAppNgLimitPrice()).isNull();

        when(sharekhan.placeExitOrder(any(), any(), eq(50d))).thenReturn(org.com.sharekhan.dto.OrderPlacementResult.builder()
                .success(true).orderId("12345").status("Pending").build());
        engine.squareOff(queued, 50d, AppNgTrading.BROKER_LIMIT_EXIT);
        var placed = trades.findById(live.getId()).orElseThrow();
        assertThat(placed.getStatus()).isEqualTo(TriggeredTradeStatus.EXIT_ORDER_PLACED);
        assertThat(placed.getExitOrderId()).isEqualTo("12345");
        assertThat(trading.streamFills(FUTURE)).anySatisfy(fill -> {
            assertThat(fill.id()).isEqualTo(live.getId());
            assertThat(fill.brokerLimitCancellable()).isTrue();
            assertThat(fill.brokerLimitOrderId()).isEqualTo("12345");
        });
        assertThatThrownBy(() -> trading.squareOff(live.getId(), UUID.randomUUID(), null, limitId, true, 999L, true))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("different broker account");
        assertThat(trading.squareOff(live.getId(), UUID.randomUUID(), null, limitId, true, account.getId(), true).message())
                .contains("cancellation queued");
        var awaiting = trades.findById(live.getId()).orElseThrow();
        assertThat(awaiting.getExitOrderId()).isEqualTo("12345");
        assertThat(awaiting.getAppNgLimitPrice()).isEqualTo(50d);
        assertThat(awaiting.getReason()).isEqualTo(AppNgTrading.CANCEL_QUEUED);
        assertThat(trades.releaseInactiveAppNgLimit(live.getId(), "other-order")).isZero();
        assertThat(trades.releaseInactiveAppNgLimit(live.getId(), "12345")).isEqualTo(1);
        entityManager.clear();
        var restored = trades.findById(live.getId()).orElseThrow();
        assertThat(restored.getStatus()).isEqualTo(TriggeredTradeStatus.EXECUTED);
        assertThat(restored.getExitOrderId()).isNull();
        assertThat(restored.getAppNgLimitId()).isNull();
        trading.checkLimits(FUTURE);
        assertThat(trades.findById(live.getId()).orElseThrow().getStatus()).isEqualTo(TriggeredTradeStatus.EXECUTED);
    }

    @Test
    void addedLotsUseOneBrokerSellAndAllocateOneVerifiedFillAcrossEntries() {
        var sharekhan = configureSharekhan();
        var account = credentials.findByAppUserId(3L).getFirst();
        trading.buy(buy(CALL_290, false, 0));
        var first = filledSharekhanLeg(account, 1, 14d);
        var second = filledSharekhanLeg(account, 2, 15d);
        var action = UUID.randomUUID();
        trading.squareOff(second.getId(), action, 17d, null, false, account.getId(), true);
        trading.squareOff(second.getId(), action, 17d, null, false, account.getId(), true);
        var member = trades.findById(first.getId()).orElseThrow();
        var anchor = trades.findById(second.getId()).orElseThrow();
        assertThat(member.getStatus()).isEqualTo(TriggeredTradeStatus.EXIT_TRIGGERED);
        assertThat(member.getExitReason()).isEqualTo(AppNgTrading.BROKER_LIMIT_MEMBER);
        assertThat(member.getReason()).isNull();
        assertThat(anchor.getReason()).isEqualTo(AppNgBrokerOrders.QUEUED);

        when(sharekhan.placeExitOrder(any(), any(), eq(17d))).thenReturn(org.com.sharekhan.dto.OrderPlacementResult.builder()
                .success(true).orderId("12345").status("Fully Executed").executedPrice(17d).build());
        engine.squareOff(anchor, 17d, AppNgTrading.BROKER_LIMIT_EXIT);
        verify(sharekhan).placeExitOrder(argThat(order -> order.getId().equals(anchor.getId())
                && order.getQuantity() == 3750 && order.getLots() == 3), any(), eq(17d));
        var placed = trades.findById(anchor.getId()).orElseThrow();
        assertThat(placed.getStatus()).isEqualTo(TriggeredTradeStatus.EXIT_ORDER_PLACED);
        assertThat(placed.getQuantity()).isEqualTo(2500);

        var now = java.time.LocalDateTime.now();
        assertThat(limitGroup.filled(placed, "other-order", 3750, 17d, now)).isEmpty();
        assertThat(limitGroup.filled(placed, "12345", 2500, 17d, now)).isEmpty();
        var summary = limitGroup.filled(placed, "12345", 3750, 17d, now).orElseThrow();
        assertThat(summary.lots()).isEqualTo(3);
        assertThat(summary.averageEntry()).isEqualByComparingTo("14.6667");
        assertThat(summary.exitPrice()).isEqualByComparingTo("17");
        assertThat(summary.pnl()).isEqualByComparingTo("8750");
        assertThat(limitGroup.filled(placed, "12345", 3750, 17d, now)).isEmpty();
        assertThat(trades.findAllById(List.of(first.getId(), second.getId()))).allSatisfy(leg -> {
            assertThat(leg.getStatus()).isEqualTo(TriggeredTradeStatus.EXITED_SUCCESS);
            assertThat(leg.getExitPrice()).isEqualTo(17d);
        }).extracting(TriggeredTradeSetupEntity::getPnl).containsExactlyInAnyOrder(3750d, 5000d);
        assertThat(trades.findById(first.getId()).orElseThrow().getExitOrderId()).isNull();
        assertThat(onlyPosition().getBrokerCredentialsId()).isNotEqualTo(account.getId());
    }

    @Test
    void groupCancellationTargetsOneOrderAndRestoresAllLegs() throws Throwable {
        var sharekhan = configureSharekhan();
        var account = credentials.findByAppUserId(3L).getFirst();
        var first = filledSharekhanLeg(account, 1, 14d);
        var second = filledSharekhanLeg(account, 1, 15d);
        var action = UUID.randomUUID();
        trading.squareOff(second.getId(), action, 17d, null, false, account.getId(), true);
        when(sharekhan.placeExitOrder(any(), any(), eq(17d))).thenReturn(org.com.sharekhan.dto.OrderPlacementResult.builder()
                .success(true).orderId("45678").status("Pending").build());
        engine.squareOff(trades.findById(second.getId()).orElseThrow(), 17d, AppNgTrading.BROKER_LIMIT_EXIT);
        trading.squareOff(second.getId(), UUID.randomUUID(), null, action, true, account.getId(), true);
        assertThat(trades.updateAppNgLimitCancel(second.getId(), "45678", AppNgTrading.CANCEL_QUEUED,
                AppNgTrading.CANCEL_SUBMITTED)).isOne();
        when(sharekhan.cancelAppNgLimit(any(), any(), eq("45678"))).thenReturn(true);
        assertThat(engine.cancelAppNgBrokerLimit(second.getId(), "45678")).isTrue();
        verify(sharekhan).cancelAppNgLimit(argThat(order -> order.getQuantity() == 2500
                && order.getBrokerCredentialsId().equals(account.getId())), any(), eq("45678"));

        var anchor = trades.findById(second.getId()).orElseThrow();
        assertThat(limitGroup.cancelled(anchor, "other-order")).isFalse();
        assertThat(limitGroup.cancelled(anchor, "45678")).isTrue();
        verify(exitSubmissions).inactive(second.getId(), account.getId(), "45678");
        assertThat(trades.findAllById(List.of(first.getId(), second.getId()))).allSatisfy(leg -> {
            assertThat(leg.getStatus()).isEqualTo(TriggeredTradeStatus.EXECUTED);
            assertThat(leg.getExitReason()).isNull();
            assertThat(leg.getAppNgLimitId()).isNull();
            assertThat(leg.getExitOrderId()).isNull();
        });
    }

    @Test
    void unsentGroupExpiresTogetherAndASeparateEndOfDayResetCannotReleaseAMember() {
        configureSharekhan();
        var account = credentials.findByAppUserId(3L).getFirst();
        var first = filledSharekhanLeg(account, 1, 14d);
        var second = filledSharekhanLeg(account, 1, 15d);
        trading.squareOff(second.getId(), UUID.randomUUID(), 17d, null, false, account.getId(), true);
        assertThat(engine.resetNonIntradayExitOrderIfInactive(first.getId()))
                .isEqualTo(TradeExecutionService.EndOfDayExitResetResult.SKIPPED_NOT_ELIGIBLE);
        assertThat(trades.claimAppNgExit(second.getId(), AppNgBrokerOrders.QUEUED, AppNgBrokerOrders.SUBMITTING)).isOne();
        var anchor = trades.findById(second.getId()).orElseThrow();
        assertThat(engine.expireAppNgLimitGroup(anchor)).isTrue();
        assertThat(trades.findAllById(List.of(first.getId(), second.getId()))).allSatisfy(leg -> {
            assertThat(leg.getStatus()).isEqualTo(TriggeredTradeStatus.EXECUTED);
            assertThat(leg.getAppNgLimitId()).isNull();
        });
    }

    private SharekhanBrokerService configureSharekhan() {
        var sharekhan = mock(SharekhanBrokerService.class);
        when(sharekhan.getBroker()).thenReturn(org.com.sharekhan.enums.Broker.SHAREKHAN);
        when(sharekhan.supportsMcxOptions()).thenReturn(true);
        when(brokers.getService("Sharekhan")).thenReturn(sharekhan);
        ReflectionTestUtils.setField(engine, "brokerServiceFactory", new BrokerServiceFactory(List.of(simulator, sharekhan)));
        return sharekhan;
    }

    private TriggeredTradeSetupEntity filledSharekhanLeg(BrokerCredentialsEntity account, int lots, double entry) {
        return trades.saveAndFlush(TriggeredTradeSetupEntity.builder()
                .source("app_ng").status(TriggeredTradeStatus.EXECUTED).appUserId(account.getAppUserId())
                .brokerCredentialsId(account.getId()).scripCode(CALL_290).spotScripCode(FUTURE)
                .symbol("NATURALGAS").exchange("MX").strikePrice(290d).optionType("CE")
                .quantity(1250L * lots).lots(lots).actualEntryPrice(entry).build());
    }

    private void saveAccount(long user, String broker) {
        credentials.save(BrokerCredentialsEntity.builder().appUserId(user).brokerName(broker).active(true).build());
    }

    private void saveScript(int id, String type, String side, Double strike, LocalDate expiry) {
        scripts.save(ScriptMasterEntity.builder().scripCode(id).exchange("MX").tradingSymbol("NATURALGAS")
                .instrumentType(type).optionType(side).strikePrice(strike).lotSize(1250).tickSize(.05)
                .expiry(expiry.format(DateTimeFormatter.ofPattern("dd/MM/uuuu"))).build());
    }

    private void tick(int id, double ltp, double bid, double ask) {
        quotes.recordQuote(id, bid, ask, ltp, "SHAREKHAN_WS", "MX", "scrip:" + id, 2500d, 2500d);
    }

    private List<TriggeredTradeSetupEntity> open() {
        return trades.findBySourceAndStatusIn("app_ng", List.of(TriggeredTradeStatus.EXECUTED));
    }

    private TriggeredTradeSetupEntity onlyPosition() {
        var legs = open();
        assertThat(legs).hasSize(1);
        return legs.getFirst();
    }

    private AppNgTrading.Buy buy(int optionId, boolean add, long revision) {
        return new AppNgTrading.Buy(UUID.randomUUID(), FUTURE, optionId, "CE", 1, add, revision);
    }

}
