package org.com.sharekhan.strategy.instrument;

import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.strategy.StrategySupport;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StrategyInstrumentResolverTest {
    final ScriptMasterRepository scripts=mock(ScriptMasterRepository.class);
    final StrategySupport support=mock(StrategySupport.class);
    final StrategyInstrumentResolver resolver=new StrategyInstrumentResolver(scripts,support);
    final LocalDate day=LocalDate.of(2026,11,30);
    static ScriptMasterEntity row(int code,String exchange,String symbol,String type,String expiry,String side,Double strike) {
        return ScriptMasterEntity.builder().scripCode(code).exchange(exchange).tradingSymbol(symbol).instrumentType(type)
                .expiry(expiry).optionType(side).strikePrice(strike).lotSize(1250).tickSize(.1).build();
    }
    @Test void exchangeAndSymbolAliasesAreNormalizedWithoutASymbolWhitelist() {
        assertEquals("MX",StrategyInstrumentResolver.exchange("mcx"));
        assertEquals("NC",StrategyInstrumentResolver.exchange("NF"));
        assertEquals("BC",StrategyInstrumentResolver.exchange("BSE"));
        assertEquals("NATURALGAS",StrategyInstrumentResolver.symbol(" ngas "));
        assertEquals("SOME-LISTED-SYMBOL",StrategyInstrumentResolver.symbol("some-listed-symbol"));
        assertThrows(IllegalArgumentException.class,()->StrategyInstrumentResolver.exchange("UNKNOWN"));
        assertThrows(IllegalArgumentException.class,()->StrategyInstrumentResolver.symbol("NIFTY,SBIN"));
    }
    @Test void naturalGasUsesMatchingFutureAndNextEligibleOptionExpiry() {
        var future=row(1,"MX","NATURALGAS","FS","28/12/2026",null,0d);
        var ce=row(2,"MX","NATURALGAS","OS","24/12/2026","CE",300d);
        var pe=row(3,"MX","NATURALGAS","OS","24/12/2026","PE",300d);
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("MX","NATURALGAS"))
                .thenReturn(List.of(future,ce,pe,row(4,"MX","NATURALGAS","OS","30/11/2026","CE",300d),
                        row(5,"MX","NATURALGAS","FS","27/01/2027",null,0d)));
        var instrument=resolver.resolve("MCX","NGAS",day);
        assertSame(future,instrument.underlying());assertEquals(LocalTime.of(9,0),instrument.open());
        assertEquals(LocalTime.of(23,0),instrument.entryCutoff());assertEquals(LocalTime.of(23,20),instrument.squareOff());
        assertSame(ce,instrument.atm("CE",301));assertSame(pe,instrument.atm("PE",301));
        verifyNoInteractions(support);
    }
    @Test void anotherCommodityUsesTheSameResolverIncludingDeliveryInTheNextMonth() {
        var future=row(10,"MX","GOLD","FS","05/02/2027",null,0d);
        var option=row(11,"MX","GOLD","OS","27/01/2027","CE",90000d);
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("MX","GOLD")).thenReturn(List.of(future,option));
        assertSame(future,resolver.resolve("MX","GOLD",day).underlying());
    }
    @Test void bseSelectionNeverFallsBackToNseForASharedSymbol() {
        var bse=row(20,"BC","SHARED","EQ",null,null,0d);
        var option=row(21,"BF","SHARED","OS","03/12/2026","CE",100d);
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("BF","SHARED")).thenReturn(List.of(option));
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("BC","SHARED")).thenReturn(List.of(bse));
        var instrument=resolver.resolve("BSE","SHARED",day);
        assertSame(bse,instrument.underlying());assertSame(option,instrument.atm("CE",100));
        verifyNoInteractions(support);
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("BC","SHARED")).thenReturn(List.of());
        when(support.resolveSpotScript("SHARED")).thenReturn(row(22,"NC","SHARED","EQ",null,null,0d));
        assertThrows(IllegalArgumentException.class,()->resolver.resolve("BSE","SHARED",day));
    }
    @Test void ambiguousFutureAndAmbiguousOptionOrMissingMetadataFailClosed() {
        var future=row(1,"MX","NATURALGAS","FS","28/12/2026",null,0d);
        var ce=row(2,"MX","NATURALGAS","OS","24/12/2026","CE",300d);
        var duplicate=row(3,"MX","NATURALGAS","FS","28/12/2026",null,0d);
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("MX","NATURALGAS")).thenReturn(List.of(future,duplicate,ce));
        assertThrows(IllegalArgumentException.class,()->resolver.resolve("MX","NGAS",day));
        var duplicateOption=row(4,"MX","NATURALGAS","OS","24/12/2026","CE",300d);
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("MX","NATURALGAS")).thenReturn(List.of(future,ce,duplicateOption));
        var instrument=resolver.resolve("MX","NGAS",day);
        assertThrows(IllegalStateException.class,()->instrument.atm("CE",300));
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("MX","NATURALGAS")).thenReturn(List.of(future,ce));
        ce.setTickSize(null);
        assertThrows(IllegalArgumentException.class,()->resolver.resolve("MX","NGAS",day).atm("CE",300));
    }
    @Test void catalogueIsScopedToExchangeAndExcludesExpiredAndExpiryDayCommodityOptions() {
        var today=LocalDate.now(StrategySupport.MARKET_ZONE);
        String expiry=today.plusDays(10).format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/uuuu"));
        String expired=today.minusDays(1).format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/uuuu"));
        when(scripts.findByExchangeIgnoreCase("MX")).thenReturn(List.of(row(1,"MX","NATURALGAS","OS",expiry,"CE",300d),
                row(2,"MX","NATURALGAS","OS",expiry,"PE",300d),row(3,"MX","OLD","OS",expired,"CE",300d)));
        assertEquals(List.of("NATURALGAS"),resolver.symbols("MCX"));verify(scripts).findByExchangeIgnoreCase("MX");
    }

    @Test void sensexReferenceIndexNeedsNoTradingLotOrTickAndOptionsUseTheirOwnLotSize() {
        var index=row(999901,"BC","SENSEX","EQ",null,"",0d);index.setLotSize(0);index.setTickSize(null);
        var ce=row(1179046,"BF","SENSEX","OI","03/12/2026","CE",84000d);ce.setLotSize(20);ce.setTickSize(null);
        var pe=row(1179047,"BF","SENSEX","OI","03/12/2026","PE",84000d);pe.setLotSize(20);pe.setTickSize(null);
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("BC","SENSEX")).thenReturn(List.of(index));
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("BF","SENSEX")).thenReturn(List.of(ce,pe));
        var resolved=resolver.resolve("BSE","SENSEX",day);
        assertSame(index,resolved.underlying());assertEquals(.05,resolved.breakoutIncrement());
        assertSame(ce,resolved.atm("CE",84010));assertSame(pe,resolved.atm("PE",84010));
        assertEquals(20,resolved.atm("CE",84010).getLotSize());
        assertEquals(0,index.getLotSize());assertNull(index.getTickSize());assertNull(ce.getTickSize());
        ce.setLotSize(0);assertThrows(IllegalArgumentException.class,()->resolved.atm("CE",84010));
        ce.setLotSize(20);ce.setTickSize(0d);assertThrows(IllegalArgumentException.class,()->resolved.atm("CE",84010));
        index.setTickSize(0d);assertThrows(IllegalArgumentException.class,()->resolver.resolve("BSE","SENSEX",day));
    }
    @Test void cashStocksUseTheirPriceTickButNeverTheirZeroLotForOptionSizing() {
        var spot=row(1,"NC","SHARED","EQ",null,"",0d);spot.setLotSize(0);spot.setTickSize(.01);
        var option=row(2,"NF","SHARED","OS","03/12/2026","CE",300d);option.setLotSize(500);option.setTickSize(null);
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("NC","SHARED")).thenReturn(List.of(spot));
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("NF","SHARED")).thenReturn(List.of(option));
        var resolved=resolver.resolve("NSE","SHARED",day);assertEquals(.01,resolved.breakoutIncrement());assertEquals(500,resolved.atm("CE",300).getLotSize());
        spot.setTickSize(null);assertThrows(IllegalArgumentException.class,()->resolver.resolve("NSE","SHARED",day));
    }
    @Test void niftyIndexReferenceUsesTheExistingIndexIncrementWithoutMutatingItsMasterRow() {
        var index=row(20000,"NC","NIFTY","EQ",null,"",0d);index.setLotSize(0);index.setTickSize(null);
        var option=row(2,"NF","NIFTY","OI","01/12/2026","CE",26000d);option.setLotSize(65);
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("NC","NIFTY")).thenReturn(List.of(index));
        when(scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("NF","NIFTY")).thenReturn(List.of(option));
        var resolved=resolver.resolve("NSE","NIFTY",day);assertEquals(.05,resolved.breakoutIncrement());assertEquals(65,resolved.atm("CE",26000).getLotSize());
        assertNull(index.getTickSize());assertEquals(0,index.getLotSize());
    }
}
