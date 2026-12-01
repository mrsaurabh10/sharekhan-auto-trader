package org.com.sharekhan.strategy.instrument;

import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ThreeCandleEntryGuardTest {
    final LocalDateTime now=LocalDateTime.of(2026,11,30,19,1);
    final Instant instant=now.atZone(NiftyThreeCandleRules.IST).toInstant();
    QuoteCacheService.QuoteSnapshot quote(String exchange,int code,double price,Instant at) {
        return QuoteCacheService.QuoteSnapshot.builder().scripCode(code).ltpExchange(exchange).ltpSource("SHAREKHAN_WS")
                .ltpProviderIdentity("scrip:"+code).lastTradedPrice(price).lastLtpAt(at).build();
    }
    TriggeredTradeSetupEntity trade(String side) {
        boolean pe="PE".equals(side);var end=now.withMinute(0);
        return TriggeredTradeSetupEntity.builder().exchange("MX").optionType(side).spotScripCode(1)
                .stopLoss(pe?302d:298d).target1(pe?297d:303d)
                .strategyDecision("THREE_CANDLE_V1|MX|1|"+end+"|"+side+"|"+(pe?299.9:300.1)+"|"+(pe?302d:298d)).build();
    }
    @Test void ceAndPeUseExactFuturesPriceAndExpireAtTheFourthCandleBoundary() {
        for(String side:List.of("CE","PE")) {
            var trade=trade(side);var q=quote("MX",1,"PE".equals(side)?299.8:300.2,instant);
            assertTrue(ThreeCandleEntryGuard.valid(trade,q,now));
            assertFalse(ThreeCandleEntryGuard.valid(trade,q,now.withMinute(5)));
            assertFalse(ThreeCandleEntryGuard.valid(trade,q,now.minusMinutes(2)));
            assertFalse(ThreeCandleEntryGuard.valid(trade,quote("NF",1,300.2,instant),now));
            assertFalse(ThreeCandleEntryGuard.valid(trade,quote("MX",2,300.2,instant),now));
            assertFalse(ThreeCandleEntryGuard.valid(trade,quote("MX",1,300.2,instant.minusSeconds(6)),now));
            assertFalse(ThreeCandleEntryGuard.valid(trade,quote("MX",1,300.2,instant.plusSeconds(1)),now));
        }
    }
    @Test void staleMalformedOrChangedDecisionCannotReachExecution() {
        var trade=trade("CE");var quote=quote("MX",1,300.2,instant);
        trade.setStrategyDecision(null);assertFalse(ThreeCandleEntryGuard.valid(trade,quote,now));
        trade=trade("CE");trade.setSpotScripCode(42);assertFalse(ThreeCandleEntryGuard.valid(trade,quote,now));
        trade=trade("CE");trade.setStopLoss(297d);assertFalse(ThreeCandleEntryGuard.valid(trade,quote,now));
        assertFalse(ThreeCandleEntryGuard.valid(trade("CE"),quote("MX",1,299.9,instant),now));
        assertFalse(ThreeCandleEntryGuard.valid(trade("CE"),quote("MX",1,303d,instant),now));
    }
    @Test void optionBookMustMatchTheSelectedExchangeAndFullQuantity() {
        var q=QuoteCacheService.QuoteSnapshot.builder().scripCode(20).bestBid(9.9).bestAsk(10d).askQuantity(1250d)
                .coherentBook(true).bookSource("SHAREKHAN_WS").bookExchange("MX").bookProviderIdentity("scrip:20").lastBookAt(instant).build();
        assertTrue(ThreeCandleEntryGuard.book(q,20,"MX",instant,1250));
        assertFalse(ThreeCandleEntryGuard.book(q,20,"NF",instant,1250));
        assertFalse(ThreeCandleEntryGuard.book(q,20,"MX",instant,2500));
        assertFalse(ThreeCandleEntryGuard.book(q,21,"MX",instant,1250));
    }
    @Test void commodityDepthUsesContractsWhileEquityDepthAndPositionAccountingUseUnits() {
        assertEquals(1,ThreeCandleEntryGuard.requiredBookQuantity("MX",1250,1));
        assertEquals(2,ThreeCandleEntryGuard.requiredBookQuantity("MX",100,2));
        assertEquals(40,ThreeCandleEntryGuard.requiredBookQuantity("BF",20,2));
        assertEquals(130,ThreeCandleEntryGuard.requiredBookQuantity("NF",65,2));
        var q=QuoteCacheService.QuoteSnapshot.builder().scripCode(586597).bestBid(21.55).bestAsk(21.65).askQuantity(69d)
                .coherentBook(true).bookSource("SHAREKHAN_WS").bookExchange("MX").bookProviderIdentity("scrip:586597").lastBookAt(instant).build();
        assertTrue(ThreeCandleEntryGuard.book(q,586597,"MX",instant,ThreeCandleEntryGuard.requiredBookQuantity("MX",1250,1)));
        assertFalse(ThreeCandleEntryGuard.book(q,586597,"MX",instant,1250));
        assertEquals("OPTION_ASK_QUANTITY_INSUFFICIENT",ThreeCandleEntryGuard.bookReason(q,586597,"MX",instant,70));
        assertEquals("OPTION_BOOK_STALE",ThreeCandleEntryGuard.bookReason(q,586597,"MX",instant.plusSeconds(6),1));
        assertEquals("OPTION_BOOK_TIMESTAMP_FUTURE",ThreeCandleEntryGuard.bookReason(q,586597,"MX",instant.minusSeconds(1),1));
        assertEquals("OPTION_BOOK_EXCHANGE_MISMATCH",ThreeCandleEntryGuard.bookReason(q,586597,"NF",instant,1));
        assertEquals("OPTION_BOOK_SCRIP_MISMATCH",ThreeCandleEntryGuard.bookReason(q,1,"MX",instant,1));
        assertThrows(IllegalArgumentException.class,()->ThreeCandleEntryGuard.requiredBookQuantity("MX",0,1));
    }

}
