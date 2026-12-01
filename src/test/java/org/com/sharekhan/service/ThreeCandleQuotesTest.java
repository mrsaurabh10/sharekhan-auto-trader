package org.com.sharekhan.service;

import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.repository.*;
import org.com.sharekhan.strategy.instrument.*;
import org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules;
import org.com.sharekhan.ws.WebSocketSubscriptionService;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ThreeCandleQuotesTest {
    final Instant now=Instant.parse("2026-12-01T04:01:00Z");
    final Clock clock=Clock.fixed(now,ZoneOffset.UTC);
    final QuoteCacheService cache=mock(QuoteCacheService.class);
    final ScriptMasterRepository scripts=mock(ScriptMasterRepository.class);
    final ShoonyaQuoteService shoonya=mock(ShoonyaQuoteService.class);
    final MStockLtpService mstock=mock(MStockLtpService.class);
    final MStockInstrumentResolver resolver=mock(MStockInstrumentResolver.class);
    final WebSocketSubscriptionService websocket=mock(WebSocketSubscriptionService.class);
    final SpotQuoteService spots=new SpotQuoteService(cache,scripts,shoonya,mstock,resolver,websocket,clock);
    final ThreeCandleQuotes quotes=new ThreeCandleQuotes(cache,spots);
    final ScriptMasterEntity sensex=ScriptMasterEntity.builder().scripCode(999901).exchange("BC").tradingSymbol("SENSEX").build();
    @BeforeEach void setup() {
        ReflectionTestUtils.setField(quotes,"clock",clock);
        when(scripts.findByScripCode(999901)).thenReturn(sensex);
        when(websocket.getActiveScripKeys()).thenReturn(Set.of("BC999901"));
    }
    QuoteCacheService.QuoteSnapshot ws(int code,String exchange,Instant at) {
        return QuoteCacheService.QuoteSnapshot.builder().scripCode(code).ltpExchange(exchange).ltpSource("SHAREKHAN_WS")
                .ltpProviderIdentity("scrip:"+code).lastTradedPrice(84001d).lastLtpAt(at).build();
    }
    QuoteCacheService.QuoteSnapshot fallback() {
        when(cache.getSharekhanSnapshot(999901)).thenReturn(Optional.of(ws(999901,"BC",now.minusSeconds(3600))));
        when(shoonya.getExactQuote(sensex)).thenReturn(Optional.of(new ShoonyaQuoteService.ExactQuote(
                new ShoonyaQuoteService.LiveQuote("SENSEX","1","SENSEX","1",84001d,null,null),"BSE",now,now.minusSeconds(60),now)));
        return quotes.current(999901,"BC");
    }
    @Test void sensexUsesIssuedFallbackAndRetainsProviderIdentityAndFreshness() {
        var q=fallback();assertNotNull(q);assertEquals("SHOONYA",q.getLtpSource());assertEquals("1:SENSEX",q.getLtpProviderIdentity());
        assertTrue(quotes.fresh(q,999901,"BC",now));assertSame(q,quotes.cached(999901,"BC"));
        assertFalse(quotes.fresh(q,999901,"BC",now.plusSeconds(6)));
        assertFalse(quotes.fresh(q,999901,"BC",now.minusSeconds(1)));
        assertFalse(quotes.fresh(q,999901,"NC",now));assertFalse(quotes.fresh(q,999902,"BC",now));
        assertEquals(true,quotes.diagnostics(999901,"BC").get("accepted"));
        verify(shoonya,times(1)).getExactQuote(sensex);verifyNoInteractions(mstock);
    }
    @Test void arbitraryFallbackLabelsCannotEnterEvenAfterARealQuoteWasIssued() {
        var q=fallback();var fake=QuoteCacheService.QuoteSnapshot.builder().scripCode(999901).ltpExchange("BC").ltpSource(q.getLtpSource())
                .ltpProviderIdentity(q.getLtpProviderIdentity()).lastTradedPrice(q.getLastTradedPrice()).lastLtpAt(now).build();
        when(cache.getSnapshot(999901)).thenReturn(Optional.of(fake));assertFalse(quotes.fresh(fake,999901,"BC",now));
        assertSame(q,quotes.current(999901,"BC"));
    }
    @Test void mcxUsesDedicatedWebsocketLaneAndRejectsMissingOrConflictingIdentity() {
        var q=ws(578249,"MX",now);when(cache.getSharekhanSnapshot(578249)).thenReturn(Optional.of(q));
        when(cache.getSnapshot(578249)).thenReturn(Optional.of(ws(578249,"NF",now)));
        assertSame(q,quotes.current(578249,"MX"));assertSame(q,quotes.cached(578249,"MX"));assertTrue(quotes.fresh(q,578249,"MX",now));
        assertFalse(quotes.fresh(ws(578249,null,now),578249,"MX",now));
        assertFalse(quotes.fresh(ws(578249,"NF",now),578249,"MX",now));
        assertFalse(quotes.fresh(q,1,"MX",now));assertFalse(quotes.fresh(q,578249,"MX",now.plusSeconds(6)));
        assertFalse(quotes.fresh(ws(578249,"MX",now.plusSeconds(1)),578249,"MX",now));
        verifyNoInteractions(shoonya,mstock,scripts,websocket);
    }
    @Test void sameTrustedFallbackPassesAdmissionAndRepricingWhileExpiredSignalsAndChangedAtmDoNot() {
        var q=fallback();var local=LocalDateTime.ofInstant(now,NiftyThreeCandleRules.IST);
        var option=ScriptMasterEntity.builder().scripCode(20).exchange("BF").optionType("CE").expiry("03/12/2026").strikePrice(84000d).lotSize(20).build();
        var instrument=new StrategyInstrumentResolver.Instrument("BC","SENSEX",sensex,List.of(option),LocalDate.of(2026,12,3),LocalTime.of(9,15),LocalTime.of(15,30),LocalTime.of(15,20));
        var trade=TriggeredTradeSetupEntity.builder().source(NiftyThreeCandleRules.GENERIC_SOURCE).symbol("SENSEX").exchange("BF").scripCode(20).lots(1).quantity(20L)
                .spotScripCode(999901).optionType("CE").expiry("03/12/2026").strikePrice(84000d).stopLoss(83900d).target1(84200d)
                .strategyDecision("THREE_CANDLE_V1|BC|999901|2026-12-01T09:30|CE|84000.05|83900.0").build();
        assertFalse(ThreeCandleEntryGuard.valid(trade,q,local));
        assertTrue(ThreeCandleEntryGuard.valid(trade,q,local,quotes::fresh));
        var execution=mock(TradeExecutionService.class,CALLS_REAL_METHODS);var instruments=mock(StrategyInstrumentResolver.class);
        ReflectionTestUtils.setField(execution,"entryClock",Clock.fixed(now,NiftyThreeCandleRules.IST));
        ReflectionTestUtils.setField(execution,"quoteCacheService",cache);
        when(cache.getSharekhanSnapshot(20)).thenReturn(Optional.of(QuoteCacheService.QuoteSnapshot.builder().scripCode(20).bestBid(99d).bestAsk(100d).askQuantity(20d)
                .coherentBook(true).bookSource("SHAREKHAN_WS").bookExchange("BF").bookProviderIdentity("scrip:20").lastBookAt(now).build()));
        ReflectionTestUtils.setField(execution,"threeCandleQuotes",quotes);ReflectionTestUtils.setField(execution,"threeCandleInstruments",instruments);
        when(instruments.resolve("BC","SENSEX",local.toLocalDate())).thenReturn(instrument);
        FnoMoverEntryRiskPolicy.Check check=ReflectionTestUtils.invokeMethod(execution,"checkFnoEntryRisk",trade);assertTrue(check.allowed());
        option.setScripCode(21);check=ReflectionTestUtils.invokeMethod(execution,"checkFnoEntryRisk",trade);assertFalse(check.allowed());
        option.setScripCode(20);ReflectionTestUtils.setField(execution,"entryClock",Clock.fixed(now.plusSeconds(240),NiftyThreeCandleRules.IST));
        check=ReflectionTestUtils.invokeMethod(execution,"checkFnoEntryRisk",trade);assertFalse(check.allowed());
        assertFalse(ThreeCandleEntryGuard.valid(trade,q,local.plusMinutes(4),quotes::fresh));
    }
    @Test void optionDiagnosticsKeepContractDepthSeparateFromPositionUnits() {
        var option=ScriptMasterEntity.builder().scripCode(586597).exchange("MX").tradingSymbol("NATURALGAS").optionType("CE").lotSize(1250).build();
        var q=QuoteCacheService.QuoteSnapshot.builder().scripCode(586597).bestBid(21.55).bestAsk(21.65).askQuantity(69d)
                .coherentBook(true).bookSource("SHAREKHAN_WS").bookExchange("MX").bookProviderIdentity("scrip:586597").lastBookAt(now).build();
        when(cache.getSharekhanSnapshot(586597)).thenReturn(Optional.of(q));
        var result=quotes.optionBook(option,1);assertEquals(true,result.get("accepted"));assertEquals(1L,result.get("requiredBookQuantity"));
        assertEquals(1250L,result.get("positionUnits"));assertEquals("CONTRACTS",result.get("bookQuantityUnit"));
        assertEquals(false,quotes.optionBook(option,70).get("accepted"));verifyNoInteractions(shoonya,mstock,websocket);
    }

}
