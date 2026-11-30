package org.com.sharekhan.strategy.nifty;

import lombok.RequiredArgsConstructor;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.strategy.*;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

@Service @RequiredArgsConstructor
public class NiftyThreeCandleMarketData {
    private final StrategySupport support;
    private record Key(String exchange,Integer code) { }
    private record Cached(List<StrategyCandle> candles,LocalDateTime refreshed) { }
    private final Map<Key,Cached> cache=new HashMap<>();
    public synchronized List<StrategyCandle> candles(ScriptMasterEntity spot,LocalDateTime now){
        var key=new Key(spot.getExchange(),spot.getScripCode());
        cache.entrySet().removeIf(e->e.getValue().refreshed().isBefore(now.minusDays(1)));
        var previous=cache.get(key);
        var cached=previous==null?List.<StrategyCandle>of():previous.candles();
        var refreshed=previous==null?null:previous.refreshed();
        var bucket=now.withMinute(now.getMinute()/5*5).withSecond(0).withNano(0);
        boolean newBar=cached.isEmpty() || LocalDateTime.of(cached.getLast().date(),cached.getLast().time()).plusMinutes(5).isBefore(bucket);
        if(refreshed==null || refreshed.isAfter(now) || (newBar && !refreshed.plusSeconds(5).isAfter(now))){
            var load=support.loadCompletedIndicatorCandles(spot,200,now);
            cached=List.copyOf(load.candles());
            if(cache.size()>=2048&&!cache.containsKey(key))cache.clear();
            cache.put(key,new Cached(cached,now));
        }
        return List.copyOf(cached);
    }
}
