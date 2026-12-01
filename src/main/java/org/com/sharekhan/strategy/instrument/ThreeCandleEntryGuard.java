package org.com.sharekhan.strategy.instrument;

import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules;
import java.time.*;
import java.util.*;

/** Server-authored decision travels through the normal execution pipeline, including entry retries. */
public final class ThreeCandleEntryGuard {
    private ThreeCandleEntryGuard(){}
    public static String decision(StrategyInstrumentResolver.Instrument instrument,NiftyThreeCandleRules.Signal signal) {
        return "THREE_CANDLE_V1|"+instrument.exchange()+"|"+instrument.underlying().getScripCode()+"|"+signal.end()+"|"+signal.side()+"|"+signal.trigger()+"|"+signal.stop();
    }
    public static boolean fresh(QuoteCacheService.QuoteSnapshot quote,int code,String exchange,Instant now) {
        return quote!=null&&Objects.equals(quote.getScripCode(),code)&&quote.getLastTradedPrice()!=null
                &&Double.isFinite(quote.getLastTradedPrice())&&quote.getLastTradedPrice()>0
                &&recent(quote.getLastLtpAt(),now)&&"SHAREKHAN_WS".equals(quote.getLtpSource())
                &&sameExchange(exchange,quote.getLtpExchange())&&("scrip:"+code).equals(quote.getLtpProviderIdentity());
    }
    /** Sharekhan MX depth is contracts; NF/BF depth is underlying units. P&L still uses lot-size units. */
    public static long requiredBookQuantity(String exchange,int lotSize,int lots) {
        if(lotSize<1||lots<1||!Set.of("MX","NF","BF").contains(Objects.toString(exchange,"")))throw new IllegalArgumentException("Exact option sizing required");
        return "MX".equals(exchange)?lots:Math.multiplyExact((long)lotSize,lots);
    }
    public static String bookQuantityUnit(String exchange){return "MX".equals(exchange)?"CONTRACTS":"UNITS";}
    public static boolean book(QuoteCacheService.QuoteSnapshot quote,int code,String exchange,Instant now,long quantity) {
        return "READY".equals(bookReason(quote,code,exchange,now,quantity));
    }
    public static String bookReason(QuoteCacheService.QuoteSnapshot q,int code,String exchange,Instant now,long quantity) {
        if(q==null)return "OPTION_BOOK_MISSING";
        if(!Objects.equals(q.getScripCode(),code))return "OPTION_BOOK_SCRIP_MISMATCH";
        if(!"SHAREKHAN_WS".equals(q.getBookSource()))return "OPTION_BOOK_SOURCE_MISMATCH";
        if(!sameExchange(exchange,q.getBookExchange()))return "OPTION_BOOK_EXCHANGE_MISMATCH";
        if(!("scrip:"+code).equals(q.getBookProviderIdentity()))return "OPTION_BOOK_IDENTITY_MISMATCH";
        if(!q.hasBook()||!q.isCoherentBook()||!Double.isFinite(q.getBestBid())||!Double.isFinite(q.getBestAsk())
                ||q.getBestAsk()<q.getBestBid())return "OPTION_BOOK_INVALID_OR_INCOHERENT";
        if(q.getLastBookAt()==null)return "OPTION_BOOK_TIMESTAMP_MISSING";
        if(q.getLastBookAt().isAfter(now))return "OPTION_BOOK_TIMESTAMP_FUTURE";
        if(!recent(q.getLastBookAt(),now))return "OPTION_BOOK_STALE";
        if(quantity<0)return "OPTION_REQUIRED_QUANTITY_INVALID";
        if(q.getAskQuantity()==null)return "OPTION_ASK_QUANTITY_MISSING";
        if(!Double.isFinite(q.getAskQuantity())||q.getAskQuantity()<0||q.getAskQuantity()!=Math.rint(q.getAskQuantity()))return "OPTION_ASK_QUANTITY_INVALID";
        return q.getAskQuantity()>=quantity?"READY":"OPTION_ASK_QUANTITY_INSUFFICIENT";
    }
    @FunctionalInterface
    public interface UnderlyingFreshness {
        boolean test(QuoteCacheService.QuoteSnapshot quote,int code,String exchange,Instant now);
    }
    public static boolean valid(TriggeredTradeSetupEntity trade,QuoteCacheService.QuoteSnapshot quote,LocalDateTime now) {
        return valid(trade,quote,now,ThreeCandleEntryGuard::fresh);
    }
    public static boolean valid(TriggeredTradeSetupEntity trade,QuoteCacheService.QuoteSnapshot quote,LocalDateTime now,UnderlyingFreshness freshness) {
        try {
            var fields=trade.getStrategyDecision().split("\\|",-1);
            if(fields.length!=7||!"THREE_CANDLE_V1".equals(fields[0]))return false;
            int code=Integer.parseInt(fields[2]);var end=LocalDateTime.parse(fields[3]);
            boolean pe="PE".equals(fields[4]);double trigger=Double.parseDouble(fields[5]),stop=Double.parseDouble(fields[6]);
            String expectedExchange="MX".equals(fields[1])?"MX":"BC".equals(fields[1])?"BF":"NF";
            if(!Set.of("NC","BC","MX").contains(fields[1])||!expectedExchange.equals(trade.getExchange())
                    ||!Objects.equals(trade.getSpotScripCode(),code)||!Objects.equals(trade.getOptionType(),fields[4])
                    ||!Set.of("CE","PE").contains(fields[4])||!Objects.equals(trade.getStopLoss(),stop)
                    ||!Double.isFinite(trigger)||!Double.isFinite(stop)||stop<=0||trigger<=0)return false;
            var cutoff="MX".equals(fields[1])?LocalTime.of(23,0):LocalTime.of(15,30);
            if(now.isBefore(end)||!now.isBefore(end.plusMinutes(5))||!now.toLocalTime().isBefore(cutoff))return false;
            if(quote==null||!Objects.equals(quote.getScripCode(),code)||!freshness.test(quote,code,fields[1],now.atZone(NiftyThreeCandleRules.IST).toInstant()))return false;
            double price=quote.getLastTradedPrice();
            return pe?price<=trigger&&price<stop&&trade.getTarget1()!=null&&price>trade.getTarget1()
                    :price>=trigger&&price>stop&&trade.getTarget1()!=null&&price<trade.getTarget1();
        }catch(RuntimeException invalid){return false;}
    }
    private static boolean recent(Instant at,Instant now){return at!=null&&!at.isAfter(now)&&!at.isBefore(now.minusSeconds(5));}
    private static boolean sameExchange(String expected,String actual){
        return Objects.equals(expected,actual)||Objects.equals(switch(expected){case "NC"->"NSE";case "BC"->"BSE";case "NF"->"NFO";case "BF"->"BFO";case "MX"->"MCX";default->expected;},actual);
    }
}
