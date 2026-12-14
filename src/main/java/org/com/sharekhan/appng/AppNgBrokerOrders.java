package org.com.sharekhan.appng;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.com.sharekhan.repository.TriggerTradeRequestRepository;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.com.sharekhan.service.BrokerRoutingService;
import org.com.sharekhan.service.OrderExecutionDispatcher;
import org.com.sharekhan.service.SourceBrokerPolicy;
import org.com.sharekhan.service.TradeExecutionService;
import org.com.sharekhan.service.TradingMessageService;
import org.com.sharekhan.service.broker.BrokerServiceFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.util.Objects;

import static org.com.sharekhan.appng.AppNgMarket.MARKET_ZONE;
import static org.com.sharekhan.appng.AppNgTrading.LIMIT_EXIT;
import static org.com.sharekhan.appng.AppNgTrading.SOURCE;
import static org.com.sharekhan.enums.TriggeredTradeStatus.*;

@Component
@RequiredArgsConstructor
@Slf4j
class AppNgBrokerOrders {
    static final String QUEUED = "APP_NG_BROKER_QUEUED";
    static final String SUBMITTING = "APP_NG_BROKER_SUBMITTING";

    record Entry(long requestId) {}
    record Exit(long tradeId) {}

    private final AppNgMarket market;
    private final TriggerTradeRequestRepository requests;
    private final TriggeredTradeSetupRepository trades;
    private final BrokerCredentialsRepository credentials;
    private final BrokerRoutingService routing;
    private final SourceBrokerPolicy brokerPolicy;
    private final TradingMessageService sources;
    private final BrokerServiceFactory brokers;
    private final TradeExecutionService execution;
    private final OrderExecutionDispatcher dispatcher;
    private final ApplicationEventPublisher events;

    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${app.app-ng.broker-dispatch-recovery-ms:3000}")
    void dispatchCommittedIntents() {
        requests.findTop50BySourceAndStatusAndReasonOrderByIdAsc(SOURCE, ENTRY_SUBMITTING, QUEUED)
                .forEach(request -> entryCommitted(new Entry(request.getId())));
        trades.findTop50BySourceAndStatusAndReasonOrderByIdAsc(SOURCE, EXIT_TRIGGERED, QUEUED)
                .forEach(trade -> exitCommitted(new Exit(trade.getId())));
    }

    @TransactionalEventListener
    void entryCommitted(Entry entry) {
        if (!dispatcher.submit("ENTRY:app_ng:" + entry.requestId(), () -> submitEntry(entry.requestId()))) {
            log.warn("App NG entry request {} is queued for review", entry.requestId());
        }
    }

    void submitEntry(long id) {
        if (requests.claimAppNgSubmission(id, QUEUED, SUBMITTING) != 1) return;
        try {
            var request = requests.findById(id).orElseThrow();
            var account = credentials.findById(request.getBrokerCredentialsId()).orElse(null);
            if (account == null || !Objects.equals(account.getAppUserId(), request.getAppUserId())
                    || !routing.isEnabledForAutomatedTrading(account)
                    || !sources.isSourceEnabledForUser(account.getAppUserId(), SOURCE)
                    || !brokerPolicy.allows(account.getAppUserId(), SOURCE, account.getBrokerName())
                    || brokers.getService(account.getBrokerName()) == null
                    || !brokers.getService(account.getBrokerName()).supportsMcxOptions()) {
                requests.claimIfStatusEqualsWithOutcome(id, ENTRY_SUBMITTING.name(), REJECTED.name(),
                        "APP_NG_ACCOUNT_NO_LONGER_ELIGIBLE", "No broker order submitted.");
                return;
            }
            var now = LocalDateTime.now(MARKET_ZONE);
            var book = market.book(request.getScripCode());
            if (request.getCreatedAt().isBefore(now.minusSeconds(15)) || book.isEmpty()
                    || book.get().getBestAsk() > request.getEntryPrice()) {
                requests.claimIfStatusEqualsWithOutcome(id, ENTRY_SUBMITTING.name(), REJECTED.name(),
                        "APP_NG_ENTRY_QUOTE_CHANGED", "No broker order submitted. The admitted ask is no longer executable.");
                return;
            }
            var trade = TriggeredTradeSetupEntity.builder()
                    .triggerRequestId(id).appUserId(request.getAppUserId()).brokerCredentialsId(request.getBrokerCredentialsId())
                    .source(SOURCE).symbol(request.getSymbol()).exchange(request.getExchange()).entryAction("BUY")
                    .scripCode(request.getScripCode()).spotScripCode(request.getSpotScripCode())
                    .instrumentType(request.getInstrumentType()).expiry(request.getExpiry())
                    .strikePrice(request.getStrikePrice()).optionType(request.getOptionType())
                    .lots(request.getLots()).originalLots(request.getLots()).quantity(request.getQuantity())
                    .entryPrice(request.getEntryPrice()).intraday(false).tslEnabled(false).useSpotForEntry(false).build();
            var result = execution.execute(trade, request.getEntryPrice(), now);
            if (result == null) {
                requests.claimIfStatusEqualsWithOutcome(id, ENTRY_SUBMITTING.name(), ENTRY_SUBMITTING.name(),
                        "APP_NG_ENTRY_RECONCILIATION_REQUIRED", "Broker confirmation unavailable; this request will not be replayed.");
            } else if (result.getStatus() == REJECTED) {
                execution.syncLinkedEntryRequestStatus(result, REJECTED);
            }
        } catch (Exception failed) {
            log.warn("App NG entry request {} needs broker reconciliation", id, failed);
        } finally {
            events.publishEvent(new AppNgStream.PositionChanged());
        }
    }

    @TransactionalEventListener
    void exitCommitted(Exit exit) {
        if (!dispatcher.submit("EXIT:app_ng:" + exit.tradeId(), () -> submitExit(exit.tradeId()))) {
            log.warn("App NG exit {} is queued for review", exit.tradeId());
        }
    }

    void submitExit(long id) {
        if (trades.claimAppNgExit(id, QUEUED, SUBMITTING) != 1) return;
        try {
            var trade = trades.findById(id).orElseThrow();
            var book = market.book(trade.getScripCode());
            if (trade.getExitClaimedAt() == null || trade.getExitClaimedAt().isBefore(LocalDateTime.now(MARKET_ZONE).minusSeconds(15))
                    || book.isEmpty() || (LIMIT_EXIT.equals(trade.getExitReason())
                    && book.get().getBestBid() < trade.getAppNgLimitPrice())) {
                trade.setStatus(EXECUTED);
                trade.setReason(null);
                trades.save(trade);
                return;
            }
            double limit = LIMIT_EXIT.equals(trade.getExitReason())
                    ? trade.getAppNgLimitPrice() : book.get().getBestBid();
            execution.squareOff(trade, limit, trade.getExitReason());
        } catch (Exception failed) {
            log.warn("App NG exit {} needs broker reconciliation", id, failed);
        } finally {
            events.publishEvent(new AppNgStream.PositionChanged());
        }
    }
}
