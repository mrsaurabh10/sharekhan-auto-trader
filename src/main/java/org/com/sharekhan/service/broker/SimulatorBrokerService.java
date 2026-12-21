package org.com.sharekhan.service.broker;

import org.com.sharekhan.util.TradeSide;

import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.dto.BrokerContext;
import org.com.sharekhan.dto.OrderPlacementResult;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.enums.Broker;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class SimulatorBrokerService implements ModifiableEntryBrokerService {
    @org.springframework.beans.factory.annotation.Autowired
    private org.com.sharekhan.cache.QuoteCacheService quotes;

    @org.springframework.beans.factory.annotation.Autowired
    private org.com.sharekhan.strategy.adxdmi.AdxDmiMarketData adxQuotes;
    private final java.util.Map<String,Double> adxConsumed=new java.util.HashMap<>();
    private synchronized double adxFill(TriggeredTradeSetupEntity trade,double fallback,boolean buy){
        if(!org.com.sharekhan.strategy.adxdmi.AdxDmiRules.premium(trade.getSource()))return fallback;
        var q=adxQuotes==null?null:adxQuotes.book(trade.getScripCode(),trade.getExchange());
        boolean valid=adxQuotes!=null && adxQuotes.freshBook(trade.getExchange(),q,java.time.Instant.now(),trade.getScripCode());
        if(!valid){
            if(buy)throw new org.com.sharekhan.exception.EntryNotReadyException("ADX simulator waiting for fresh exact option book");
            throw new IllegalStateException("ADX simulator exit waiting for fresh exact option bid");
        }
        boolean marketable=trade.getExecutionSettings()!=null && Boolean.TRUE.equals(trade.getExecutionSettings().getMarketableEntry());
        double entryLimit=marketable?fallback:trade.getEntryPrice();
        if(buy && (!Double.isFinite(entryLimit) || entryLimit<=0 || q.getBestAsk()>entryLimit+1e-7
                || (premiumStop(trade) && trade.getStopLoss()!=null && q.getBestAsk()<=trade.getStopLoss())))
            throw new org.com.sharekhan.exception.EntryNotReadyException("ADX ask exceeds submitted entry limit or premium stop");
        if(trade.getQuantity()==null || trade.getQuantity()<=0)throw new IllegalArgumentException("Simulator requires a positive trade quantity");
        boolean requireDepth=trade.getExecutionSettings()==null || !Boolean.FALSE.equals(trade.getExecutionSettings().getRequireDisplayedDepth());
        if(!requireDepth) {
            log.info("SIMULATOR_DISPLAYED_DEPTH_NOT_REQUIRED | tradeId={} | scrip={} | side={} | price={} | quantity={} | fillAssumption=fresh executable quote; displayed quantities not used",
                    trade.getId(),trade.getScripCode(),buy?"BUY":"SELL",buy?q.getBestAsk():q.getBestBid(),trade.getQuantity());
            return buy?q.getBestAsk():q.getBestBid();
        }
        if(buy && (q.getAskQuantity()==null || q.getAskQuantity()<trade.getQuantity()))
            throw new org.com.sharekhan.exception.EntryNotReadyException("ADX displayed ask depth unavailable");
        if(!buy && (q.getBidQuantity()==null || q.getBidQuantity()<trade.getQuantity()))throw new IllegalStateException("ADX bid depth unavailable; exit remains pending");
        String key=trade.getExchange()+":"+trade.getScripCode()+":"+q.getBookProviderIdentity()+":"+q.getLastBookAt()+":"+buy;
        double used=adxConsumed.getOrDefault(key,0d),available=buy?q.getAskQuantity():q.getBidQuantity();
        if(available-used<trade.getQuantity()){
            if(buy)throw new org.com.sharekhan.exception.EntryNotReadyException("ADX displayed ask depth already consumed");
            throw new IllegalStateException("ADX displayed bid depth already consumed; await a new book");
        }
        if(adxConsumed.size()>2000)adxConsumed.clear();
        adxConsumed.put(key,used+trade.getQuantity());
        return buy?q.getBestAsk():q.getBestBid();
    }

    private double naturalGasFill(TriggeredTradeSetupEntity trade, double fallback, boolean buy) {
        if (!org.com.sharekhan.strategy.mcx.NaturalGasSession.owns(trade.getSource())) return fallback;
        var q = quotes == null ? null : quotes.getSnapshot(trade.getScripCode()).orElse(null);
        var now = java.time.Instant.now();
        if (q == null || !q.hasBook() || !q.isCoherentBook() || !Double.isFinite(q.getBestBid()) || !Double.isFinite(q.getBestAsk())
                || q.getBestBid() > q.getBestAsk() || q.getLastBookAt() == null || q.getLastBookAt().isAfter(now)
                || q.getLastBookAt().isBefore(now.minusSeconds(15)) || !"SHAREKHAN_WS".equals(q.getBookSource())
                || !("scrip:" + trade.getScripCode()).equals(q.getBookProviderIdentity())) {
            if (buy) throw new org.com.sharekhan.exception.EntryNotReadyException("Simulator waiting for a fresh MCX option book");
            throw new IllegalStateException("MCX simulator exit waiting for a fresh option bid; position remains open");
        }
        if (buy && q.getBestAsk() > fallback + 0.0000001) throw new org.com.sharekhan.exception.EntryNotReadyException("MCX ask moved above the simulator entry limit");
        if(buy && org.com.sharekhan.strategy.mcx.NaturalGasAveragingStrategy.SOURCE.equalsIgnoreCase(trade.getSource())
                && (trade.getEntryPrice()==null || !Double.isFinite(trade.getEntryPrice()) || q.getBestAsk()>trade.getEntryPrice()+0.0000001
                    || q.getLastBookAt().isBefore(now.minusSeconds(5)) || q.getBestBid()<=0
                    || (q.getBestAsk()-q.getBestBid())/q.getBestAsk()>.02))
            throw new org.com.sharekhan.exception.EntryNotReadyException("Averaging ask moved or book aged beyond its admitted basket budget");
        return buy ? q.getBestAsk() : q.getBestBid();
    }


    @org.springframework.beans.factory.annotation.Autowired
    private org.com.sharekhan.strategy.batman.BatmanBooks batmanBooks;
    @org.springframework.beans.factory.annotation.Autowired private org.com.sharekhan.strategy.batman.BatmanMarketEntry batmanMarketEntry;
    private final java.util.Map<String,Long> batmanConsumed=new java.util.HashMap<>();
    @Override public boolean supportsCarryOptionShorts(){ return true; }
    private synchronized double batmanFill(TriggeredTradeSetupEntity trade,double limit,boolean entry){
        if(!org.com.sharekhan.strategy.batman.BatmanRules.owns(trade.getSource())) return limit;
        if(entry&&batmanMarketEntry!=null){var marketPrice=batmanMarketEntry.price(trade);if(marketPrice.isPresent())return marketPrice.getAsDouble();}
        if(!entry&&batmanMarketEntry!=null){var q=batmanMarketEntry.freshQuote(trade);if(q.isPresent())return TradeSide.isShort(trade)?q.get().getBestAsk():q.get().getBestBid();}
        boolean buy=entry?!TradeSide.isShort(trade):TradeSide.isShort(trade);
        var q=batmanBooks.book(trade.getScripCode(),trade.getExchange(),buy,trade.getQuantity());
        if(!org.com.sharekhan.strategy.batman.BatmanBooks.valid(q,java.time.Instant.now()))throw new org.com.sharekhan.exception.EntryNotReadyException("Batman Simulator waiting for a fresh exact option book");
        double price=buy?q.getBestAsk():q.getBestBid();var size=buy?q.getAskQuantity():q.getBidQuantity();
        if(size==null||trade.getQuantity()==null||trade.getQuantity()<1||size<trade.getQuantity() || entry&&(buy?price>limit+1e-7:price<limit-1e-7))
            throw new org.com.sharekhan.exception.EntryNotReadyException("Batman displayed price or quantity unavailable");
        String key=q.getLastBookAt()+"|"+q.getBookProviderIdentity()+"|"+trade.getScripCode()+"|"+buy;
        long used=batmanConsumed.getOrDefault(key,0L);
        if(size-used<trade.getQuantity())throw new org.com.sharekhan.exception.EntryNotReadyException("Batman displayed depth already consumed; waiting for a new book");
        // Keep every fresh observation's consumption across baskets, then retire only aged observations.
        var cutoff=java.time.Instant.now().minusSeconds(30);
        batmanConsumed.keySet().removeIf(k->java.time.Instant.parse(k.substring(0,k.indexOf('|'))).isBefore(cutoff));
        batmanConsumed.put(key,used+trade.getQuantity());return price;
    }

    private double btstFill(TriggeredTradeSetupEntity trade, double fallback, boolean entry) {
        if (!org.com.sharekhan.strategy.FnoBtstRules.SOURCE.equalsIgnoreCase(trade.getSource())) return fallback;
        var quote = batmanBooks.book(trade.getScripCode(), trade.getExchange(), entry, trade.getQuantity(), entry ? 0.05 : 1.0);
        if (!org.com.sharekhan.strategy.batman.BatmanBooks.valid(quote, java.time.Instant.now())
                || (entry && quote.getBestAsk() > trade.getEntryPrice() + 1e-7))
            throw new org.com.sharekhan.exception.EntryNotReadyException("BTST Simulator is waiting for a fresh executable option quote");
        return entry ? quote.getBestAsk() : quote.getBestBid();
    }

    @Override
    public boolean supportsMcxOptions() { return true; }

    @Override
    public Broker getBroker() {
        return Broker.SIMULATOR;
    }

    @Override
    public OrderPlacementResult placeOrder(TriggeredTradeSetupEntity trade, BrokerContext context, double ltp) {
        ltp = btstFill(trade, ltp, true);
        ltp = batmanFill(trade,adxFill(trade,naturalGasFill(trade, ltp, true),true),true);
        log.info("🚀 [SIMULATOR] Placing {} entry order for {} at {}", TradeSide.entry(trade), trade.getSymbol(), ltp);
        String orderId = "SIM-" + java.util.UUID.randomUUID();
        
        return OrderPlacementResult.builder()
                .success(true)
                .orderId(orderId)
                .status("Fully Executed")
                .attemptedPrice(ltp)
                .executedPrice(ltp)
                .build();
    }

    @Override
    public OrderPlacementResult modifyEntryOrder(TriggeredTradeSetupEntity trade,
                                                 BrokerContext context,
                                                 String orderId,
                                                 double newPrice) {
        newPrice = batmanFill(trade,adxFill(trade,naturalGasFill(trade, newPrice, true),true),true);
        log.info("🔁 [SIMULATOR] Modifying BUY order {} for {} to {}", orderId, trade.getSymbol(), newPrice);
        String effectiveOrderId = orderId != null && !orderId.isBlank()
                ? orderId
                : "SIM-" + java.util.UUID.randomUUID();

        return OrderPlacementResult.builder()
                .success(true)
                .orderId(effectiveOrderId)
                .status("Fully Executed")
                .attemptedPrice(newPrice)
                .executedPrice(newPrice)
                .build();
    }

    @Override
    public void cancelEntryOrder(TriggeredTradeSetupEntity trade,
                                 BrokerContext context,
                                 String orderId) {
        log.info("🚫 [SIMULATOR] Cancelled BUY order {} for {}", orderId, trade.getSymbol());
    }

    @Override
    public OrderPlacementResult placeExitOrder(TriggeredTradeSetupEntity trade, BrokerContext context, double exitPrice) {
        exitPrice = btstFill(trade, exitPrice, false);
        exitPrice = batmanFill(trade,adxFill(trade,naturalGasFill(trade, exitPrice, false),false),false);
        log.info("🚀 [SIMULATOR] Placing {} exit order for {} at {}", TradeSide.exit(trade), trade.getSymbol(), exitPrice);
        String orderId = "SIM-EXIT-" + java.util.UUID.randomUUID();
        
        Double pnl = null;
        Double entryPriceForPnl = resolveEntryPriceForPnl(trade);
        if (entryPriceForPnl != null && trade.getQuantity() != null) {
            pnl = TradeSide.sign(trade) * (exitPrice - entryPriceForPnl) * trade.getQuantity();
        }

        return OrderPlacementResult.builder()
                .success(true)
                .orderId(orderId)
                .status("Fully Executed")
                .attemptedPrice(exitPrice)
                .executedPrice(exitPrice)
                .pnl(pnl)
                .build();
    }

    private Double resolveEntryPriceForPnl(TriggeredTradeSetupEntity trade) {
        if (trade == null) {
            return null;
        }
        if (trade.getActualEntryPrice() != null) {
            return trade.getActualEntryPrice();
        }
        if (Boolean.TRUE.equals(trade.getUseSpotForEntry())
                || (trade.getUseSpotForEntry()==null && Boolean.TRUE.equals(trade.getUseSpotPrice()))) {
            log.warn("[SIMULATOR] Cannot compute PnL for spot-referenced trade {} because actualEntryPrice is missing. entryPrice={} is a reference price.",
                    trade.getId(), trade.getEntryPrice());
            return null;
        }
        return trade.getEntryPrice();
    }

    private boolean premiumStop(TriggeredTradeSetupEntity trade) {
        return trade.getUseSpotForSl()!=null ? !trade.getUseSpotForSl() : !Boolean.TRUE.equals(trade.getUseSpotPrice());
    }
}
