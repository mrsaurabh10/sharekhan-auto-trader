package org.com.sharekhan.service;

import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.exception.EntryNotReadyException;
import org.com.sharekhan.service.broker.BrokerService;
import org.com.sharekhan.strategy.instrument.*;
import org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TradeExecutionServiceThreeCandleTest {
    @Test void entryPlacementAndRepricingRejectExpiredSignalsAndChangedAtmContracts() {
        var service=mock(TradeExecutionService.class,CALLS_REAL_METHODS);var quotes=mock(QuoteCacheService.class);
        var resolver=mock(StrategyInstrumentResolver.class);var underlyingQuotes=mock(ThreeCandleQuotes.class);var broker=mock(BrokerService.class);
        var now=LocalDateTime.of(2026,11,30,19,1);var instant=now.atZone(NiftyThreeCandleRules.IST).toInstant();
        ReflectionTestUtils.setField(service,"entryClock",Clock.fixed(instant,NiftyThreeCandleRules.IST));
        ReflectionTestUtils.setField(service,"quoteCacheService",quotes);ReflectionTestUtils.setField(service,"threeCandleInstruments",resolver);ReflectionTestUtils.setField(service,"threeCandleQuotes",underlyingQuotes);
        var future=ScriptMasterEntity.builder().scripCode(1).build();
        var option=ScriptMasterEntity.builder().scripCode(2).exchange("MX").optionType("CE").expiry("24/12/2026").strikePrice(300d).lotSize(1250).tickSize(.1).build();
        var selected=new StrategyInstrumentResolver.Instrument("MX","NATURALGAS",future,List.of(option),LocalDate.of(2026,12,24),LocalTime.of(9,0),LocalTime.of(23,0),LocalTime.of(23,20));
        when(resolver.resolve("MX","NATURALGAS",now.toLocalDate())).thenReturn(selected);
        when(quotes.getSnapshot(1)).thenReturn(Optional.of(QuoteCacheService.QuoteSnapshot.builder().scripCode(1).lastTradedPrice(300.2)
                .lastLtpAt(instant).ltpSource("SHAREKHAN_WS").ltpExchange("MX").ltpProviderIdentity("scrip:1").build()));
        when(underlyingQuotes.current(1,"MX")).thenAnswer(c->quotes.getSnapshot(1).orElse(null));
        when(underlyingQuotes.cached(1,"MX")).thenAnswer(c->quotes.getSnapshot(1).orElse(null));
        when(underlyingQuotes.fresh(any(),anyInt(),anyString(),any())).thenAnswer(c->ThreeCandleEntryGuard.fresh(c.getArgument(0),c.getArgument(1),c.getArgument(2),c.getArgument(3)));
        when(quotes.getSharekhanSnapshot(2)).thenReturn(Optional.of(QuoteCacheService.QuoteSnapshot.builder().scripCode(2).bestBid(9.9).bestAsk(10d).askQuantity(69d)
                .coherentBook(true).bookSource("SHAREKHAN_WS").bookExchange("MX").bookProviderIdentity("scrip:2").lastBookAt(instant).build()));
        var trade=TriggeredTradeSetupEntity.builder().source(NiftyThreeCandleRules.COMMODITY_SOURCE).symbol("NATURALGAS").exchange("MX")
                .scripCode(2).lots(1).quantity(1250L).spotScripCode(1).optionType("CE").expiry("24/12/2026").strikePrice(300d).stopLoss(298d).target1(303d)
                .strategyDecision("THREE_CANDLE_V1|MX|1|2026-11-30T19:00|CE|300.1|298.0").build();
        FnoMoverEntryRiskPolicy.Check check=ReflectionTestUtils.invokeMethod(service,"checkFnoEntryRisk",trade);
        assertTrue(check.applies());assertTrue(check.allowed());
        trade.setUseSpotForEntry(true);trade.setEntryPrice(300.4); // Retreated from the snapshot but still above frozen300.1 breakout.
        var staleRaw=mock(org.com.sharekhan.cache.LtpCacheService.class);ReflectionTestUtils.setField(service,"ltpCacheService",staleRaw);
        when(staleRaw.getLtp(1)).thenReturn(1d);
        Boolean stillValid=ReflectionTestUtils.invokeMethod(service,"isEntrySignalStillValid",trade);assertTrue(stillValid);
        verifyNoInteractions(staleRaw);
        var goodBook=quotes.getSharekhanSnapshot(2);when(quotes.getSharekhanSnapshot(2)).thenReturn(Optional.empty());
        check=ReflectionTestUtils.invokeMethod(service,"checkFnoEntryRisk",trade);assertFalse(check.allowed());
        when(quotes.getSharekhanSnapshot(2)).thenReturn(goodBook);
        trade.setQuantity(1L);check=ReflectionTestUtils.invokeMethod(service,"checkFnoEntryRisk",trade);assertFalse(check.allowed());trade.setQuantity(1250L);
        option.setScripCode(3); // Nearest listed ATM identity changed while waiting for execution.
        check=ReflectionTestUtils.invokeMethod(service,"checkFnoEntryRisk",trade);assertFalse(check.allowed());
        assertThrows(EntryNotReadyException.class,()->ReflectionTestUtils.invokeMethod(service,"attemptEntryPlacement",trade,10d,null,broker,false));
        option.setScripCode(2);
        ReflectionTestUtils.setField(service,"entryClock",Clock.fixed(instant.plusSeconds(240),NiftyThreeCandleRules.IST));
        check=ReflectionTestUtils.invokeMethod(service,"checkFnoEntryRisk",trade);assertFalse(check.allowed());
        assertEquals("THREE_CANDLE_SIGNAL_EXPIRED_OR_INVALID",check.reason());
        assertFalse((Boolean)ReflectionTestUtils.invokeMethod(service,"isEntrySignalStillValid",trade));
        verifyNoInteractions(broker);
    }
    @Test void fixedUnderlyingTargetsNeverApplyAnEquityPremiumFloorDuringExitOrChase() {
        var service=mock(TradeExecutionService.class,CALLS_REAL_METHODS);
        for(String source:List.of(NiftyThreeCandleRules.GENERIC_SOURCE,NiftyThreeCandleRules.COMMODITY_SOURCE)) {
            var t=TriggeredTradeSetupEntity.builder().source(source).actualEntryPrice(21.9).quantity(1250L).lots(1)
                    .optionType("CE").exchange("MX").useSpotForTarget(true).exitReason("TARGET_HIT").build();
            Double price=ReflectionTestUtils.invokeMethod(service,"applySpotTargetExitFloor",t,21.8,"TARGET_HIT");assertEquals(21.8,price);
            price=ReflectionTestUtils.invokeMethod(service,"applySpotTargetExitFloor",t,21.8,"EXIT_CHASE");assertEquals(21.8,price);
        }
    }

    @Test void synchronousStrategySubmissionIsProtectedFromOrphanRecoveryUntilCompletion() {
        var service=mock(TradeExecutionService.class,CALLS_REAL_METHODS);var repo=mock(org.com.sharekhan.repository.TriggerTradeRequestRepository.class);
        ReflectionTestUtils.setField(service,"triggerTradeRequestRepository",repo);
        ReflectionTestUtils.setField(service,"preparedStrategyEntriesInFlight",java.util.concurrent.ConcurrentHashMap.newKeySet());
        ReflectionTestUtils.setField(service,"brokerTriggerEntriesInFlight",java.util.concurrent.ConcurrentHashMap.newKeySet());
        var request=TriggerTradeRequestEntity.builder().id(99L).status(org.com.sharekhan.enums.TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION).build();
        when(repo.claimIfStatusEquals(99L,"PLACED_PENDING_CONFIRMATION","TRIGGERED")).thenAnswer(c->{
            assertTrue(service.isBrokerTriggerEntryInFlight(99L));throw new EntryNotReadyException("Controlled claim failure; no submission");
        });
        assertThrows(EntryNotReadyException.class,()->ReflectionTestUtils.invokeMethod(service,"executePreparedTriggeredRequest",request));
        assertFalse(service.isBrokerTriggerEntryInFlight(99L));
    }

}
