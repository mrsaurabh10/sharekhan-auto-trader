package org.com.sharekhan.strategy.nifty;

import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.strategy.*;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NiftyThreeCandleMarketDataTest {
    @Test void cacheNeverSharesCandlesBetweenSymbolsOrExchanges() {
        var support=mock(StrategySupport.class);var data=new NiftyThreeCandleMarketData(support);
        var nse=ScriptMasterEntity.builder().exchange("NC").scripCode(1).build();
        var bse=ScriptMasterEntity.builder().exchange("BC").scripCode(1).build();
        var another=ScriptMasterEntity.builder().exchange("NC").scripCode(2).build();
        var now=LocalDateTime.of(2026,11,30,9,31);
        var bars1=List.of(new StrategyCandle(now.toLocalDate(),LocalTime.of(9,25),100,101,99,100,null));
        var bars2=List.of(new StrategyCandle(now.toLocalDate(),LocalTime.of(9,25),200,201,199,200,null));
        var bars3=List.of(new StrategyCandle(now.toLocalDate(),LocalTime.of(9,25),300,301,299,300,null));
        when(support.loadCompletedIndicatorCandles(nse,200,now)).thenReturn(new CandleLoad(bars1,false,null));
        when(support.loadCompletedIndicatorCandles(bse,200,now)).thenReturn(new CandleLoad(bars2,false,null));
        when(support.loadCompletedIndicatorCandles(another,200,now)).thenReturn(new CandleLoad(bars3,false,null));
        assertEquals(bars1,data.candles(nse,now));assertEquals(bars2,data.candles(bse,now));assertEquals(bars3,data.candles(another,now));
        assertEquals(bars1,data.candles(nse,now));verify(support,times(1)).loadCompletedIndicatorCandles(nse,200,now);
    }
}
