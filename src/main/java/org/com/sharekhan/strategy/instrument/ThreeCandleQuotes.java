package org.com.sharekhan.strategy.instrument;

import lombok.RequiredArgsConstructor;
import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.service.SpotQuoteService;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** One trusted underlying-price path for strategy evaluation and normal execution admission. */
@Service @RequiredArgsConstructor
public class ThreeCandleQuotes {
    private final QuoteCacheService cache;
    private final SpotQuoteService spots;
    private Clock clock=Clock.systemUTC();
    public QuoteCacheService.QuoteSnapshot current(int code,String exchange) {
        if(equity(exchange))return spots.spot(code,exchange);
        return "MX".equals(exchange)?cache.getSharekhanSnapshot(code).orElse(null):null;
    }
    public QuoteCacheService.QuoteSnapshot cached(int code,String exchange) {
        if(equity(exchange))return spots.cached(code,exchange);
        return "MX".equals(exchange)?cache.getSharekhanSnapshot(code).orElse(null):null;
    }
    public boolean fresh(QuoteCacheService.QuoteSnapshot quote,int code,String exchange,Instant now) {
        if(equity(exchange))return spots.fresh(quote,now,code,exchange);
        return "MX".equals(exchange)&&ThreeCandleEntryGuard.fresh(quote,code,exchange,now);
    }
    /** Read-only market-data probe: never evaluates a signal, submits an order or authenticates a broker. */
    public Map<String,Object> diagnostics(int code,String exchange) {
        var quote=current(code,exchange);var at=clock.instant();boolean accepted=fresh(quote,code,exchange,at);
        var result=new LinkedHashMap<String,Object>();result.put("scripCode",code);result.put("exchange",exchange);
        result.put("checkedAt",at);result.put("quote",quote);result.put("accepted",accepted);
        result.put("reason",accepted?"FRESH_EXACT_"+quote.getLtpSource():equity(exchange)?spots.reason(code,exchange):"WAITING_FRESH_EXACT_MCX_QUOTE");
        return result;
    }
    /** Cache-only exact option-book diagnostics; sizing is resolved from the instrument master. */
    public Map<String,Object> optionBook(org.com.sharekhan.entity.ScriptMasterEntity option,int lots) {
        if(option==null||option.getScripCode()==null||option.getLotSize()==null
                ||!Set.of("CE","PE").contains(Objects.toString(option.getOptionType(),""))||lots>1000)
            throw new IllegalArgumentException("Exact listed option and valid lots required");
        long required=ThreeCandleEntryGuard.requiredBookQuantity(option.getExchange(),option.getLotSize(),lots);
        var q=cache.getSharekhanSnapshot(option.getScripCode()).orElse(null);var at=clock.instant();
        String reason=ThreeCandleEntryGuard.bookReason(q,option.getScripCode(),option.getExchange(),at,required);
        var result=new LinkedHashMap<String,Object>();result.put("scripCode",option.getScripCode());result.put("exchange",option.getExchange());
        result.put("symbol",option.getTradingSymbol());result.put("expiry",option.getExpiry());result.put("strike",option.getStrikePrice());
        result.put("optionType",option.getOptionType());result.put("lotSize",option.getLotSize());result.put("lots",lots);
        result.put("positionUnits",Math.multiplyExact((long)option.getLotSize(),lots));result.put("requiredBookQuantity",required);
        result.put("bookQuantityUnit",ThreeCandleEntryGuard.bookQuantityUnit(option.getExchange()));result.put("quote",q);
        result.put("checkedAt",at);result.put("reason",reason);result.put("accepted","READY".equals(reason));return result;
    }
    private static boolean equity(String exchange){return "NC".equals(exchange)||"BC".equals(exchange);}
}
