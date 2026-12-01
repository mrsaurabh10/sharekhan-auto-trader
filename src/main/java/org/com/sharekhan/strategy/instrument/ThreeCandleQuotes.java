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
    private static boolean equity(String exchange){return "NC".equals(exchange)||"BC".equals(exchange);}
}
