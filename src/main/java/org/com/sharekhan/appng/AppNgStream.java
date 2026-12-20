package org.com.sharekhan.appng;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
@Slf4j
public class AppNgStream extends TextWebSocketHandler {
    public record QuoteChanged(int scripCode) {}
    public record PositionChanged() {}
    private record Mark(double price, Instant time) {}
    private record Frame(AppNgTrading.Snapshot screen, Map<Integer, Mark> marks,
                         java.util.List<AppNgMarket.Candle> candles, java.util.List<AppNgTrading.OpenFill> fills, Instant asOf) {}

    private final AppNgMarket market;
    private final AppNgTrading trading;
    private final ObjectMapper json;
    private final Map<String, Client> clients = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor dispatcher = executor();

    private static ScheduledThreadPoolExecutor executor() {
        var executor = new ScheduledThreadPoolExecutor(2);
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private final class Client {
        final WebSocketSession socket;
        final int future;
        final int minutes;
        Set<Integer> codes;
        Set<Integer> dashboard;
        java.time.LocalDate selected;
        boolean queued;
        boolean positionChange;
        boolean chartChange;
        boolean dirty;
        boolean closed;
        java.util.concurrent.ScheduledFuture<?> expiry;

        Client(WebSocketSession socket, int future, int minutes) {
            this.socket = new ConcurrentWebSocketSessionDecorator(socket, 4000, 262144);
            this.future = future;
            this.minutes = minutes;
            this.codes = Set.of();
        }

        synchronized void quote(int code) {
            if (code == future || codes.contains(code)) wake(code == future, false, true);
        }

        synchronized void wake(boolean chart, boolean positions, boolean debounceExpiry) {
            if (closed) return;
            dirty = true;
            chartChange |= chart;
            positionChange |= positions;
            if (debounceExpiry) {
                if (expiry != null) expiry.cancel(false);
                expiry = dispatcher.schedule(() -> wake(true, false, false), 16, TimeUnit.SECONDS);
            }
            if (queued) return;
            queued = true;
            dispatcher.schedule(this::flush, 650, TimeUnit.MILLISECONDS);
        }

        void flush() {
            boolean chart;
            boolean positions;
            synchronized (this) {
                if (closed) return;
                dirty = false;
                chart = chartChange;
                positions = positionChange;
                chartChange = false;
                positionChange = false;
            }
            try {
                if (dashboard != null) {
                    var quotes = market.dashboard(dashboard);
                    synchronized (this) {
                        if (closed) return;
                        market.retainStream("app-ng-stream:" + socket.getId(), future, codes, dashboard);
                        codes = dashboard;
                        socket.sendMessage(new TextMessage(json.writeValueAsString(Map.of("dashboard", quotes))));
                    }
                    return;
                }
                var screen = selected == null ? trading.snapshot(future) : trading.snapshot(future, selected);
                var next = new HashSet<Integer>();
                next.add(future);
                screen.atm().forEach(ticket -> next.add(ticket.optionId()));
                screen.positionTickets().forEach(ticket -> next.add(ticket.optionId()));
                var marks = new HashMap<Integer, Mark>();
                for (var held : screen.positionTickets()) {
                    market.exactLtp(held.optionId()).ifPresent(quote -> marks.put(held.optionId(),
                            new Mark(quote.getLastTradedPrice(), quote.getLastLtpAt())));
                }
                var frame = new Frame(screen, marks, chart ? market.chart(future, minutes, true) : null,
                        positions ? trading.streamFills(future) : null, Instant.now());
                synchronized (this) {
                    if (closed) return;
                    market.retainStream("app-ng-stream:" + socket.getId(), future, codes, next);
                    codes = next;
                    socket.sendMessage(new TextMessage(json.writeValueAsString(frame)));
                }
            } catch (Exception failure) {
                log.warn("app_ng stream update failed ({})", failure.getClass().getSimpleName());
                stop(CloseStatus.SERVER_ERROR);
            } finally {
                synchronized (this) {
                    queued = false;
                    if (dirty) wake(false, false, false);
                }
            }
        }

        synchronized void stop(CloseStatus status) {
            if (closed) return;
            closed = true;
            clients.remove(socket.getId(), this);
            if (expiry != null) expiry.cancel(false);
            market.retainStream("app-ng-stream:" + socket.getId(), future, codes, Set.of());
            try {
                if (socket.isOpen()) socket.close(status);
            } catch (Exception ignored) {
                // The peer may already have closed the transport.
            }
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        try {
            if (session.getPrincipal() == null || session.getUri() == null) {
                session.close(CloseStatus.POLICY_VIOLATION);
                return;
            }
            var query = org.springframework.web.util.UriComponentsBuilder.fromUri(session.getUri()).build().getQueryParams();
            int future = Integer.parseInt(query.getFirst("futureId"));
            int minutes = Integer.parseInt(query.getFirst("minutes"));
            if (minutes != 5 && minutes != 15) throw new IllegalArgumentException();
            var client = new Client(session, future, minutes);
            if (future == 0) {
                var board = new HashSet<Integer>();
                for (var instrument : market.instruments()) {
                    if (!instrument.contracts().isEmpty()) board.add(instrument.contracts().getFirst().id());
                }
                client.dashboard = Set.copyOf(board);
            } else if (AppInstrument.of(future).spot != 0) {
                market.indexChain(future, false);
                if (query.getFirst("expiry") != null)
                    client.selected = java.time.LocalDate.parse(query.getFirst("expiry"));
            } else {
                market.future(market.chain(), future);
            }
            clients.put(session.getId(), client);
            client.wake(true, true, true);
        } catch (Exception invalid) {
            try {
                session.close(CloseStatus.BAD_DATA);
            } catch (Exception ignored) {
                // No resources are retained on a rejected handshake.
            }
        }
    }

    @EventListener
    public void quote(QuoteChanged quote) {
        clients.values().forEach(client -> client.quote(quote.scripCode()));
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void positionsChanged(PositionChanged ignored) {
        clients.values().forEach(client -> client.wake(false, true, false));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        var client = clients.get(session.getId());
        if (client != null) client.stop(status);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        afterConnectionClosed(session, CloseStatus.SERVER_ERROR);
    }

    @PreDestroy
    void shutdown() {
        clients.values().forEach(client -> client.stop(CloseStatus.GOING_AWAY));
        dispatcher.shutdownNow();
    }
}
