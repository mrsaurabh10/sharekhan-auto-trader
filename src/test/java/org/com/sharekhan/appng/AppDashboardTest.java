package org.com.sharekhan.appng;

import java.time.*;
import java.util.*;
import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.service.SharekhanHistoricalService;
import org.com.sharekhan.strategy.mcx.NaturalGasMarketData;
import org.com.sharekhan.ws.WebSocketSubscriptionService;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AppDashboardTest {
    @Test void routesAllFourReferencesAndRejectsWrongSegment() {
        var feed = mock(WebSocketSubscriptionService.class);
        var cache = new QuoteCacheService();
        var charts = mock(AppChartData.class);
        var market = new AppNgMarket(mock(ScriptMasterRepository.class),mock(NaturalGasMarketData.class),cache,feed);
        ReflectionTestUtils.setField(market,"charts",charts);
        var ids = Set.of(20000,26009,999901,578249);
        market.retainStream("board",0,Set.of(),ids);
        for (var route : List.of("NC20000","NC26009","BC999901","MX578249"))
            verify(feed).retainLtpFeed(anyString(),eq(route));
        cache.recordQuote(999901,null,null,81234d,"SHAREKHAN_WS","NC","scrip:999901",null,null);
        assertThat(market.price(999901)).isNull();
        cache.recordQuote(999901,null,null,81234d,"SHAREKHAN_WS","BC","scrip:999901",null,null);
        when(charts.previous(999901)).thenReturn(81000d);
        assertThat(market.dashboard(ids)).contains(new AppNgMarket.BoardQuote(999901,81234d,81000d,true));
        market.retainStream("board",0,ids,Set.of());
        verify(feed,times(4)).releaseLtpFeed(anyString());
    }

    @Test void spotTicksFormIndependentFiveMinuteCandles() {
        var charts = new AppChartData(mock(SharekhanHistoricalService.class),mock(ApplicationEventPublisher.class));
        try {
            var t = LocalDateTime.of(2026,12,21,10,0);
            for (int i=0;i<6;i++)
                charts.tick(new AppChartData.Tick(26009,50000+i,t.plusMinutes(i).atZone(AppNgMarket.MARKET_ZONE).toInstant()));
            var bars = charts.index(26009,t.plusMinutes(6));
            assertThat(bars).hasSize(2);
            assertThat(bars.getFirst().open()).isEqualTo(50000);
            assertThat(bars.getFirst().high()).isEqualTo(50004);
            assertThat(bars.getLast().close()).isEqualTo(50005);
            assertThat(charts.index(20000,t)).isEmpty();
            assertThat(AppInstrument.indexSession(t.withHour(15).withMinute(30))).isFalse();
        } finally { charts.close(); }
    }
}
