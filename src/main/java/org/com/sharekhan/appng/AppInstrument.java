package org.com.sharekhan.appng;

import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.strategy.mcx.NaturalGasContracts;
import org.com.sharekhan.strategy.mcx.NaturalGasSession;

import java.time.*;
import java.util.*;

public enum AppInstrument {
    NIFTY(20000, "NIFTY", "NC", "NF", "app_nifty"),
    BANKNIFTY(26009, "NiftyBank", "NC", "NF", "app_banknifty"),
    SENSEX(999901, "SENSEX", "BC", "BF", "app_sensex"),
    NATURALGAS(0, "NATURALGAS", "MX", "MX", "app_ng");

    final int spot;
    final String alias, cash, derivatives;
    public final String source;

    AppInstrument(int spot, String alias, String cash, String derivatives, String source) {
        this.spot = spot;
        this.alias = alias;
        this.cash = cash;
        this.derivatives = derivatives;
        this.source = source;
    }

    public static AppInstrument of(int id) {
        return switch (id) {
            case 20000 -> NIFTY;
            case 26009 -> BANKNIFTY;
            case 999901 -> SENSEX;
            default -> NATURALGAS;
        };
    }

    public static boolean indexFeed(int id, String exchange) {
        var instrument = of(id);
        return instrument.spot != 0 && (exchange == null || instrument.cash.equalsIgnoreCase(exchange));
    }

    public static boolean matches(String source, String exchange) {
        return Arrays.stream(values()).anyMatch(i -> i.source.equalsIgnoreCase(source)
                && i.derivatives.equalsIgnoreCase(exchange));
    }

    public static boolean open(TriggeredTradeSetupEntity trade, LocalDateTime now) {
        if (!matches(trade.getSource(), trade.getExchange())) return false;
        if (NATURALGAS.source.equalsIgnoreCase(trade.getSource())) return NaturalGasSession.appMarketOpen(now);
        return trade.getSpotScripCode() != null && of(trade.getSpotScripCode()).source.equalsIgnoreCase(trade.getSource())
                && indexSession(now);
    }

    static boolean indexSession(LocalDateTime now) {
        return now.getDayOfWeek().getValue() <= 5 && !now.toLocalTime().isBefore(LocalTime.of(9,15))
                && now.toLocalTime().isBefore(LocalTime.of(15,30));
    }

    boolean reference(ScriptMasterEntity row) {
        return row != null && Objects.equals(row.getScripCode(), spot) && cash.equalsIgnoreCase(row.getExchange())
                && alias.equalsIgnoreCase(row.getTradingSymbol()) && "EQ".equalsIgnoreCase(row.getInstrumentType());
    }

    boolean option(ScriptMasterEntity row) {
        return derivatives.equalsIgnoreCase(row.getExchange()) && name().equalsIgnoreCase(row.getTradingSymbol())
                && "OI".equalsIgnoreCase(row.getInstrumentType()) && NaturalGasContracts.expiry(row) != null
                && ("CE".equals(row.getOptionType()) || "PE".equals(row.getOptionType()))
                && AppNgMarket.positive(row.getStrikePrice()) && row.getLotSize() != null && row.getLotSize() > 0;
    }

    static List<LocalDate> expiries(List<ScriptMasterEntity> rows, LocalDateTime now) {
        LocalDate first = now.toLocalTime().isBefore(LocalTime.of(15,30)) ? now.toLocalDate() : now.toLocalDate().plusDays(1);
        var sides = new TreeMap<LocalDate,Set<String>>();
        for (var row : rows) {
            LocalDate date = NaturalGasContracts.expiry(row);
            if (date != null && !date.isBefore(first))
                sides.computeIfAbsent(date, ignored -> new HashSet<>()).add(row.getOptionType());
        }
        return sides.entrySet().stream().filter(entry -> entry.getValue().containsAll(List.of("CE","PE")))
                .map(Map.Entry::getKey).toList();
    }

    static ScriptMasterEntity atm(List<ScriptMasterEntity> rows, LocalDate expiry, String side, double price) {
        if (!AppNgMarket.positive(price)) throw new IllegalArgumentException("Invalid spot price");
        var strikes = new TreeMap<Double,List<ScriptMasterEntity>>();
        for (var row : rows) if (expiry.equals(NaturalGasContracts.expiry(row)))
            strikes.computeIfAbsent(row.getStrikePrice(), ignored -> new ArrayList<>()).add(row);
        var nearest = strikes.keySet().stream().min(Comparator.<Double>comparingDouble(s -> Math.abs(price-s))
                .thenComparingDouble(Double::doubleValue)).orElseThrow(IllegalArgumentException::new);
        var pair = strikes.get(nearest);
        if (pair.size() != 2 || Objects.equals(pair.getFirst().getOptionType(), pair.getLast().getOptionType()))
            throw new IllegalArgumentException("Missing or ambiguous ATM pair");
        return pair.stream().filter(row -> side.equals(row.getOptionType())).findFirst().orElseThrow(IllegalArgumentException::new);
    }
}
