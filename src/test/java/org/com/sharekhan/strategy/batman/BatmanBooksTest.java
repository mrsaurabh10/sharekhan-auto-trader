package org.com.sharekhan.strategy.batman;

import org.junit.jupiter.api.*;
import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.service.*;
import org.com.sharekhan.ws.WebSocketSubscriptionService;
import java.time.*;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

class BatmanBooksTest {
    final QuoteCacheService cache=mock(QuoteCacheService.class);
    final ScriptMasterRepository scripts=mock(ScriptMasterRepository.class);
    final ShoonyaQuoteService shoonya=mock(ShoonyaQuoteService.class);
    final WebSocketSubscriptionService feeds=mock(WebSocketSubscriptionService.class);
    final MStockDepthService mstock=mock(MStockDepthService.class);
    final BatmanBooks books=new BatmanBooks(cache,scripts,shoonya,feeds,mstock);
    final ScriptMasterEntity script=ScriptMasterEntity.builder().scripCode(1).exchange("NF").build();
    @BeforeEach void setup(){when(feeds.hasDepthFeed(anyString())).thenReturn(true);when(scripts.findByScripCode(1)).thenReturn(script);when(cache.getSharekhanSnapshot(1)).thenReturn(Optional.empty());}
    QuoteCacheService.QuoteSnapshot q(String source,double qty,Instant time){return QuoteCacheService.QuoteSnapshot.builder().scripCode(1)
        .bookSource(source).bookExchange("NF").bookProviderIdentity("scrip:1").coherentBook(true)
        .bestBid(99d).bestAsk(100d).bidQuantity(qty).askQuantity(qty).lastBookAt(time).build();}
    @Test void warmsAllLegsAndRetainsOnlyOneReferencePerKey(){
        var two=ScriptMasterEntity.builder().scripCode(2).exchange("NF").build();
        books.prepare(List.of(script,two));books.prepare(List.of(script,two));
        verify(feeds,times(1)).subscribeToScripDepth("NF1");verify(feeds,times(1)).subscribeToScripDepth("NF2");
        books.close();verify(feeds).unsubscribeFromScripDepth("NF1");verify(feeds).unsubscribeFromScripDepth("NF2");
    }
    @Test void freshSharekhanBookAvoidsRest(){var q=q("SHAREKHAN_WS",130,Instant.now());when(cache.getSharekhanSnapshot(1)).thenReturn(Optional.of(q));assertThat(books.book(1,"NF",false,130)).isSameAs(q);verifyNoInteractions(shoonya);}
    @Test void insufficientSharekhanDepthFallsBackToMstockFullBook(){
        when(cache.getSharekhanSnapshot(1)).thenReturn(Optional.of(q("SHAREKHAN_WS",65,Instant.now())));
        var depth=q("MSTOCK_WS",130,Instant.now());when(mstock.book(1)).thenReturn(depth);
        assertThat(books.book(1,"NF",false,130)).isSameAs(depth);verifyNoInteractions(shoonya);
    }
    @Test void staleMstockAndWrongShoonyaIdentityCannotBeUsed(){
        when(mstock.book(1)).thenReturn(q("MSTOCK_WS",130,Instant.now().minusSeconds(6)));
        when(shoonya.getExactQuote(script)).thenReturn(Optional.of(new ShoonyaQuoteService.ExactQuote(
            new ShoonyaQuoteService.LiveQuote("OPTION","1","Nifty 50","26000",25000d,24999d,25001d,1000d,1000d),"NSE",Instant.now(),Instant.now())));
        assertThat(books.book(1,"NF",false,130)).isNull();assertThat(books.reason(1)).contains("identity","quantity >=130");
    }
    @Test void mstockUnavailableFallsBackToExactShoonyaBook(){
        var updated=Instant.now().minusSeconds(1);
        when(shoonya.getExactQuote(script)).thenReturn(Optional.of(new ShoonyaQuoteService.ExactQuote(
            new ShoonyaQuoteService.LiveQuote("OPTION","1","OPTION","1",100d,99d,100d,130d,130d),"NFO",Instant.now(),updated)));
        var q=books.book(1,"NF",false,130);assertThat(q.getBookSource()).isEqualTo("SHOONYA");assertThat(q.getLastBookAt()).isEqualTo(updated);
        assertThat(books.book(1,"NF",false,130)).isSameAs(q);verify(shoonya,times(1)).getExactQuote(script);
    }
    @Test void unchangedStandingBookCanBeCurrentWhenProviderConfirmsFreshSnapshot(){
        var snapshot=Instant.now().minusSeconds(1);
        when(shoonya.getExactQuote(script)).thenReturn(Optional.of(new ShoonyaQuoteService.ExactQuote(
            new ShoonyaQuoteService.LiveQuote("OPTION","1","OPTION","1",100d,99d,100d,130d,130d),"NFO",Instant.now(),Instant.now().minusSeconds(300),snapshot)));
        assertThat(books.book(1,"NF",false,130).getLastBookAt()).isEqualTo(snapshot);
    }
    @Test void staleProviderSnapshotIsRejectedEvenWhenLastChangeLooksRecent(){
        when(shoonya.getExactQuote(script)).thenReturn(Optional.of(new ShoonyaQuoteService.ExactQuote(
            new ShoonyaQuoteService.LiveQuote("OPTION","1","OPTION","1",100d,99d,100d,130d,130d),"NFO",Instant.now(),Instant.now(),Instant.now().minusSeconds(6))));
        assertThat(books.book(1,"NF",false,130)).isNull();
    }
    @Test void cashBuyUsesExactNseFallbackWhenStreamingBookIsMissing(){
        script.setExchange("NC");
        when(shoonya.getExactQuote(script)).thenReturn(Optional.of(new ShoonyaQuoteService.ExactQuote(
            new ShoonyaQuoteService.LiveQuote("POLICYBZR-EQ","6656","POLICYBZR-EQ","6656",1182d,1181.95,1182d,500d,350d),"NSE",Instant.now(),Instant.now())));
        var q=books.book(1,"NC",true,350);
        assertThat(q).isNotNull();assertThat(q.getBookExchange()).isEqualTo("NC");assertThat(q.getBestAsk()).isEqualTo(1182d);
    }
    @Test void cashFallbackStillRejectsWrongExchangeStaleBookAndInsufficientAskDepth(){
        script.setExchange("NC");
        for(var exchange:List.of("NFO","NSE")){
            var snapshot="NSE".equals(exchange)?Instant.now().minusSeconds(6):Instant.now();
            when(shoonya.getExactQuote(script)).thenReturn(Optional.of(new ShoonyaQuoteService.ExactQuote(
                new ShoonyaQuoteService.LiveQuote("POLICYBZR-EQ","6656","POLICYBZR-EQ","6656",1182d,1181.95,1182d,500d,350d),exchange,Instant.now(),snapshot)));
            var freshBooks=new BatmanBooks(cache,scripts,shoonya,feeds,mstock);
            assertThat(freshBooks.book(1,"NC",true,350)).isNull();freshBooks.close();
        }
        when(shoonya.getExactQuote(script)).thenReturn(Optional.of(new ShoonyaQuoteService.ExactQuote(
            new ShoonyaQuoteService.LiveQuote("POLICYBZR-EQ","6656","POLICYBZR-EQ","6656",1182d,1181.95,1182d,500d,349d),"NSE",Instant.now(),Instant.now())));
        assertThat(books.book(1,"NC",true,350)).isNull();
    }
    @Test void neverAcceptsLtpOnlyOrNanQuantity(){assertThat(BatmanBooks.usable(q("SHAREKHAN_WS",Double.NaN,Instant.now()),Instant.now(),true,65)).isFalse();}
}
