package org.com.sharekhan.strategy.instrument;

import lombok.RequiredArgsConstructor;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.ws.WebSocketSubscriptionService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** Window-bounded book demand only: no REST quote lookup and no order submission. */
@Service @RequiredArgsConstructor
public class ThreeCandleOptionFeeds {
    private final WebSocketSubscriptionService feeds;
    private final Map<String,Instant> held=new HashMap<>();
    private Clock clock=Clock.systemUTC();
    public synchronized boolean warm(String owner,ScriptMasterEntity option,Instant until) {
        expire();
        if(owner==null||owner.isBlank()||option==null||option.getScripCode()==null
                ||!Set.of("MX","NF","BF").contains(Objects.toString(option.getExchange(),""))
                ||!Set.of("CE","PE").contains(Objects.toString(option.getOptionType(),""))
                ||until==null||!until.isAfter(clock.instant())||until.isAfter(clock.instant().plusSeconds(300))
                ||held.size()>=2048&&!held.containsKey(owner))return false;
        if(!feeds.retainFullFeed(owner,option.getExchange()+option.getScripCode()))return false;
        held.put(owner,until);return true;
    }
    /** Provider re-request only; helper throttles refreshes and never changes a cached timestamp. */
    public synchronized boolean refresh(String owner,ScriptMasterEntity option) {
        expire();
        return held.containsKey(owner)&&option!=null&&option.getScripCode()!=null
                &&feeds.refreshFullFeed(owner,option.getExchange()+option.getScripCode());
    }
    @Scheduled(fixedDelayString="${app.strategy.three-candle-feed-cleanup-ms:10000}")
    public synchronized void expire() {
        var now=clock.instant();
        for(var iterator=held.entrySet().iterator();iterator.hasNext();) {
            var entry=iterator.next();
            if(!entry.getValue().isAfter(now)){feeds.releaseFullFeed(entry.getKey());iterator.remove();}
        }
    }
}
