package org.com.sharekhan.strategy.nifty;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.repository.*;
import org.com.sharekhan.strategy.StrategyFeedChanged;
import org.com.sharekhan.strategy.StrategySupport;
import org.com.sharekhan.ws.WebSocketSubscriptionService;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.event.*;
import java.util.*;

/** Owns market-data demand only. Never evaluates a strategy or submits an order. */
@Component @RequiredArgsConstructor @Slf4j
public class NiftyThreeCandleFeedLifecycle {
    private final StrategySubscriptionRepository subscriptions;
    private final TriggeredTradeSetupRepository trades;
    private final StrategySupport support;
    private final ScriptMasterRepository scripts;
    private final WebSocketSubscriptionService feeds;
    private final Set<String> held=new HashSet<>();
    private final Set<String> heldFull=new HashSet<>();
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private org.com.sharekhan.strategy.instrument.StrategyInstrumentResolver instruments;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private org.com.sharekhan.strategy.mcx.NaturalGasMarketData commodityData;
    private static final Set<org.com.sharekhan.enums.TriggeredTradeStatus> TERMINAL=Set.of(
            org.com.sharekhan.enums.TriggeredTradeStatus.EXITED_SUCCESS,org.com.sharekhan.enums.TriggeredTradeStatus.COMPLETED,
            org.com.sharekhan.enums.TriggeredTradeStatus.CANCELLED,org.com.sharekhan.enums.TriggeredTradeStatus.REJECTED);

    @EventListener(ApplicationReadyEvent.class)
    public void started(){refresh();}

    @TransactionalEventListener(phase=TransactionPhase.AFTER_COMMIT,fallbackExecution=true)
    @Transactional(propagation=Propagation.REQUIRES_NEW,readOnly=true)
    public void changed(StrategyFeedChanged event){if(NiftyThreeCandleRules.TEMPLATE.equalsIgnoreCase(event.templateId()))refresh();}

    public void refresh(){
        try {reconcile();}
        catch(RuntimeException failure){log.warn("Nifty feed ownership refresh awaiting data: {}",failure.getClass().getSimpleName());}
    }

    synchronized void reconcile(){
        var active=subscriptions.findByStatusInOrderByIdDesc(List.of("ACTIVE","TRIGGERED")).stream()
                .filter(s->NiftyThreeCandleRules.TEMPLATE.equalsIgnoreCase(s.getTemplateId())&&s.getId()!=null)
                .filter(s->List.of("ACTIVE","TRIGGERED").contains(s.getStatus())).toList();
        var desired=new LinkedHashMap<String,String>();
        var unavailable=new HashSet<String>();
        for(var subscription:active) {
            String owner="NIFTY_3C_SUB:"+subscription.getId();
            try {
                org.com.sharekhan.entity.ScriptMasterEntity underlying;
                if(subscription.getExchange()==null&&(subscription.getSymbol()==null||"NIFTY".equalsIgnoreCase(subscription.getSymbol()))) {
                    underlying=support.resolveSpotScript("NIFTY");
                    if(!"NC".equalsIgnoreCase(underlying.getExchange()))throw new IllegalStateException("Exact Nifty spot unavailable");
                } else {
                    var instrument=instruments.resolve(subscription.getExchange(),subscription.getSymbol(),java.time.LocalDate.now(NiftyThreeCandleRules.IST));
                    underlying=instrument.underlying();
                    if(instrument.commodity())commodityData.watch(underlying.getScripCode());
                }
                if(underlying.getScripCode()==null)throw new IllegalStateException("Underlying identity unavailable");
                desired.put(owner,underlying.getExchange()+underlying.getScripCode());
            } catch(RuntimeException missing) {
                unavailable.add(owner);log.warn("Three Candles subscription {} feed awaiting instrument metadata",subscription.getId());
            }
        }
        for(String source:List.of(NiftyThreeCandleRules.SOURCE,NiftyThreeCandleRules.GENERIC_SOURCE,NiftyThreeCandleRules.COMMODITY_SOURCE))
        for(var position:trades.findBySource(source)) {
            if(position.getId()==null || (position.getStatus()!=null && TERMINAL.contains(position.getStatus())))continue;
            String owner="NIFTY_3C_TRADE:"+position.getId();
            try {
                var underlying=position.getSpotScripCode()==null?null:scripts.findByScripCode(position.getSpotScripCode());
                if(underlying==null || !Set.of("NC","BC","MX").contains(underlying.getExchange()))
                    throw new IllegalStateException("Open Three Candles underlying identity unavailable");
                if("MX".equals(underlying.getExchange()))commodityData.watch(underlying.getScripCode());
                desired.put(owner,underlying.getExchange()+underlying.getScripCode());
            } catch(RuntimeException missing) {
                unavailable.add(owner);log.warn("Three Candles trade {} feed awaiting underlying metadata",position.getId());
            }
            if(NiftyThreeCandleRules.genericSource(position.getSource())) {
                String optionOwner="NIFTY_3C_OPTION_TRADE:"+position.getId();
                try {
                    var option=position.getScripCode()==null?null:scripts.findByScripCode(position.getScripCode());
                    if(option==null||!Set.of("NF","BF","MX").contains(Objects.toString(option.getExchange(),""))
                            ||!Objects.equals(option.getExchange(),position.getExchange())
                            ||!Set.of("CE","PE").contains(Objects.toString(option.getOptionType(),"")))
                        throw new IllegalStateException("Open Three Candles option identity unavailable");
                    desired.put(optionOwner,option.getExchange()+option.getScripCode());
                }catch(RuntimeException missing){unavailable.add(optionOwner);log.warn("Three Candles trade {} feed awaiting option metadata",position.getId());}
            }
        }
        // Acquire first: pausing a subscription must not interrupt its open position's feed.
        for(var entry:desired.entrySet()){
            boolean full=entry.getValue().startsWith("MX")||entry.getKey().startsWith("NIFTY_3C_OPTION_TRADE:"); // MCX publishes futures prices through its full feed.
            boolean retained=full?feeds.retainFullFeed(entry.getKey(),entry.getValue()):feeds.retainLtpFeed(entry.getKey(),entry.getValue());
            if(!retained)throw new IllegalStateException("Unable to retain Three Candles feed demand");
            if(full){heldFull.add(entry.getKey());if(held.remove(entry.getKey()))feeds.releaseLtpFeed(entry.getKey());}
            else {held.add(entry.getKey());if(heldFull.remove(entry.getKey()))feeds.releaseFullFeed(entry.getKey());}
        }
        for(String owner:new HashSet<>(held))if(!desired.containsKey(owner)&&!unavailable.contains(owner)){feeds.releaseLtpFeed(owner);held.remove(owner);}
        for(String owner:new HashSet<>(heldFull))if(!desired.containsKey(owner)&&!unavailable.contains(owner)){feeds.releaseFullFeed(owner);heldFull.remove(owner);}
    }
}
