package org.com.sharekhan.strategy.instrument;

import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.dto.*;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.repository.*;
import org.com.sharekhan.service.*;
import org.com.sharekhan.strategy.*;
import org.com.sharekhan.strategy.mcx.*;
import org.com.sharekhan.strategy.nifty.*;
import org.com.sharekhan.strategy.run.StrategyRunCoordinator;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ThreeCandleInstrumentStrategyTest {
    final StrategyInstrumentResolver resolver=mock(StrategyInstrumentResolver.class);
    final BrokerCredentialsRepository brokers=mock(BrokerCredentialsRepository.class);
    final TriggerTradeRequestRepository requests=mock(TriggerTradeRequestRepository.class);
    final TriggeredTradeSetupRepository trades=mock(TriggeredTradeSetupRepository.class);
    final NaturalGasMarketData commodity=mock(NaturalGasMarketData.class);
    final NaturalGasDataPolicy dataPolicy=new NaturalGasDataPolicy(NaturalGasDataMode.FULL_SESSION,NaturalGasCandleSource.SHOONYA_TPS);
    final NiftyThreeCandleMarketData equity=mock(NiftyThreeCandleMarketData.class);
    final QuoteCacheService quotes=mock(QuoteCacheService.class);
    final TradeExecutionService execution=mock(TradeExecutionService.class);
    final StrategySupport support=mock(StrategySupport.class);
    final NseMarketCalendar calendar=mock(NseMarketCalendar.class);
    final StrategyRunCoordinator runs=mock(StrategyRunCoordinator.class);
    final ThreeCandleInstrumentStrategy strategy=new ThreeCandleInstrumentStrategy(resolver,brokers,requests,trades,commodity,dataPolicy,equity,quotes,execution,support,calendar,runs);
    final LocalDate day=LocalDate.of(2026,11,30);
    final LocalDateTime now=day.atTime(19,1);
    final Instant instant=now.atZone(NiftyThreeCandleRules.IST).toInstant();
    final StrategyApplyRequest request=new StrategyApplyRequest();
    final ScriptMasterEntity future=StrategyInstrumentResolverTest.row(1,"MX","NATURALGAS","FS","28/12/2026",null,0d);
    final ScriptMasterEntity option=StrategyInstrumentResolverTest.row(2,"MX","NATURALGAS","OS","24/12/2026","CE",300d);
    StrategyInstrumentResolver.Instrument instrument;
    List<StrategyCandle> bars(boolean pe) {
        var bars=new ArrayList<StrategyCandle>();
        for(int d=2;d>0;d--)for(int i=0;i<150;i++)bars.add(new StrategyCandle(day.minusDays(d),LocalTime.of(9,0).plusMinutes(5L*i),300,300.1,299.9,300,null));
        for(int i=0;i<120;i++) {
            double open=300+(pe?-i:i)*.01,close=open+(pe?-.01:.01);
            bars.add(new StrategyCandle(day,LocalTime.of(9,0).plusMinutes(5L*i),open,Math.max(open,close)+.1,Math.min(open,close)-.1,close,null));
        }
        return bars;
    }
    @BeforeEach void setup() {
        ReflectionTestUtils.setField(strategy,"clock",Clock.fixed(instant,NiftyThreeCandleRules.IST));
        request.setUserId(1L);request.setBrokerCredentialsId(2L);request.setSymbol("NGAS");request.setExchange("MCX");request.setLots(2);
        NiftyThreeCandleStrategy.validate(request);
        instrument=new StrategyInstrumentResolver.Instrument("MX","NATURALGAS",future,List.of(option),LocalDate.of(2026,12,24),LocalTime.of(9,0),LocalTime.of(23,0),LocalTime.of(23,20));
        when(resolver.resolve("MX","NATURALGAS",day)).thenReturn(instrument);
        when(brokers.findById(2L)).thenReturn(Optional.of(BrokerCredentialsEntity.builder().appUserId(1L).active(true).brokerName("Simulator").build()));
        when(commodity.shoonyaCandles(future,now)).thenReturn(bars(false));
        when(commodity.candles(1,now)).thenReturn(bars(false));
        double price=NiftyThreeCandleRules.check(bars(false),now,instrument.open(),instrument.entryCutoff(),.1).signal().trigger();
        when(quotes.getSnapshot(1)).thenReturn(Optional.of(QuoteCacheService.QuoteSnapshot.builder().scripCode(1).lastTradedPrice(price)
                .lastLtpAt(instant).ltpSource("SHAREKHAN_WS").ltpExchange("MX").ltpProviderIdentity("scrip:1").build()));
        when(quotes.getSnapshot(2)).thenReturn(Optional.of(book(2500d)));
        when(support.executeTriggeredTrade(any())).thenReturn(TriggerTradeRequestEntity.builder().id(99L).status(TriggeredTradeStatus.EXECUTED).build());
    }
    QuoteCacheService.QuoteSnapshot book(double quantity) {
        return QuoteCacheService.QuoteSnapshot.builder().scripCode(2).bestBid(9.9).bestAsk(10d).askQuantity(quantity).bidQuantity(quantity)
                .lastBookAt(instant).bookSource("SHAREKHAN_WS").bookExchange("MX").bookProviderIdentity("scrip:2").coherentBook(true).build();
    }
    @Test void eveningNaturalGasUsesFuturesCandlesAndSubmitsAStandardBrokerIndependentRequest() {
        for(String broker:List.of("Simulator","Sharekhan")) {
            when(brokers.findById(2L)).thenReturn(Optional.of(BrokerCredentialsEntity.builder().appUserId(1L).active(true).brokerName(broker).build()));
            strategy.validateConfiguration(request);
        }
        var response=strategy.apply(request,now);
        assertEquals("triggered",response.getStatus());var trigger=response.getTriggerRequest();
        assertEquals("NATURALGAS",trigger.getInstrument());assertEquals("MX",trigger.getExchange());assertEquals("CE",trigger.getOptionType());
        assertEquals(1,trigger.getSpotScripCode());assertTrue(trigger.getUseSpotForSl());assertTrue(trigger.getUseSpotForTarget());
        assertEquals(2,trigger.getQuantity());assertFalse(trigger.getTslEnabled());
        assertEquals(2*(trigger.getEntryPrice()-trigger.getStopLoss())+trigger.getStopLoss(),trigger.getTarget1(),1e-9);
        assertTrue(trigger.getStrategyDecision().contains("THREE_CANDLE_V1|MX|1|2026-11-30T19:00|CE"));
        verify(support).executeTriggeredTrade(trigger);verifyNoInteractions(equity);
    }
    @Test void ownershipAndAdapterCapabilitiesRemainEnforced() {
        when(brokers.findById(2L)).thenReturn(Optional.of(BrokerCredentialsEntity.builder().appUserId(9L).active(true).brokerName("Sharekhan").build()));
        assertThrows(IllegalArgumentException.class,()->strategy.validateConfiguration(request));
        when(brokers.findById(2L)).thenReturn(Optional.of(BrokerCredentialsEntity.builder().appUserId(1L).active(true).brokerName("Dhan").build()));
        assertThrows(IllegalArgumentException.class,()->strategy.validateConfiguration(request));
    }
    @Test void insufficientDepthOrExpiredWindowCannotSubmitAnOrder() {
        when(quotes.getSnapshot(2)).thenReturn(Optional.of(book(1250d)));
        assertEquals("waiting",strategy.apply(request,now).getStatus());verify(support,never()).executeTriggeredTrade(any());
        when(quotes.getSnapshot(2)).thenReturn(Optional.of(book(2500d)));
        ReflectionTestUtils.setField(strategy,"clock",Clock.fixed(instant.plusSeconds(240),NiftyThreeCandleRules.IST));
        assertTrue(strategy.apply(request,now).getMessage().contains("expired"));verify(support,never()).executeTriggeredTrade(any());
    }
    @Test void sameColourRunAndUnresolvedPositionsBlockEntriesButAnotherSymbolDoesNot() {
        var prior=TriggeredTradeSetupEntity.builder().id(50L).source(request.getSource()).appUserId(1L).brokerCredentialsId(2L)
                .symbol("NATURALGAS").exchange("MX").optionType("CE").entryAt(day.atTime(10,0)).exitedAt(day.atTime(10,5))
                .actualEntryPrice(10d).exitPrice(11d).quantity(1250L).status(TriggeredTradeStatus.EXITED_SUCCESS).build();
        when(trades.findBySource(request.getSource())).thenReturn(List.of(prior));
        assertTrue(strategy.apply(request,now).getMessage().contains("colour run"));
        prior.setStatus(TriggeredTradeStatus.EXIT_ORDER_PLACED);
        assertTrue(strategy.apply(request,now).getMessage().contains("reconciliation"));
        prior.setSymbol("GOLD");assertEquals("triggered",strategy.apply(request,now).getStatus());
    }
    @Test void combinedDailyLedgerStopsEntriesAndClosesAnOpenRunThroughTheNormalCoordinator() {
        var prior=TriggeredTradeSetupEntity.builder().id(50L).source(request.getSource()).appUserId(1L).brokerCredentialsId(2L)
                .symbol("NATURALGAS").exchange("MX").optionType("PE").entryAt(day.atTime(10,0)).exitedAt(day.atTime(10,5))
                .actualEntryPrice(10d).exitPrice(5d).quantity(1250L).status(TriggeredTradeStatus.EXITED_SUCCESS).build();
        when(trades.findBySource(request.getSource())).thenReturn(List.of(prior));
        assertTrue(strategy.apply(request,now).getMessage().contains("Daily loss"));
        prior.setExitPrice(7d); // -3750 realized; current bid loss -2500; total below 2 × 3000.
        var open=TriggeredTradeSetupEntity.builder().id(51L).source(request.getSource()).appUserId(1L).brokerCredentialsId(2L)
                .symbol("NATURALGAS").exchange("MX").scripCode(2).optionType("CE").entryAt(day.atTime(18,30))
                .actualEntryPrice(11.9).quantity(1250L).lots(2).originalLots(2).strategyRunId("run").status(TriggeredTradeStatus.EXECUTED).build();
        when(trades.findBySource(request.getSource())).thenReturn(List.of(prior,open));
        strategy.monitorDailyLoss();verify(runs).requestClose("run","STRATEGY_MAX_LOSS");
        verifyNoInteractions(execution); // Closing is delegated, never a separate broker lifecycle.
    }
    @Test void genericValidationNormalizesAliasesAndPreservesAnyOtherListedSymbol() {
        assertEquals("NATURALGAS",request.getSymbol());assertEquals("MX",request.getExchange());
        var ambiguous=new StrategyApplyRequest();ambiguous.setSymbol("SHARED");
        assertThrows(IllegalArgumentException.class,()->NiftyThreeCandleStrategy.validate(ambiguous));
        var stock=new StrategyApplyRequest();stock.setSymbol("RELIANCE");stock.setExchange("NSE");NiftyThreeCandleStrategy.validate(stock);
        assertEquals("RELIANCE",stock.getSymbol());assertEquals("NC",stock.getExchange());assertEquals(NiftyThreeCandleRules.GENERIC_SOURCE,stock.getSource());
        var sensex=new StrategyApplyRequest();sensex.setSymbol("SENSEX");sensex.setExchange("BSE");NiftyThreeCandleStrategy.validate(sensex);
        assertEquals("BC",sensex.getExchange());assertEquals("SENSEX",sensex.getSymbol());
    }

    @Test void bearishCommodityUsesTheSameRulesAndRoutesThePeContract() {
        option.setOptionType("PE");when(commodity.shoonyaCandles(future,now)).thenReturn(bars(true));
        var signal=NiftyThreeCandleRules.check(bars(true),now,instrument.open(),instrument.entryCutoff(),.1).signal();
        when(quotes.getSnapshot(1)).thenReturn(Optional.of(QuoteCacheService.QuoteSnapshot.builder().scripCode(1).lastTradedPrice(signal.trigger())
                .lastLtpAt(instant).ltpSource("SHAREKHAN_WS").ltpExchange("MX").ltpProviderIdentity("scrip:1").build()));
        var response=strategy.apply(request,now);assertEquals("triggered",response.getStatus());
        var trigger=response.getTriggerRequest();assertEquals("PE",trigger.getOptionType());
        assertTrue(trigger.getStopLoss()>trigger.getEntryPrice());assertTrue(trigger.getTarget1()<trigger.getEntryPrice());
    }
    @Test void candleRulesUseTheSelectedSessionAndTickAndRefuseMissingOpeningBars() {
        var signal=NiftyThreeCandleRules.check(bars(false),now,LocalTime.of(9,0),LocalTime.of(23,0),.1).signal();
        assertNotNull(signal);assertEquals(day.atTime(19,0),signal.end());
        assertEquals(0,java.math.BigDecimal.valueOf(signal.trigger()).remainder(new java.math.BigDecimal("0.1")).compareTo(java.math.BigDecimal.ZERO));
        assertNull(NiftyThreeCandleRules.check(bars(false),now).signal()); // NSE clock cannot accept evening signals.
        var missing=bars(false);missing.removeIf(c->c.date().equals(day)&&c.time().equals(LocalTime.of(9,0)));
        assertTrue(NiftyThreeCandleRules.check(missing,now,LocalTime.of(9,0),LocalTime.of(23,0),.1).reason().contains("gap"));
        assertFalse(signal.inWindow(day.atTime(23,0),LocalTime.of(23,0)));
    }


    @Test void simulatorUsesConfiguredShoonyaBarsInsteadOfGappySharekhanBars() {
        var missing=bars(false);missing.removeIf(c->c.date().equals(day)&&c.time().equals(LocalTime.of(10,10)));
        when(commodity.candles(1,now)).thenReturn(missing);
        var result=strategy.apply(request,now);
        assertEquals("triggered",result.getStatus());
        verify(commodity).shoonyaCandles(future,now);verify(commodity,never()).candles(anyInt(),any());
    }
    @Test void configuredSharekhanSourceIsRetainedForBrokerAccountsAndStillRejectsGaps() {
        when(brokers.findById(2L)).thenReturn(Optional.of(BrokerCredentialsEntity.builder().appUserId(1L).active(true).brokerName("Sharekhan").build()));
        var missing=bars(false);missing.removeIf(c->c.date().equals(day)&&c.time().equals(LocalTime.of(10,10)));
        when(commodity.candles(1,now)).thenReturn(missing);
        var result=strategy.apply(request,now);
        assertEquals("waiting",result.getStatus());assertTrue(result.getMessage().contains("expected 10:10"));
        assertTrue(result.getMessage().contains("candleSource=SHAREKHAN_LIVE"));
        verify(commodity).candles(1,now);verify(commodity,never()).shoonyaCandles(any(),any());verify(support,never()).executeTriggeredTrade(any());
    }
    @Test void missingConfiguredShoonyaBarsDoNotFallBackToSharekhanOrBypassWarmup() {
        when(commodity.shoonyaCandles(future,now)).thenReturn(List.of());
        var result=strategy.apply(request,now);
        assertEquals("waiting",result.getStatus());assertTrue(result.getMessage().contains("0/200"));
        assertTrue(result.getMessage().contains("candleSource=SHOONYA_TPS"));
        verify(commodity,never()).candles(anyInt(),any());verify(support,never()).executeTriggeredTrade(any());
    }

    @Test void selectedSourceIsVisibleAfterCutoffWithoutLoadingCandlesOrSubmittingOrders() {
        var result=strategy.apply(request,day.atTime(23,0));
        assertEquals("waiting",result.getStatus());assertTrue(result.getMessage().contains("entry session; candleSource=SHOONYA_TPS"));
        verifyNoInteractions(commodity,equity,execution,support);
    }
}
