package org.com.sharekhan.appng;

import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.com.sharekhan.strategy.mcx.NaturalGasMarketData;
import org.com.sharekhan.ws.WebSocketSubscriptionService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AppNgFeedsTest {
    @Test
    void openOptionRetainsLtpAndBookAndLtpAloneDoesNotMakeTheBookTradable() {
        var feed = mock(WebSocketSubscriptionService.class);
        when(feed.retainLtpFeed("app-ng:586587", "MX586587")).thenReturn(true);
        when(feed.retainFullFeed("app-ng:586587", "MX586587")).thenReturn(true);
        var quotes = new QuoteCacheService();
        var market = new AppNgMarket(mock(ScriptMasterRepository.class), mock(NaturalGasMarketData.class), quotes, feed);
        var repo = mock(TriggeredTradeSetupRepository.class);
        var trading = mock(AppNgTrading.class);
        when(repo.findBySourceAndStatusIn("app_ng", List.of(TriggeredTradeStatus.EXECUTED)))
                .thenReturn(List.of(TriggeredTradeSetupEntity.builder().scripCode(586587).spotScripCode(578249).build()));

        quotes.recordQuote(586587, null, null, 12.50, "SHAREKHAN_WS", "MX", "scrip:586587", null, null);
        new AppNgLimitMonitor(repo, trading, market).poll();

        verify(feed).retainLtpFeed("app-ng:586587", "MX586587");
        verify(feed).retainFullFeed("app-ng:586587", "MX586587");
        verify(feed).refreshFullFeed("app-ng:586587", "MX586587");
        verifyNoInteractions(trading);
        assertThat(market.price(586587).fresh()).isTrue();
        assertThat(market.book(586587)).isEmpty();

        quotes.recordQuote(586587, 12.45, 12.55, null, "SHAREKHAN_WS", "MX", "scrip:586587", null, null);
        market.watch(586587);
        verify(feed, times(1)).refreshFullFeed("app-ng:586587", "MX586587");
        assertThat(market.book(586587)).isPresent();
    }

    @Test
    void futuresKeepTheFullFeedThatSuppliesCandleVolume() {
        var feed = mock(WebSocketSubscriptionService.class);
        when(feed.retainFullFeed("app-ng:578249", "MX578249")).thenReturn(true);
        var market = new AppNgMarket(mock(ScriptMasterRepository.class), mock(NaturalGasMarketData.class),
                new QuoteCacheService(), feed);

        market.watchFuture(578249);

        verify(feed).retainFullFeed("app-ng:578249", "MX578249");
        verify(feed, never()).retainLtpFeed(anyString(), anyString());
    }
}
