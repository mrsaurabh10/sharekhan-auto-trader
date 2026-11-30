package org.com.sharekhan.strategy.instrument;

import lombok.RequiredArgsConstructor;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.strategy.StrategySupport;
import org.springframework.stereotype.Service;
import java.time.*;
import java.time.format.*;
import java.util.*;

/** Resolves the selected market first; never substitutes a similarly named instrument on another exchange. */
@Service @RequiredArgsConstructor
public class StrategyInstrumentResolver {
    private final ScriptMasterRepository scripts;
    private final StrategySupport support;
    public record Instrument(String exchange,String symbol,ScriptMasterEntity underlying,List<ScriptMasterEntity> options,
                             LocalDate optionExpiry,LocalTime open,LocalTime entryCutoff,LocalTime squareOff) {
        public boolean commodity(){return "MX".equals(exchange);}
        /** A spot index is a reference value, not a traded contract with a lot/tick. */
        public double breakoutIncrement() {
            if(validTick(underlying.getTickSize()))return underlying.getTickSize();
            if(underlying.getTickSize()==null&&!commodity()&&!options.isEmpty()
                    &&options.stream().allMatch(s->"OI".equalsIgnoreCase(s.getInstrumentType())))
                return .05; // Preserve the existing Three Candles index breakout increment.
            throw new IllegalArgumentException("Underlying price-step metadata unavailable");
        }
        public ScriptMasterEntity atm(String side,double price) {
            if(!Double.isFinite(price)||price<=0)throw new IllegalArgumentException("Invalid underlying price");
            var eligible=options.stream().filter(s->side.equalsIgnoreCase(s.getOptionType()))
                    .filter(s->optionExpiry.equals(expiry(s))).sorted(Comparator
                            .comparingDouble((ScriptMasterEntity s)->Math.abs(s.getStrikePrice()-price))
                            .thenComparingDouble(ScriptMasterEntity::getStrikePrice)).toList();
            if(eligible.isEmpty())throw new IllegalStateException("No listed "+symbol+" "+side+" contract for "+optionExpiry);
            var selected=eligible.getFirst();
            if(eligible.stream().filter(s->Objects.equals(s.getStrikePrice(),selected.getStrikePrice())).count()!=1)
                throw new IllegalStateException("Ambiguous ATM contract for "+symbol);
            requireContractMetadata(selected,commodity());return selected;
        }
    }
    public static String exchange(String value) {
        if(value==null||value.isBlank())throw new IllegalArgumentException("Select an exchange");
        return switch(value.trim().toUpperCase(Locale.ROOT)) {
            case "NC","NF","NFO","NSE" -> "NC";
            case "BC","BF","BFO","BSE" -> "BC";
            case "MX","MCX" -> "MX";
            default -> throw new IllegalArgumentException("No instrument adapter for exchange "+value);
        };
    }
    public static String symbol(String value) {
        if(value==null||value.isBlank())throw new IllegalArgumentException("Select a symbol");
        String symbol=value.trim().toUpperCase(Locale.ROOT);
        if(!symbol.matches("[A-Z0-9&_.\\- ]{1,100}"))throw new IllegalArgumentException("Select one listed symbol");
        return switch(symbol){case "NGAS" -> "NATURALGAS";case "NIFTY50" -> "NIFTY";default -> symbol;};
    }
    public List<String> symbols(String selectedExchange) {
        String exchange=exchange(selectedExchange);
        String derivatives="NC".equals(exchange)?"NF":"BC".equals(exchange)?"BF":"MX";
        LocalDate day=LocalDate.now(StrategySupport.MARKET_ZONE);
        return scripts.findByExchangeIgnoreCase(derivatives).stream().filter(s->derivatives.equalsIgnoreCase(s.getExchange())).filter(s->option(s,day,"MX".equals(exchange)))
                .map(ScriptMasterEntity::getTradingSymbol).filter(Objects::nonNull).map(String::trim)
                .map(s->s.toUpperCase(Locale.ROOT)).distinct().sorted().toList();
    }
    public Instrument resolve(String selectedExchange,String selectedSymbol,LocalDate day) {
        String exchange=exchange(selectedExchange),symbol=symbol(selectedSymbol);
        String derivatives="NC".equals(exchange)?"NF":"BC".equals(exchange)?"BF":"MX";
        var rows=scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase(derivatives,symbol);
        boolean commodity="MX".equals(exchange);
        var options=rows.stream().filter(s->derivatives.equalsIgnoreCase(s.getExchange())&&symbol.equalsIgnoreCase(s.getTradingSymbol()))
                .filter(s->option(s,day,commodity)).toList();
        var expiry=options.stream().map(StrategyInstrumentResolver::expiry).min(LocalDate::compareTo)
                .orElseThrow(()->new IllegalArgumentException("No eligible listed options for "+exchange+" / "+symbol));
        ScriptMasterEntity underlying;
        if(commodity) {
            var futures=rows.stream().filter(s->"MX".equalsIgnoreCase(s.getExchange())&&symbol.equalsIgnoreCase(s.getTradingSymbol()))
                    .filter(s->s.getInstrumentType()!=null&&s.getInstrumentType().toUpperCase(Locale.ROOT).startsWith("F"))
                    .filter(s->!Set.of("CE","PE").contains(Objects.toString(s.getOptionType(),"")))
                    .filter(s->s.getStrikePrice()==null||s.getStrikePrice()==0)
                    .filter(s->expiry(s)!=null&&!expiry(s).isBefore(expiry)).toList();
            var delivery=futures.stream().map(StrategyInstrumentResolver::expiry).min(LocalDate::compareTo)
                    .orElseThrow(()->new IllegalArgumentException("Matching underlying future unavailable for "+symbol));
            var matches=futures.stream().filter(s->delivery.equals(expiry(s))).toList();
            if(matches.size()!=1)throw new IllegalArgumentException("Ambiguous underlying futures mapping for "+symbol);
            underlying=matches.getFirst();
        } else {
            var matches=scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase(exchange,symbol).stream()
                    .filter(s->exchange.equalsIgnoreCase(s.getExchange())&&(s.getExpiry()==null||s.getExpiry().isBlank()))
                    .filter(s->s.getOptionType()==null||s.getOptionType().isBlank())
                    .filter(s->s.getStrikePrice()==null||s.getStrikePrice()==0).toList();
            if(matches.isEmpty()) {
                underlying=support.resolveSpotScript(symbol);
                if(!exchange.equalsIgnoreCase(underlying.getExchange()))throw new IllegalArgumentException("Underlying unavailable on selected exchange");
            } else {
                if(matches.size()!=1)throw new IllegalArgumentException("Ambiguous underlying identity for "+symbol);
                underlying=matches.getFirst();
            }
        }
        if(underlying.getScripCode()==null)throw new IllegalArgumentException("Underlying identity unavailable");
        if(commodity)requireContractMetadata(underlying,true);
        var resolved=new Instrument(exchange,symbol,underlying,List.copyOf(options),expiry,
                commodity?LocalTime.of(9,0):LocalTime.of(9,15),commodity?LocalTime.of(23,0):LocalTime.of(15,30),
                commodity?LocalTime.of(23,20):LocalTime.of(15,30));
        resolved.breakoutIncrement(); // Reference underlyings do not determine option quantity.
        return resolved;
    }
    private static boolean option(ScriptMasterEntity s,LocalDate day,boolean commodity) {
        var expiry=expiry(s);
        return Set.of("CE","PE").contains(Objects.toString(s.getOptionType(),""))&&expiry!=null
                &&(commodity?expiry.isAfter(day):!expiry.isBefore(day))&&s.getStrikePrice()!=null
                &&Double.isFinite(s.getStrikePrice())&&s.getStrikePrice()>0&&s.getScripCode()!=null;
    }
    public static LocalDate expiry(ScriptMasterEntity s) {
        if(s==null||s.getExpiry()==null)return null;
        for(var format:List.of(DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT),DateTimeFormatter.ISO_LOCAL_DATE))
            try{return LocalDate.parse(s.getExpiry().trim(),format);}catch(DateTimeParseException ignored){}
        return null;
    }
    private static boolean validTick(Double tick) {return tick!=null&&Double.isFinite(tick)&&tick>0;}
    private static void requireContractMetadata(ScriptMasterEntity script,boolean requireTick) {
        if(script.getScripCode()==null||script.getLotSize()==null||script.getLotSize()<=0)
            throw new IllegalArgumentException("Contract lot/identity unavailable");
        // NSE/BSE order prices already use the execution pipeline's 0.05 grid when a master tick is absent.
        // MCX contracts continue to require their explicit master tick; invalid values never use a fallback.
        if((requireTick&&script.getTickSize()==null)||(script.getTickSize()!=null&&!validTick(script.getTickSize())))
            throw new IllegalArgumentException("Contract tick metadata unavailable");
    }
}
