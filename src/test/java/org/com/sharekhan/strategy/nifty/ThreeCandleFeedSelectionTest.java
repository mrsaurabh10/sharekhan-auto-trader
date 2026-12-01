package org.com.sharekhan.strategy.nifty;

import org.com.sharekhan.entity.*;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.repository.*;
import org.com.sharekhan.strategy.StrategySupport;
import org.com.sharekhan.strategy.instrument.StrategyInstrumentResolver;
import org.com.sharekhan.strategy.mcx.NaturalGasMarketData;
import org.com.sharekhan.ws.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreeCandleFeedSelectionTest {
    @Test void independentInstrumentFeedsSurvivePauseAndAnotherSubscriptionsMissingMetadata() {
        var subs=mock(StrategySubscriptionRepository.class);var trades=mock(TriggeredTradeSetupRepository.class);
        var scripts=mock(ScriptMasterRepository.class);var support=mock(StrategySupport.class);
        var resolver=mock(StrategyInstrumentResolver.class);var data=mock(NaturalGasMarketData.class);
        var connector=new NiftyThreeCandleFeedLifecycleTest.TestConnector();var feeds=new WebSocketSubscriptionHelper(connector);
        var lifecycle=new NiftyThreeCandleFeedLifecycle(subs,trades,support,scripts,feeds);
        ReflectionTestUtils.setField(lifecycle,"instruments",resolver);ReflectionTestUtils.setField(lifecycle,"commodityData",data);
        var ng=StrategySubscriptionEntity.builder().id(1L).templateId(NiftyThreeCandleRules.TEMPLATE).symbol("NATURALGAS").exchange("MX").status("ACTIVE").build();
        var missing=StrategySubscriptionEntity.builder().id(2L).templateId(NiftyThreeCandleRules.TEMPLATE).symbol("MISSING").exchange("BC").status("ACTIVE").build();
        var underlying=ScriptMasterEntity.builder().scripCode(100).exchange("MX").tradingSymbol("NATURALGAS").build();
        var instrument=new StrategyInstrumentResolver.Instrument("MX","NATURALGAS",underlying,List.of(),LocalDate.now(),LocalTime.of(9,0),LocalTime.of(23,0),LocalTime.of(23,20));
        when(subs.findByStatusInOrderByIdDesc(anyList())).thenReturn(List.of(ng,missing));
        when(resolver.resolve(eq("MX"),eq("NATURALGAS"),any())).thenReturn(instrument);
        when(resolver.resolve(eq("BC"),eq("MISSING"),any())).thenThrow(new IllegalArgumentException("No listed contract"));
        lifecycle.reconcile();assertTrue(feeds.getActiveScripKeys().contains("MX100"));verify(data).watch(100);
        var position=TriggeredTradeSetupEntity.builder().id(50L).source(NiftyThreeCandleRules.COMMODITY_SOURCE)
                .status(TriggeredTradeStatus.EXECUTED).spotScripCode(100).build();
        when(trades.findBySource(NiftyThreeCandleRules.COMMODITY_SOURCE)).thenReturn(List.of(position));
        when(scripts.findByScripCode(100)).thenReturn(underlying);ng.setStatus("PAUSED");lifecycle.reconcile();
        assertTrue(feeds.getActiveScripKeys().contains("MX100"));
        assertTrue(connector.frames.stream().anyMatch(frame->frame.contains("full")&&frame.contains("MX100")));
        assertFalse(connector.frames.stream().anyMatch(frame->frame.contains("ltp")&&frame.contains("MX100")));
        int beforeReconnect=connector.frames.size();feeds.connectionLost();feeds.restoreOwnedLtpFeeds();
        assertEquals(beforeReconnect+1,connector.frames.size());assertTrue(connector.frames.getLast().contains("full"));
        position.setStatus(TriggeredTradeStatus.EXITED_SUCCESS);lifecycle.reconcile();assertFalse(feeds.getActiveScripKeys().contains("MX100"));
        verifyNoInteractions(support);
    }
}
