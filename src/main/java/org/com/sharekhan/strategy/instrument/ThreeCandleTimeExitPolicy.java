package org.com.sharekhan.strategy.instrument;

import lombok.RequiredArgsConstructor;
import org.com.sharekhan.dto.*;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.execution.TradeExecutionSettings;
import org.com.sharekhan.repository.StrategyCandleHistoryRepository;
import org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** Opted-in subscriptions use the existing durable time-exit lifecycle. No broker calls here. */
@Service @RequiredArgsConstructor @lombok.extern.slf4j.Slf4j
public class ThreeCandleTimeExitPolicy {
    private static final String PREFIX="THREE_CANDLE_15M:";
    private static final String ENTRY_STOP_PREFIX="THREE_CANDLE_BE15:";
    private final StrategyCandleHistoryRepository candles;
    private final ThreeCandleQuotes quotes;
    private final org.com.sharekhan.repository.TriggeredTradeSetupRepository trades;
    private final org.com.sharekhan.repository.ScriptMasterRepository scripts;
    @org.springframework.beans.factory.annotation.Autowired @org.springframework.context.annotation.Lazy
    private org.com.sharekhan.strategy.nifty.NiftyThreeCandleMarketData marketData;

    /** Refresh history outside price/claim transactions, even while an open trade blocks entry evaluation. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString="${app.trading.three-candle.time-exit-history-ms:10000}")
    public void refreshHistory() {
        var now=LocalDateTime.now(NiftyThreeCandleRules.IST);
        var refreshed=new HashSet<Integer>();
        for(var trade:trades.findByExecutionSettings_TimeExitMinutesIsNotNullAndStatusIn(List.of(
                org.com.sharekhan.enums.TriggeredTradeStatus.EXECUTED,
                org.com.sharekhan.enums.TriggeredTradeStatus.TARGET_ORDER_PLACED))) {
            if(!owns(trade)||trade.getEntryAt()==null)continue;
            var end=historyEnd(trade,trade.getEntryAt(),now);
            boolean historyDue=entryStopEnabled(trade)?end.isAfter(trade.getEntryAt()):!now.isBefore(end);
            if(!historyDue||!refreshed.add(trade.getSpotScripCode()))continue;
            try {
                var evidence=history(trade,trade.getEntryAt(),end);
                if(evidence.ready()||evidence.progressAt()!=null)continue;
                var script=scripts.findByScripCode(trade.getSpotScripCode());
                if(script!=null&&exchange(trade).equals(script.getExchange()))marketData.candles(script,now);
            }catch(RuntimeException unavailable){log.warn("Three Candles time-exit history awaiting data for {}: {}",trade.getId(),unavailable.getClass().getSimpleName());}
        }
    }
    @Value("${THREE_CANDLE_NO_PROGRESS_SUBSCRIPTION_IDS:}")
    private String subscriptionIds="";
    @Value("${THREE_CANDLE_ENTRY_STOP_SUBSCRIPTION_IDS:}")
    private String entryStopSubscriptionIds="";

    public void configure(StrategyApplyRequest request,TriggerRequest trigger) {
        boolean enabled=request.getSubscriptionId()!=null && Arrays.stream(subscriptionIds.split(","))
                .map(String::trim).anyMatch(request.getSubscriptionId().toString()::equals);
        if(!enabled || !("NC".equals(request.getExchange()) && "NIFTY".equals(request.getSymbol())
                || "BC".equals(request.getExchange()) && "SENSEX".equals(request.getSymbol())))return;
        double risk=Math.abs(trigger.getEntryPrice()-trigger.getStopLoss());
        if(!Double.isFinite(risk)||risk<=0)throw new IllegalArgumentException("Time-exit requires a valid initial underlying risk");
        boolean pe="PE".equals(trigger.getOptionType());
        var settings=trigger.getExecutionSettings()==null?new TradeExecutionSettings():trigger.getExecutionSettings().copy();
        settings.setTimeExitMinutes(15);settings.setTimeExitUseSpot(true);
        settings.setTimeExitProgressPrice(trigger.getEntryPrice()+(pe?-0.5:0.5)*risk);
        settings.setTimeExitProgressDirection(pe?TradeExecutionSettings.Direction.BELOW:TradeExecutionSettings.Direction.ABOVE);
        settings.setTimeExitGroupId((selected(request,entryStopSubscriptionIds)?ENTRY_STOP_PREFIX:PREFIX)+UUID.randomUUID());trigger.setExecutionSettings(settings);
    }
    public static boolean owns(TriggeredTradeSetupEntity trade) {
        var c=trade==null?null:trade.getExecutionSettings();
        return c!=null && c.getTimeExitGroupId()!=null && (c.getTimeExitGroupId().startsWith(PREFIX)||c.getTimeExitGroupId().startsWith(ENTRY_STOP_PREFIX))
                && NiftyThreeCandleRules.genericSource(trade.getSource())
                && Integer.valueOf(15).equals(c.getTimeExitMinutes()) && Boolean.TRUE.equals(c.getTimeExitUseSpot())
                && c.getTimeExitProgressPrice()!=null
                && ("NIFTY".equals(trade.getSymbol()) && Integer.valueOf(20000).equals(trade.getSpotScripCode())
                    || "SENSEX".equals(trade.getSymbol()) && Integer.valueOf(999901).equals(trade.getSpotScripCode()));
    }
    private static boolean selected(StrategyApplyRequest request,String ids) {
        return request.getSubscriptionId()!=null && Arrays.stream(ids.split(",")).map(String::trim)
                .anyMatch(request.getSubscriptionId().toString()::equals);
    }
    public static boolean entryStopEnabled(TriggeredTradeSetupEntity trade) {
        return owns(trade) && trade.getExecutionSettings().getTimeExitGroupId().startsWith(ENTRY_STOP_PREFIX)
                && Boolean.TRUE.equals(trade.getUseSpotForSl());
    }
    /** Initial C3 SL remains immutable; only this opted-in spot policy consumes trailingSl as active protection. */
    public static Double effectiveSpotStop(TriggeredTradeSetupEntity trade) {
        Double initial=trade.getStopLoss(),active=trade.getTrailingSl();
        if(!entryStopEnabled(trade)||!positive(initial)||!positive(active))return initial;
        return "PE".equals(trade.getOptionType())?Math.min(initial,active):Math.max(initial,active);
    }
    public static LocalDateTime historyEnd(TriggeredTradeSetupEntity trade,LocalDateTime start,LocalDateTime now) {
        var due=deadline(start,15);
        var closed=now.withMinute(now.getMinute()/5*5).withSecond(0).withNano(0);
        return entryStopEnabled(trade)&&closed.isBefore(due)?closed:due;
    }
    public static boolean positive(Double value){return value!=null&&Double.isFinite(value)&&value>0;}
    public static LocalDateTime deadline(LocalDateTime start,int minutes) {
        var due=start.plusMinutes(minutes);var bucket=due.withMinute(due.getMinute()/5*5).withSecond(0).withNano(0);
        return bucket.isBefore(due)?bucket.plusMinutes(5):bucket;
    }
    public record Observation(Double price,LocalDateTime at) { }
    public Observation observation(TriggeredTradeSetupEntity trade,LocalDateTime now) {
        String exchange=exchange(trade);int code=trade.getSpotScripCode();
        var q=quotes.cached(code,exchange);var at=now.atZone(NiftyThreeCandleRules.IST).toInstant();
        if(!quotes.fresh(q,code,exchange,at))return new Observation(null,null);
        return new Observation(q.getLastTradedPrice(),LocalDateTime.ofInstant(q.getLastLtpAt(),NiftyThreeCandleRules.IST));
    }
    public record Evidence(boolean ready,LocalDateTime progressAt) { }
    public Evidence history(TriggeredTradeSetupEntity trade,LocalDateTime start,LocalDateTime due) {
        String key=exchange(trade)+":"+trade.getSpotScripCode();
        var series=new HashMap<LocalDateTime,StrategyCandleHistoryEntity>();
        for(var b:candles.findTop250ByInstrumentKeyOrderByCandleTimeDesc(key))
            if(valid(b))series.put(b.getCandleTime(),b);
        var bucket=start.withMinute(start.getMinute()/5*5).withSecond(0).withNano(0);
        boolean complete=true,ambiguous=false;
        for(var at=bucket;at.isBefore(due);at=at.plusMinutes(5)) {
            var bar=series.get(at);
            if(bar==null){complete=false;continue;}
            if(reached(trade,bar)) {
                if(at.isBefore(start))ambiguous=true; // The extreme may precede the fill; do not invent its ordering.
                else return new Evidence(true,at.plusMinutes(5));
            }
        }
        return new Evidence(complete&&!ambiguous,null);
    }
    private static boolean reached(TriggeredTradeSetupEntity t,StrategyCandleHistoryEntity b) {
        return t.getExecutionSettings().getTimeExitProgressDirection()==TradeExecutionSettings.Direction.ABOVE
                ? b.getHighPrice()+1e-8>=t.getExecutionSettings().getTimeExitProgressPrice()
                : b.getLowPrice()-1e-8<=t.getExecutionSettings().getTimeExitProgressPrice();
    }
    private static boolean valid(StrategyCandleHistoryEntity b) {
        return b.getCandleTime()!=null && b.getCandleTime().getMinute()%5==0 && b.getCandleTime().getSecond()==0
                && b.getCandleTime().getNano()==0 && Double.isFinite(b.getHighPrice()) && Double.isFinite(b.getLowPrice())
                && Double.isFinite(b.getOpenPrice()) && Double.isFinite(b.getClosePrice()) && b.getLowPrice()>0
                && b.getHighPrice()>=Math.max(b.getOpenPrice(),b.getClosePrice())
                && b.getLowPrice()<=Math.min(b.getOpenPrice(),b.getClosePrice()) && b.getHighPrice()>b.getLowPrice();
    }
    private static String exchange(TriggeredTradeSetupEntity trade){return "SENSEX".equals(trade.getSymbol())?"BC":"NC";}
}
