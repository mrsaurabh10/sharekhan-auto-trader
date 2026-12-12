package org.com.sharekhan.appng;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.URI;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AppNgStreamTest {
    @Test
    void streamsInitialStateRelevantQuotesAndCommittedPositionChanges() throws Exception {
        var market = mock(AppNgMarket.class);
        var trading = mock(AppNgTrading.class);
        var json = new ObjectMapper().findAndRegisterModules();
        var stream = new AppNgStream(market, trading, json);
        var socket = mock(WebSocketSession.class);
        var messages = new LinkedBlockingQueue<String>();
        when(socket.getPrincipal()).thenReturn(() -> "simulator-admin");
        when(socket.getId()).thenReturn("test");
        when(socket.getUri()).thenReturn(URI.create("http://localhost/api/trades/app-ng/stream?futureId=123&minutes=5"));
        when(socket.isOpen()).thenReturn(true);
        doAnswer(invocation -> {
            messages.add(invocation.<TextMessage>getArgument(0).getPayload());
            return null;
        }).when(socket).sendMessage(any());
        var option = new AppNgTrading.Ticket(456, 370, "CE", "23/12/2026", 25d, true, true, 9);
        when(trading.snapshot(123)).thenReturn(new AppNgTrading.Snapshot(new AppNgMarket.Price(370, true),
                List.of(option), List.of(option), 1, List.of(option)));
        when(market.chart(123, 5, true)).thenReturn(List.of(new AppNgMarket.Candle("2026-12-12T09:00", 369, 371, 368, 370)));
        when(trading.streamFills(123)).thenReturn(List.of());
        try {
            stream.afterConnectionEstablished(socket);
            var initial = json.readTree(messages.poll(4, TimeUnit.SECONDS));
            assertThat(initial.path("screen").path("atm").get(0).path("optionId").asInt()).isEqualTo(456);
            assertThat(initial.path("candles").size()).isEqualTo(1);
            assertThat(initial.path("fills").isArray()).isTrue();

            stream.quote(new AppNgStream.QuoteChanged(999));
            assertThat(messages.poll(850, TimeUnit.MILLISECONDS)).isNull();
            stream.quote(new AppNgStream.QuoteChanged(456));
            var optionMark = json.readTree(messages.poll(4, TimeUnit.SECONDS));
            assertThat(optionMark.path("candles").isNull()).isTrue();
            assertThat(optionMark.path("fills").isNull()).isTrue();

            stream.positionsChanged(new AppNgStream.PositionChanged());
            var positionUpdate = json.readTree(messages.poll(4, TimeUnit.SECONDS));
            assertThat(positionUpdate.path("fills").isArray()).isTrue();
            assertThat(positionUpdate.path("candles").isNull()).isTrue();
        } finally {
            stream.shutdown();
        }
    }
}
