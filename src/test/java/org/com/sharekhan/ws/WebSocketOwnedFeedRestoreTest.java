package org.com.sharekhan.ws;

import jakarta.websocket.*;
import org.com.sharekhan.auth.TokenStoreService;
import org.com.sharekhan.cache.*;
import org.com.sharekhan.service.*;
import org.com.sharekhan.util.CryptoService;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebSocketOwnedFeedRestoreTest {
    final WebSocketConnector connector=new WebSocketConnector();
    final WebSocketSubscriptionHelper feeds=new WebSocketSubscriptionHelper(connector);
    final TradeExecutionService execution=mock(TradeExecutionService.class);
    final QuoteCacheService quotes=new QuoteCacheService();
    final ApplicationEventPublisher events=mock(ApplicationEventPublisher.class);
    final WebSocketClientService client=new WebSocketClientService(mock(TokenStoreService.class),mock(CryptoService.class),mock(PriceTriggerService.class),
            execution,connector,mock(LtpWebSocketHandler.class),feeds,quotes,new LtpCacheService(),events);
    WebSocketOwnedFeedRestoreTest(){
        ReflectionTestUtils.setField(client,"scripExecutorManager",mock(ScripExecutorManager.class));
        ReflectionTestUtils.setField(client,"scriptMasterRepository",mock(ScriptMasterRepository.class));
    }
    Session session(RemoteEndpoint.Basic remote){var session=mock(Session.class);when(session.isOpen()).thenReturn(true);when(session.getBasicRemote()).thenReturn(remote);return session;}
    @Test void reconnectRestoresStrategyOnlyDemandBeforeTradesAndConfirmsOnlyAnActualTick() throws Exception {
        feeds.retainLtpFeed("NIFTY_3C_SUB:188","NC20000");var remote=mock(RemoteEndpoint.Basic.class);var first=session(remote);
        client.onOpen(first);
        var order=inOrder(remote,execution);
        order.verify(remote).sendText("{\"action\":\"subscribe\",\"key\":[\"feed\",\"ack\"],\"value\":[\"\"]}");
        order.verify(remote).sendText("{\"action\":\"feed\",\"key\":[\"ltp\"],\"value\":[\"NC20000\"]}");
        order.verify(execution).subscribeForOpenTrades();
        quotes.recordQuote(20000,null,null,25000d,"SHOONYA","NC","26000:Nifty 50",null,null);
        assertEquals("WAITING_FOR_TICKS",feeds.ltpFeedStatus("NC20000").get("state"));
        client.onMessage("{\"message\":\"feed\",\"data\":{\"scripCode\":20000,\"exchange\":\"NC\",\"ltp\":25001}}");
        assertEquals("RECEIVING",feeds.ltpFeedStatus("NC20000").get("state"));
        var replacement=session(remote);client.onOpen(replacement);
        assertEquals("WAITING_FOR_TICKS",feeds.ltpFeedStatus("NC20000").get("state"));
        client.onClose(first,new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE,"old session"));
        assertTrue(client.isConnected());
        verify(remote,times(2)).sendText("{\"action\":\"feed\",\"key\":[\"ltp\"],\"value\":[\"NC20000\"]}");
    }
    @Test void unsentInitialSubscriptionClosesTheSocketAndKeepsDesiredStrategyDemand() throws Exception {
        feeds.retainLtpFeed("NIFTY_3C_SUB:188","NC20000");var remote=mock(RemoteEndpoint.Basic.class);var session=session(remote);
        doThrow(new java.io.IOException("test")).when(remote).sendText(anyString());client.onOpen(session);
        verify(session).close();assertFalse(client.isConnected());verifyNoInteractions(execution);
        assertTrue(feeds.getActiveScripKeys().contains("NC20000"));assertEquals("DISCONNECTED",feeds.ltpFeedStatus("NC20000").get("state"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"20000,NC","26009,NC","999901,BC"})
    void indexUpdatesFollowSnapshotAndDriveChartAndDashboard(int code, String exchange) {
        String key = exchange + code;
        feeds.retainLtpFeed("app-ng:"+code,key);
        client.onOpen(session(mock(RemoteEndpoint.Basic.class)));
        client.onMessage("""
                {"message":"feed","data":{"exchangeCode":"%s","scripCode":%d,"ltp":25000}}
                """.formatted(exchange,code));
        for (int i=1;i<=3;i++) {
            client.onMessage("""
                    {"message":"indices","data":{"exchangeCode":"%s","scripCode":%d,"idxCode":%d,"ltp":%d,"lastUpdTime":%d}}
                    """.formatted(exchange,code,code,25000+i,java.time.Instant.now().getEpochSecond()));
            var quote=quotes.getSharekhanSnapshot(code).orElseThrow();
            assertEquals(25000d+i,quote.getLastTradedPrice());
            assertEquals(exchange,quote.getLtpExchange());
            assertEquals("SHAREKHAN_WS",quote.getLtpSource());
            assertEquals("RECEIVING",feeds.ltpFeedStatus(key).get("state"));
        }
        verify(events,times(4)).publishEvent(any(org.com.sharekhan.appng.AppChartData.Tick.class));
        verify(events,times(4)).publishEvent(any(org.com.sharekhan.appng.AppNgStream.QuoteChanged.class));
    }

    @Test void inconsistentOrOldIndexDataDoesNotRefreshTheQuote() {
        client.onMessage("""
                {"message":"indices","data":[
                 {"scripCode":20000,"exchangeCode":"BC","ltp":105},
                 {"scripCode":20000,"exchangeCode":"NC","idxCode":26009,"ltp":123},
                 {"scripCode":20000,"exchangeCode":"NC","lastUpdTime":10,"ltp":125},
                 {"scripCode":20000,"exchangeCode":"NC","ltp":0},
                 {"scripCode":20000,"ltp":120},
                 {"scripCode":50000,"exchangeCode":"NC","ltp":123}]}
                """);
        assertTrue(quotes.getSharekhanSnapshot(20000).isEmpty());
        assertTrue(quotes.getSharekhanSnapshot(50000).isEmpty());
        verifyNoInteractions(events);
    }

    @Test void silentIndexIsRetriedOnlyWhileOwnedAndNeverMarkedFreshBySending() throws Exception {
        var remote=mock(RemoteEndpoint.Basic.class);
        var start=java.time.Instant.parse("2026-12-21T05:00:00Z");
        var zone=java.time.ZoneOffset.UTC;
        ReflectionTestUtils.setField(feeds,"fullFeedClock",java.time.Clock.fixed(start,zone));
        client.onOpen(session(remote));
        feeds.retainLtpFeed("board","NC26009");
        feeds.retainLtpFeed("other","NF22222");
        clearInvocations(remote);
        feeds.refreshSilentIndices();
        verifyNoInteractions(remote);
        ReflectionTestUtils.setField(feeds,"fullFeedClock",java.time.Clock.fixed(start.plusSeconds(16),zone));
        feeds.refreshSilentIndices();
        feeds.refreshSilentIndices();
        verify(remote).sendText(contains("NC26009"));
        verifyNoMoreInteractions(remote);
        assertEquals("WAITING_FOR_TICKS",feeds.ltpFeedStatus("NC26009").get("state"));
        feeds.recordLtpReceived("NC26009",start.plusSeconds(30));
        ReflectionTestUtils.setField(feeds,"fullFeedClock",java.time.Clock.fixed(start.plusSeconds(34),zone));
        feeds.refreshSilentIndices();
        verifyNoMoreInteractions(remote);
        feeds.releaseLtpFeed("board");
        clearInvocations(remote);
        ReflectionTestUtils.setField(feeds,"fullFeedClock",java.time.Clock.fixed(start.plusSeconds(60),zone));
        feeds.refreshSilentIndices();
        verifyNoInteractions(remote);
    }
}
