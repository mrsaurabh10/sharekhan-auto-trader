package org.com.sharekhan.strategy.instrument;

import lombok.RequiredArgsConstructor;
import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.dto.*;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.repository.*;
import org.com.sharekhan.service.*;
import org.com.sharekhan.strategy.*;
import org.com.sharekhan.strategy.mcx.*;
import org.com.sharekhan.strategy.nifty.*;
import org.com.sharekhan.strategy.run.StrategyRunCoordinator;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** One signal/calculation path for all selected instruments and execution brokers. */
@Service @RequiredArgsConstructor
public class ThreeCandleInstrumentStrategy {
    private final StrategyInstrumentResolver resolver;
    private final BrokerCredentialsRepository brokers;
    private final TriggerTradeRequestRepository requests;
    private final TriggeredTradeSetupRepository trades;
    private final NaturalGasMarketData commodityData;
    private final NaturalGasDataPolicy commodityDataPolicy;
    private final NiftyThreeCandleMarketData equityData;
    private final QuoteCacheService quotes;
    private final ThreeCandleQuotes underlyingQuotes;
    private final ThreeCandleOptionFeeds optionFeeds;
    private final TradeExecutionService execution;
    private final StrategySupport support;
    private final NseMarketCalendar calendar;
    private final StrategyRunCoordinator runs;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private ThreeCandleTimeExitPolicy timeExitPolicy;
    private Clock clock=Clock.system(NiftyThreeCandleRules.IST);
    private static final Set<TriggeredTradeStatus> FLAT=Set.of(TriggeredTradeStatus.EXITED_SUCCESS,TriggeredTradeStatus.COMPLETED,
            TriggeredTradeStatus.CANCELLED,TriggeredTradeStatus.REJECTED,TriggeredTradeStatus.FAILED);
    private static final List<TriggeredTradeStatus> PENDING=List.of(TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION,
            TriggeredTradeStatus.ENTRY_SUBMITTING,TriggeredTradeStatus.TRIGGERED,TriggeredTradeStatus.FAILED);
    public void validateConfiguration(StrategyApplyRequest request) {
        var broker=ownedBroker(request);
        String name=Objects.toString(broker.getBrokerName(),"").toUpperCase(Locale.ROOT);
        // These are existing execution adapter capabilities, independent of the signal rules.
        if("MX".equals(request.getExchange())&&!Set.of("SIMULATOR","SHAREKHAN").contains(name))
            throw new IllegalArgumentException("The selected broker does not support MCX execution; choose Simulator or Sharekhan");
        if(!Set.of("SIMULATOR","SHAREKHAN","MSTOCK","DHAN").contains(name))
            throw new IllegalArgumentException("The selected broker has no supported execution adapter");
        resolver.resolve(request.getExchange(),request.getSymbol(),LocalDate.now(clock));
    }
    public synchronized StrategyApplyResponse apply(StrategyApplyRequest request,LocalDateTime now) {
        var instrument=resolver.resolve(request.getExchange(),request.getSymbol(),now.toLocalDate());
        var source=instrument.commodity()?commodityDataPolicy.sourceForBroker(ownedBroker(request).getBrokerName()):null;
        String dataContext=source==null?"":"; candleSource="+source;
        if(!tradingDay(instrument,now)||now.toLocalTime().isBefore(instrument.open().plusMinutes(15))
                ||!now.toLocalTime().isBefore(instrument.entryCutoff()))return waiting(request,"Waiting for the selected exchange's entry session"+dataContext);
        var prior=owned(request);
        if(prior.stream().anyMatch(t->t.getStatus()==null||!FLAT.contains(t.getStatus())||uncertain(t.getReason())))
            return waiting(request,"An existing position or uncertain entry for this instrument needs reconciliation");
        if(requests.findBySourceIgnoreCaseAndStatusIn(request.getSource(),PENDING).stream()
                .filter(t->Objects.equals(t.getAppUserId(),request.getUserId())&&Objects.equals(t.getBrokerCredentialsId(),request.getBrokerCredentialsId()))
                .filter(t->request.getSymbol().equals(t.getSymbol())&&instrumentExchange(request).equals(t.getExchange()))
                .anyMatch(t->t.getStatus()!=TriggeredTradeStatus.FAILED||uncertain(t.getReason())))
            return waiting(request,"An existing entry request for this instrument is unresolved");
        if(dailyNet(prior,now.toLocalDate())<=-NiftyThreeCandleRules.dailyLoss(request.getLots())
                ||prior.stream().anyMatch(t->today(t,now.toLocalDate())&&"STRATEGY_MAX_LOSS".equals(t.getExitReason())))
            return waiting(request,"Daily loss limit reached for this instrument; entries stopped for today");
        var underlying=instrument.underlying();
        if(instrument.commodity())commodityData.watch(underlying.getScripCode());
        execution.warmUpSpotLtp(underlying,"Three Candles selected underlying");
        var bars=!instrument.commodity()?equityData.candles(underlying,now)
                :source==NaturalGasCandleSource.SHOONYA_TPS?commodityData.shoonyaCandles(underlying,now)
                :commodityData.candles(underlying.getScripCode(),now);
        var check=NiftyThreeCandleRules.check(bars,now,instrument.open(),instrument.entryCutoff(),instrument.breakoutIncrement());
        var signal=check.signal();
        if(signal==null)return waiting(request,check.reason()+dataContext);
        if(prior.stream().anyMatch(t->t.getEntryAt()!=null&&t.getActualEntryPrice()!=null&&signal.side().equals(t.getOptionType())
                &&!t.getEntryAt().isBefore(signal.colourRunStart())&&t.getEntryAt().isBefore(signal.end().plusMinutes(5))))
            return waiting(request,"This colour run already has a filled trade");
        if(prior.stream().anyMatch(t->t.getEntryAt()!=null&&!t.getEntryAt().isAfter(signal.end())
                &&t.getExitedAt()!=null&&!t.getExitedAt().isBefore(signal.end())))
            return waiting(request,"This pattern completed while the previous position was open");
        var quote=underlyingQuotes.current(underlying.getScripCode(),instrument.exchange());
        var observed=clock.instant();
        if(!signal.inWindow(LocalDateTime.ofInstant(observed,NiftyThreeCandleRules.IST),instrument.entryCutoff()))
            return waiting(request,"The fourth-candle entry window has expired");
        if(!underlyingQuotes.fresh(quote,underlying.getScripCode(),instrument.exchange(),observed))
            return waiting(request,"Waiting for a fresh exact underlying quote");
        double entry=quote.getLastTradedPrice();
        var option=instrument.atm(signal.side(),entry);
        var trigger=new TriggerRequest();trigger.setInstrument(instrument.symbol());trigger.setExchange(option.getExchange());
        trigger.setOptionType(signal.side());trigger.setExpiry(option.getExpiry());trigger.setStrikePrice(option.getStrikePrice());
        trigger.setUserId(request.getUserId());trigger.setBrokerCredentialsId(request.getBrokerCredentialsId());
        trigger.setSource(request.getSource());trigger.setAction("BUY");trigger.setLots(request.getLots());trigger.setQuantity(request.getLots());
        trigger.setIntraday(true);trigger.setTslEnabled(false);trigger.setUseSpotPrice(true);
        trigger.setUseSpotForEntry(true);trigger.setUseSpotForSl(true);trigger.setUseSpotForTarget(true);trigger.setSpotScripCode(underlying.getScripCode());
        trigger.setEntryPrice(entry);trigger.setStopLoss(signal.stop());trigger.setTarget1(signal.target(entry));
        trigger.setStrategyDecision(ThreeCandleEntryGuard.decision(instrument,signal));
        String feedOwner="THREE_CANDLE_OPTION:"+request.getUserId()+":"+request.getBrokerCredentialsId()+":"+instrument.exchange()+":"+instrument.symbol();
        var windowEnd=signal.end().plusMinutes(5).atZone(NiftyThreeCandleRules.IST).toInstant();
        if(!optionFeeds.warm(feedOwner,option,windowEnd))return waiting(request,"Option full-book subscription pending; scrip="+option.getScripCode());
        // Warm-up must not hold onto a price observed before subscription/metadata work.
        quote=underlyingQuotes.cached(underlying.getScripCode(),instrument.exchange());
        observed=clock.instant();
        if(!signal.inWindow(LocalDateTime.ofInstant(observed,NiftyThreeCandleRules.IST),instrument.entryCutoff()))
            return waiting(request,"The fourth-candle entry window has expired");
        if(!underlyingQuotes.fresh(quote,underlying.getScripCode(),instrument.exchange(),observed))
            return waiting(request,"Underlying quote expired during option preparation");
        entry=quote.getLastTradedPrice();
        var refreshedOption=instrument.atm(signal.side(),entry);
        if(!Objects.equals(option.getScripCode(),refreshedOption.getScripCode())) {
            optionFeeds.warm(feedOwner,refreshedOption,windowEnd);
            return waiting(request,"ATM option changed during preparation; warming scrip="+refreshedOption.getScripCode());
        }
        trigger.setEntryPrice(entry);trigger.setTarget1(signal.target(entry));
        if(!signal.crossed(entry)||(signal.pe()?entry>=signal.stop():entry<=signal.stop()))return waiting(request,"Waiting for the fourth-candle breakout");
        var book=quotes.getSharekhanSnapshot(option.getScripCode()).orElse(null);
        var at=clock.instant();
        if(!signal.inWindow(LocalDateTime.ofInstant(at,NiftyThreeCandleRules.IST),instrument.entryCutoff()))
            return waiting(request,"The fourth-candle entry window has expired");
        if(!underlyingQuotes.fresh(quote,underlying.getScripCode(),instrument.exchange(),at))
            return waiting(request,"Underlying quote expired before option-book admission");
        long required=ThreeCandleEntryGuard.requiredBookQuantity(option.getExchange(),option.getLotSize(),request.getLots());
        String bookReason=ThreeCandleEntryGuard.bookReason(book,option.getScripCode(),option.getExchange(),at,required);
        if(!"READY".equals(bookReason)) {
            if(Set.of("OPTION_BOOK_MISSING","OPTION_BOOK_STALE").contains(bookReason))optionFeeds.refresh(feedOwner,option);
            return waiting(request,bookReason+"; scrip="+option.getScripCode()+"; required="+required+" "+ThreeCandleEntryGuard.bookQuantityUnit(option.getExchange())
                    +"; askQuantity="+(book==null?null:book.getAskQuantity())+"; bookAt="+(book==null?null:book.getLastBookAt())+"; checkedAt="+at);
        }
        if(timeExitPolicy!=null)timeExitPolicy.configure(request,trigger);
        var trade=support.executeTriggeredTrade(trigger);
        return StrategyApplyResponse.builder().templateId(NiftyThreeCandleRules.TEMPLATE).symbol(instrument.symbol()).direction(signal.side())
                .status("triggered").message("ATM "+signal.side()+" entry requested; fixed C3 underlying stop and 1R target; selected broker execution applies.")
                .triggerRequest(trigger).tradeRequest(trade).breakoutClose(entry).build();
    }
    private BrokerCredentialsEntity ownedBroker(StrategyApplyRequest request) {
        return brokers.findById(request.getBrokerCredentialsId()==null?-1:request.getBrokerCredentialsId())
                .filter(b->request.getUserId()!=null&&Objects.equals(b.getAppUserId(),request.getUserId())&&Boolean.TRUE.equals(b.getActive()))
                .orElseThrow(()->new IllegalArgumentException("Choose an active owned broker account"));
    }
    private boolean tradingDay(StrategyInstrumentResolver.Instrument instrument,LocalDateTime now) {
        return instrument.commodity()?NaturalGasSession.entryAllowed(now):calendar.isTradingDay(now.toLocalDate());
    }
    private static String instrumentExchange(StrategyApplyRequest r){return "MX".equals(r.getExchange())?"MX":"BC".equals(r.getExchange())?"BF":"NF";}
    private List<TriggeredTradeSetupEntity> owned(StrategyApplyRequest r) {
        var ledger=new ArrayList<>(trades.findBySource(r.getSource()));
        if("NC".equals(r.getExchange())&&"NIFTY".equals(r.getSymbol()))ledger.addAll(trades.findBySource(NiftyThreeCandleRules.SOURCE));
        return ledger.stream().filter(t->Objects.equals(t.getAppUserId(),r.getUserId())
                &&Objects.equals(t.getBrokerCredentialsId(),r.getBrokerCredentialsId())&&r.getSymbol().equals(t.getSymbol())
                &&instrumentExchange(r).equals(t.getExchange())).toList();
    }
    private static boolean uncertain(String reason){return reason!=null&&(reason.contains("UNKNOWN")||reason.contains("UNCONFIRMED")||reason.contains("RECONCILIATION_REQUIRED"));}
    private static boolean today(TriggeredTradeSetupEntity trade,LocalDate day) {
        var at=trade.getExitedAt()!=null?trade.getExitedAt():trade.getEntryAt();return at!=null&&day.equals(at.toLocalDate());
    }
    private static double dailyNet(List<TriggeredTradeSetupEntity> prior,LocalDate day) {
        double net=0;
        for(var trade:prior)if(today(trade,day)&&trade.getActualEntryPrice()!=null) {
            if(trade.getExitPrice()==null)throw new IllegalStateException("A prior fill requires reconciliation");
            net+=netAt(trade,trade.getExitPrice());
        }
        return net;
    }
    private static double netAt(TriggeredTradeSetupEntity trade,double bid) {
        var net=TradeCostCalculator.estimatedNetPnlAtExit(trade,bid);
        if(net!=null)return net;
        return (bid-trade.getActualEntryPrice())*trade.getQuantity(); // Existing MCX model explicitly excludes fees.
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString="${app.strategy.three-candle-risk-ms:1000}")
    public void monitorDailyLoss() {
        var day=LocalDate.now(clock);var at=clock.instant();
        for(String source:List.of(NiftyThreeCandleRules.GENERIC_SOURCE,NiftyThreeCandleRules.COMMODITY_SOURCE)) {
            var all=new ArrayList<>(trades.findBySource(source));
            if(NiftyThreeCandleRules.GENERIC_SOURCE.equals(source))all.addAll(trades.findBySource(NiftyThreeCandleRules.SOURCE));
            for(var open:all) {
                if(!NiftyThreeCandleRules.genericSource(open.getSource())||open.getStatus()==null||FLAT.contains(open.getStatus())||open.getActualEntryPrice()==null||open.getQuantity()==null)continue;
                var book=quotes.getSharekhanSnapshot(open.getScripCode()).orElse(null);
                if(!ThreeCandleEntryGuard.book(book,open.getScripCode(),open.getExchange(),at,0))continue;
                var prior=all.stream().filter(t->!Objects.equals(t.getId(),open.getId())&&Objects.equals(t.getAppUserId(),open.getAppUserId())
                        &&Objects.equals(t.getBrokerCredentialsId(),open.getBrokerCredentialsId())&&Objects.equals(t.getSymbol(),open.getSymbol())
                        &&Objects.equals(t.getExchange(),open.getExchange())&&t.getStatus()!=null&&FLAT.contains(t.getStatus())).toList();
                int lots=open.getOriginalLots()!=null?open.getOriginalLots():open.getLots();
                if(dailyNet(prior,day)+netAt(open,book.getBestBid())<=-NiftyThreeCandleRules.dailyLoss(lots)&&open.getStrategyRunId()!=null)
                    runs.requestClose(open.getStrategyRunId(),"STRATEGY_MAX_LOSS");
            }
        }
    }
    private StrategyApplyResponse waiting(StrategyApplyRequest request,String message) {
        return StrategyApplyResponse.builder().templateId(NiftyThreeCandleRules.TEMPLATE).symbol(request.getSymbol()).status("waiting").message(message).build();
    }
}
