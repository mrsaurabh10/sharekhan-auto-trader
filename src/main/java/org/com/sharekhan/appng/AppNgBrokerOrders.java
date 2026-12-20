package org.com.sharekhan.appng;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.exception.EntryNotReadyException;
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
import static org.com.sharekhan.appng.AppNgTrading.*;
import static org.com.sharekhan.enums.TriggeredTradeStatus.*;

@Component
@RequiredArgsConstructor
@Slf4j
class AppNgBrokerOrders {
    static final String QUEUED = "APP_NG_BROKER_QUEUED";
    static final String SUBMITTING = "APP_NG_BROKER_SUBMITTING";

    record Entry(long requestId) {}
    record Exit(long tradeId) {}
    record Cancel(long tradeId, String brokerOrderId) {}

    private final AppNgMarket market;
    private final AppNgSharekhanSession brokerSession;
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
        for (var instrument : AppInstrument.values()) dispatch(instrument.source);
    }

    private void dispatch(String source) {
        requests.findTop50BySourceAndStatusAndReasonOrderByIdAsc(source, ENTRY_SUBMITTING, QUEUED)
                .forEach(request -> entryCommitted(new Entry(request.getId())));
        trades.findTop50BySourceAndStatusAndReasonOrderByIdAsc(source, EXIT_TRIGGERED, QUEUED)
                .forEach(trade -> exitCommitted(new Exit(trade.getId())));
        trades.findTop50BySourceAndStatusAndReasonOrderByIdAsc(source, EXIT_ORDER_PLACED, CANCEL_QUEUED)
                .forEach(trade -> cancelCommitted(new Cancel(trade.getId(), trade.getExitOrderId())));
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
                    || !sources.isSourceEnabledForUser(account.getAppUserId(), request.getSource())
                    || !brokerPolicy.allows(account.getAppUserId(), request.getSource(), account.getBrokerName())
                    || brokers.getService(account.getBrokerName()) == null
                    || !supports(brokers.getService(account.getBrokerName()), request.getSource())) {
                requests.claimIfStatusEqualsWithOutcome(id, ENTRY_SUBMITTING.name(), REJECTED.name(),
                        "APP_NG_ACCOUNT_NO_LONGER_ELIGIBLE", "No broker order submitted.");
                return;
            }
            if (!brokerSession.ready(request.getAppUserId(), request.getBrokerCredentialsId())) {
                requests.claimIfStatusEqualsWithOutcome(id, ENTRY_SUBMITTING.name(), REJECTED.name(),
                        "APP_NG_ACCOUNT_NOT_READY", "Could not reconnect the broker account. No order submitted.");
                return;
            }
            var now = LocalDateTime.now(MARKET_ZONE);
            market.register(request.getScripCode(), request.getSource());
            var book = market.book(request.getScripCode());
            if (request.getCreatedAt().isBefore(now.minusSeconds(15)) || book.isEmpty()
                    || book.get().getBestAsk() > request.getEntryPrice()) {
                requests.claimIfStatusEqualsWithOutcome(id, ENTRY_SUBMITTING.name(), REJECTED.name(),
                        "APP_NG_ENTRY_QUOTE_CHANGED", "No broker order submitted. The admitted ask is no longer executable.");
                return;
            }
            var trade = TriggeredTradeSetupEntity.builder()
                    .triggerRequestId(id).appUserId(request.getAppUserId()).brokerCredentialsId(request.getBrokerCredentialsId())
                    .source(request.getSource()).symbol(request.getSymbol()).exchange(request.getExchange()).entryAction("BUY")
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
        } catch (EntryNotReadyException blocked) {
            requests.claimIfStatusEqualsWithOutcome(id, ENTRY_SUBMITTING.name(), REJECTED.name(),
                    EntryNotReadyException.NO_ORDER_REASON, blocked.getMessage());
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

    @TransactionalEventListener
    void cancelCommitted(Cancel cancel) {
        if (!dispatcher.submit("EXIT:app_ng:cancel:" + cancel.tradeId(), () -> submitCancel(cancel))) {
            log.warn("App NG cancellation {} is queued", cancel.tradeId());
        }
    }

    void submitCancel(Cancel cancel) {
        long id = cancel.tradeId();
        String orderId = cancel.brokerOrderId();
        if (!confirmedBrokerOrderId(orderId)
                || trades.updateAppNgLimitCancel(id, orderId, CANCEL_QUEUED, CANCEL_SUBMITTED) != 1) return;
        try {
            var trade = trades.findById(id).orElse(null);
            if (trade == null || !brokerSession.ready(trade.getAppUserId(), trade.getBrokerCredentialsId())
                    || !execution.cancelAppNgBrokerLimit(id, orderId))
                trades.updateAppNgLimitCancel(id, orderId, CANCEL_SUBMITTED, null);
        } catch (com.sharekhan.http.exceptions.SharekhanAPIException | Exception failed) {
            log.warn("App NG cancellation for trade {} order {} awaits broker reconciliation", id, orderId);
        } finally {
            events.publishEvent(new AppNgStream.PositionChanged());
        }
    }

    void submitExit(long id) {
        if (trades.claimAppNgExit(id, QUEUED, SUBMITTING) != 1) return;
        try {
            var trade = trades.findById(id).orElseThrow();
            boolean nativeLimit = brokerLimit(trade);
            if (expired(trade) || !brokerSession.ready(trade.getAppUserId(), trade.getBrokerCredentialsId())
                    || expired(trade)) {
                if (!nativeLimit || !execution.expireAppNgLimitGroup(trade))
                    restoreUnsentExit(trade, nativeLimit);
                return;
            }
            if (nativeLimit) {
                execution.squareOff(trade, trade.getAppNgLimitPrice(), BROKER_LIMIT_EXIT);
                return;
            }
            market.register(trade.getScripCode(), trade.getSource());
            var book = market.book(trade.getScripCode());
            boolean softwareLimit = LIMIT_EXIT.equals(trade.getExitReason());
            if (book.isEmpty() || (softwareLimit && book.get().getBestBid() < trade.getAppNgLimitPrice())) {
                restoreUnsentExit(trade, false);
                return;
            }
            execution.squareOff(trade, softwareLimit ? trade.getAppNgLimitPrice() : book.get().getBestBid(), trade.getExitReason());
        } catch (Exception failed) {
            log.warn("App NG exit {} needs broker reconciliation", id, failed);
        } finally {
            events.publishEvent(new AppNgStream.PositionChanged());
        }
    }

    private boolean expired(TriggeredTradeSetupEntity trade) {
        return trade.getExitClaimedAt() == null
                || trade.getExitClaimedAt().isBefore(LocalDateTime.now(MARKET_ZONE).minusSeconds(15));
    }

    private void restoreUnsentExit(TriggeredTradeSetupEntity trade, boolean nativeLimit) {
        trade.setStatus(EXECUTED);
        trade.setReason(null);
        if (nativeLimit) {
            trade.setAppNgLimitPrice(null);
            trade.setAppNgLimitId(null);
            trade.setExitReason(null);
            trade.setExitClaimedAt(null);
        }
        trades.save(trade);
    }
}
