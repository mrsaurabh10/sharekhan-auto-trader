package org.com.sharekhan.strategy.instrument;

import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.ws.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreeCandleOptionFeedsTest {
    final Instant now=Instant.parse("2026-12-01T10:30:14Z");
    ScriptMasterEntity option(int code){return ScriptMasterEntity.builder().scripCode(code).exchange("MX").optionType("CE").build();}
    @Test void demandIsIdempotentSurvivesReconnectAndExpiresWithoutInterruptingAnotherOwner() {
        var connector=mock(WebSocketConnector.class);when(connector.isConnected()).thenReturn(true);when(connector.trySend(anyString())).thenReturn(true);
        var helper=new WebSocketSubscriptionHelper(connector);var service=new ThreeCandleOptionFeeds(helper);
        ReflectionTestUtils.setField(service,"clock",Clock.fixed(now,ZoneOffset.UTC));
        assertTrue(service.warm("signal",option(586597),now.plusSeconds(286)));
        assertTrue(service.warm("signal",option(586597),now.plusSeconds(286)));
        verify(connector,times(1)).trySend(contains("\"full\""));
        helper.retainFullFeed("trade","MX586597");helper.connectionLost();helper.restoreOwnedLtpFeeds();
        verify(connector,times(2)).trySend(contains("\"full\""));
        ReflectionTestUtils.setField(service,"clock",Clock.fixed(now.plusSeconds(286),ZoneOffset.UTC));service.expire();
        assertTrue(helper.getActiveScripKeys().contains("MX586597"));
        verify(connector,never()).trySend(contains("unsubscribe"));
        helper.releaseFullFeed("trade");verify(connector).trySend(contains("unsubscribe"));
    }
    @Test void changingAtmTransfersOnlyThisOwnerAndInvalidOrExpiredDemandIsRejected() {
        var feeds=mock(WebSocketSubscriptionService.class);when(feeds.retainFullFeed(anyString(),anyString())).thenReturn(true);
        var service=new ThreeCandleOptionFeeds(feeds);ReflectionTestUtils.setField(service,"clock",Clock.fixed(now,ZoneOffset.UTC));
        assertFalse(service.refresh("missing",option(1)));
        assertTrue(service.warm("signal",option(1),now.plusSeconds(60)));assertTrue(service.warm("signal",option(2),now.plusSeconds(60)));
        service.refresh("signal",option(2));verify(feeds).refreshFullFeed("signal","MX2");
        verify(feeds).retainFullFeed("signal","MX1");verify(feeds).retainFullFeed("signal","MX2");
        assertFalse(service.warm("bad",option(3),now));assertFalse(service.warm("bad",option(3),now.plusSeconds(301)));
        var invalid=option(4);invalid.setOptionType("FUT");assertFalse(service.warm("bad",invalid,now.plusSeconds(60)));
        ReflectionTestUtils.setField(service,"clock",Clock.fixed(now.plusSeconds(60),ZoneOffset.UTC));service.expire();service.expire();
        verify(feeds,times(1)).releaseFullFeed("signal");
    }
}
