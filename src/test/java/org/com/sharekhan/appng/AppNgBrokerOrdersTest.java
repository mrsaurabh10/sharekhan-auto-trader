package org.com.sharekhan.appng;

import org.com.sharekhan.cache.QuoteCacheService.QuoteSnapshot;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.entity.TriggerTradeRequestEntity;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.com.sharekhan.repository.TriggerTradeRequestRepository;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.com.sharekhan.service.BrokerRoutingService;
import org.com.sharekhan.service.OrderExecutionDispatcher;
import org.com.sharekhan.service.SourceBrokerPolicy;
import org.com.sharekhan.service.TradeExecutionService;
import org.com.sharekhan.service.TradingMessageService;
import org.com.sharekhan.service.broker.BrokerService;
import org.com.sharekhan.service.broker.BrokerServiceFactory;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.com.sharekhan.appng.AppNgBrokerOrders.QUEUED;
import static org.com.sharekhan.appng.AppNgBrokerOrders.SUBMITTING;
import static org.com.sharekhan.enums.TriggeredTradeStatus.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AppNgBrokerOrdersTest {
    private final AppNgMarket market = mock(AppNgMarket.class);
    private final AppNgSharekhanSession brokerSession = mock(AppNgSharekhanSession.class);
    private final TriggerTradeRequestRepository requests = mock(TriggerTradeRequestRepository.class);
    private final TriggeredTradeSetupRepository trades = mock(TriggeredTradeSetupRepository.class);
    private final BrokerCredentialsRepository credentials = mock(BrokerCredentialsRepository.class);
    private final BrokerRoutingService routing = mock(BrokerRoutingService.class);
    private final SourceBrokerPolicy policy = mock(SourceBrokerPolicy.class);
    private final TradingMessageService sources = mock(TradingMessageService.class);
    private final BrokerServiceFactory brokers = mock(BrokerServiceFactory.class);
    private final TradeExecutionService execution = mock(TradeExecutionService.class);
    private final AppNgBrokerOrders worker = new AppNgBrokerOrders(market, brokerSession, requests, trades, credentials, routing, policy,
            sources, brokers, execution, mock(OrderExecutionDispatcher.class), mock(ApplicationEventPublisher.class));

    @org.junit.jupiter.api.BeforeEach
    void brokerSessionReady() {
        when(brokerSession.ready(any(), any())).thenReturn(true);
    }

    @Test
    void liveBuyUsesDurableRequestAndOriginalCredentialOnce() {
        admitSharekhanEntry();
        when(execution.execute(any(), eq(26.5), any())).thenReturn(TriggeredTradeSetupEntity.builder()
                .triggerRequestId(10L).status(PLACED_PENDING_CONFIRMATION).build());

        worker.submitEntry(10);
        worker.submitEntry(10);
        verify(execution).execute(argThat(trade -> trade.getTriggerRequestId() == 10
                && trade.getBrokerCredentialsId() == 2 && trade.getAppUserId() == 1), eq(26.5), any());
        verify(execution, never()).syncLinkedEntryRequestStatus(any(), any());
    }

    @Test
    void preSubmissionAccountFailureClearsWaitingForBrokerConfirmation() {
        admitSharekhanEntry();
        var blocked = new org.com.sharekhan.exception.EntryNotReadyException("Broker connection expired.");
        when(execution.execute(any(), eq(26.5), any())).thenThrow(blocked);

        worker.submitEntry(10);

        verify(requests).claimIfStatusEqualsWithOutcome(10L, ENTRY_SUBMITTING.name(), REJECTED.name(),
                org.com.sharekhan.exception.EntryNotReadyException.NO_ORDER_REASON, blocked.getMessage());
        verify(requests, never()).claimIfStatusEqualsWithOutcome(eq(10L), eq(ENTRY_SUBMITTING.name()),
                eq(ENTRY_SUBMITTING.name()), anyString(), anyString());
    }

    @Test
    void failedReconnectDoesNotSubmitTheBuy() {
        admitSharekhanEntry();
        when(brokerSession.ready(1L, 2L)).thenReturn(false);
        worker.submitEntry(10);
        verifyNoInteractions(execution);
        verify(requests).claimIfStatusEqualsWithOutcome(10L, ENTRY_SUBMITTING.name(), REJECTED.name(),
                "APP_NG_ACCOUNT_NOT_READY", "Could not reconnect the broker account. No order submitted.");
    }

    private void admitSharekhanEntry() {
        var request = TriggerTradeRequestEntity.builder().id(10L).scripCode(100).spotScripCode(101)
                .appUserId(1L).brokerCredentialsId(2L).entryPrice(26.5).lots(1).quantity(1250L)
                .createdAt(LocalDateTime.now(AppNgMarket.MARKET_ZONE)).source("app_ng").build();
        var account = BrokerCredentialsEntity.builder().id(2L).appUserId(1L).brokerName("Sharekhan").build();
        var adapter = mock(BrokerService.class);
        var quote = QuoteSnapshot.builder().bestAsk(26.5).build();
        when(requests.claimAppNgSubmission(10, QUEUED, SUBMITTING)).thenReturn(1, 0);
        when(requests.findById(10L)).thenReturn(Optional.of(request));
        when(credentials.findById(2L)).thenReturn(Optional.of(account));
        when(routing.isEnabledForAutomatedTrading(account)).thenReturn(true);
        when(policy.allows(1L, "app_ng", "Sharekhan")).thenReturn(true);
        when(sources.isSourceEnabledForUser(1L, "app_ng")).thenReturn(true);
        when(brokers.getService("Sharekhan")).thenReturn(adapter);
        when(adapter.supportsMcxOptions()).thenReturn(true);
        when(market.book(100)).thenReturn(Optional.of(quote));
    }

    @Test
    void pendingLimitSubmitsOnlyItsOriginalLegAtTheReservedMinimum() {
        var leg = TriggeredTradeSetupEntity.builder().id(20L).scripCode(100).brokerCredentialsId(2L)
                .appUserId(1L).exitReason(AppNgTrading.LIMIT_EXIT).appNgLimitPrice(28d)
                .exitClaimedAt(LocalDateTime.now(AppNgMarket.MARKET_ZONE)).status(EXIT_TRIGGERED).build();
        var quote = QuoteSnapshot.builder().bestBid(29d).build();
        when(trades.claimAppNgExit(20, QUEUED, SUBMITTING)).thenReturn(1, 0);
        when(trades.findById(20L)).thenReturn(Optional.of(leg));
        when(market.book(100)).thenReturn(Optional.of(quote));

        worker.submitExit(20);
        worker.submitExit(20);
        verify(execution).squareOff(leg, 28d, AppNgTrading.LIMIT_EXIT);
    }
    @Test
    void restingSellSubmitsAtTheChosenLimitWithoutReadingTheQuote() {
        var leg = TriggeredTradeSetupEntity.builder().id(21L).scripCode(100).source("app_ng")
                .appUserId(1L).brokerCredentialsId(2L).exitReason(AppNgTrading.BROKER_LIMIT_EXIT)
                .appNgLimitPrice(28d).exitClaimedAt(LocalDateTime.now(AppNgMarket.MARKET_ZONE))
                .status(EXIT_TRIGGERED).build();
        when(trades.claimAppNgExit(21, QUEUED, SUBMITTING)).thenReturn(1, 0);
        when(trades.findById(21L)).thenReturn(Optional.of(leg));

        worker.submitExit(21);
        worker.submitExit(21);
        verifyNoInteractions(market);
        verify(execution).squareOff(leg, 28d, AppNgTrading.BROKER_LIMIT_EXIT);
    }

    @Test
    void cancellationClaimsOnlyTheExactBrokerOrderOnce() throws Throwable {
        when(trades.updateAppNgLimitCancel(21, "1234", AppNgTrading.CANCEL_QUEUED, AppNgTrading.CANCEL_SUBMITTED))
                .thenReturn(1, 0);
        when(trades.findById(21L)).thenReturn(Optional.of(TriggeredTradeSetupEntity.builder()
                .id(21L).appUserId(1L).brokerCredentialsId(2L).build()));
        when(execution.cancelAppNgBrokerLimit(21, "1234")).thenReturn(true);

        worker.submitCancel(new AppNgBrokerOrders.Cancel(21, "unrelated"));
        worker.submitCancel(new AppNgBrokerOrders.Cancel(21, "1234"));
        worker.submitCancel(new AppNgBrokerOrders.Cancel(21, "1234"));
        verify(execution).cancelAppNgBrokerLimit(21, "1234");
        verifyNoMoreInteractions(execution);
    }
}
