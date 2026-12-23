package org.com.sharekhan.strategy;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.analysis.DhanBtstMarketSnapshot;
import org.com.sharekhan.analysis.DhanDailyHistoryClient;
import org.com.sharekhan.analysis.StockDailyHistoryStore;
import org.com.sharekhan.analysis.NseCashDailyHistory;
import org.com.sharekhan.dhan.DhanInstrumentResolver;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.repository.StrategySubscriptionRepository;
import org.com.sharekhan.service.NseMarketCalendar;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

@Component
@RequiredArgsConstructor
@Slf4j
class FnoBtstScanner {
    private static final DateTimeFormatter TRADE_TIME = DateTimeFormatter.ofPattern("dd/MM/uuuu HH:mm:ss");
    private final ScriptMasterRepository scripts;
    private final StrategySubscriptionRepository subscriptions;
    private final StockDailyHistoryStore history;
    private final NseCashDailyHistory officialHistory;
    private final DhanDailyHistoryClient historicalClient;
    private final DhanInstrumentResolver instruments;
    private final DhanBtstMarketSnapshot market;
    private final NseMarketCalendar calendar;
    private final IndicatorService indicators;

    @Value("${app.strategy.fno-btst.unusual-volume-multiple:1.5}")
    private double volumeMultiple;


    record Signal(String symbol, double spot, long volume) {}
    record Scan(List<Signal> signals, int evaluated, int universe, boolean marketRejected) {}
    private record Prepared(String securityId, List<StrategyCandle> bars) {}

    @Scheduled(cron = "0 30 14 * * MON-FRI", zone = "Asia/Kolkata")
    void prepareDailyHistory() {
        LocalDate day = LocalDate.now(StrategySupport.MARKET_ZONE);
        if (!FnoBtstRules.tradingDay(calendar, day) || !subscriptions.existsByTemplateIdIgnoreCaseAndStatusIn(
                FnoBtstRules.TEMPLATE_ID, List.of("ACTIVE", "TRIGGERED"))) return;
        LocalDate previous = previousSession(day);
        officialHistory.refreshRecent(previous);
        var official = officialHistory.readRecent(previous);
        for (String symbol : scripts.findDistinctOptionStockUnderlyingSymbols()) {
            if (LocalTime.now(StrategySupport.MARKET_ZONE).isAfter(LocalTime.of(15, 5))) break;
            try {
                var saved = history.read(symbol, previous);
                if (previous.equals(saved.latest()) && saved.candles().size() >= 50) continue;
                var identity = instruments.cashIdentity("NC", symbol);
                if (prepared(saved, identity, official.getOrDefault(symbol, List.of()), previous).isPresent()) continue;
                var member = new StockDailyHistoryStore.Member(symbol, identity.isin(), day);
                LocalDate from = saved.candles().size() < 50 ? previous.minusDays(450) : saved.latest().minusDays(7);
                var fresh = historicalClient.fetch(member, saved, from, previous);
                history.save(member, fresh.securityId(), fresh.tick(), from, previous, fresh.candles(), Instant.now());
            } catch (DhanDailyHistoryClient.Unavailable failure) {
                if (failure.stopRun) {
                    log.warn("BTST history preparation stopped: {}", failure.getMessage());
                    break;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException failure) {
                log.debug("BTST history unavailable for {}", symbol, failure);
            }
        }
    }

    Scan scan(LocalDateTime started) {
        if (!Double.isFinite(volumeMultiple) || volumeMultiple <= 1)
            throw new IllegalStateException("BTST unusual-volume multiplier must be greater than one");
        var universe = scripts.findDistinctOptionStockUnderlyingSymbols();
        LocalDate previous = previousSession(started.toLocalDate());
        Map<String, Prepared> ready = new LinkedHashMap<>();
        var official = officialHistory.readRecent(previous);
        for (String symbol : universe) {
            var saved = history.read(symbol, previous);
            if (saved.candles().size() < 50) continue;
            try {
                var identity = instruments.cashIdentity("NC", symbol);
                prepared(saved, identity, official.getOrDefault(symbol, List.of()), previous)
                        .ifPresent(input -> ready.put(symbol, input));
            } catch (DhanInstrumentResolver.MasterUnavailable unavailable) {
                throw unavailable;
            } catch (IllegalStateException unmatched) {
                log.debug("BTST excluded {} because its cash contract could not be matched", symbol);
            }
        }
        if (ready.isEmpty()) return new Scan(List.of(), 0, universe.size(), false);
        String niftyId = instruments.indexIdentity("NIFTY");
        if (!FnoBtstRules.entryWindow(LocalTime.now(StrategySupport.MARKET_ZONE)))
            throw new IllegalStateException("BTST scan minute elapsed while loading history");
        var request = new JSONObject().put("IDX_I", List.of(Long.parseLong(niftyId))).put("NSE_EQ",
                ready.values().stream().map(row -> Long.parseLong(row.securityId())).distinct().toList());
        var data = market.fetch(request);
        LocalDateTime received = LocalDateTime.now(StrategySupport.MARKET_ZONE);
        if (!FnoBtstRules.entryWindow(received.toLocalTime()) || !received.toLocalDate().equals(started.toLocalDate()))
            throw new IllegalStateException("BTST snapshot missed the 15:15 IST window");
        var nifty = data.getJSONObject("IDX_I").optJSONObject(niftyId);
        if (nifty == null) throw new IllegalStateException("Nifty market filter is unavailable");
        double indexPrice = nifty.optDouble("last_price");
        double previousClose = nifty.getJSONObject("ohlc").optDouble("close");
        if (!positive(indexPrice) || !positive(previousClose))
            throw new IllegalStateException("Nifty market filter is unavailable");
        if (indexPrice < previousClose * 0.99) return new Scan(List.of(), 0, universe.size(), true);

        var cash = data.getJSONObject("NSE_EQ");
        var signals = new ArrayList<Signal>();
        int evaluated = 0;
        for (var entry : ready.entrySet()) {
            var row = entry.getValue();
            var current = currentBar(cash.optJSONObject(row.securityId()), received);
            if (current.isEmpty()) continue;
            var bars = new ArrayList<>(row.bars());
            bars.add(current.get());
            evaluated++;
            if (FnoBtstRules.matches(bars, indicators, volumeMultiple)) {
                signals.add(new Signal(entry.getKey(), current.get().close(), current.get().volume()));
            }
        }
        return new Scan(topByVolume(signals), evaluated, universe.size(), false);
    }

    private Optional<Prepared> prepared(StockDailyHistoryStore.Saved saved, DhanInstrumentResolver.CashIdentity identity,
                                        List<NseCashDailyHistory.EquityBar> official, LocalDate through) {
        String id = identity.instrument().securityId();
        if (saved.candles().size() < 50 || !id.equals(saved.securityId())) return Optional.empty();
        var bars = new ArrayList<>(saved.candles());
        for (var row : official) {
            var last = bars.getLast();
            if (!row.candle().date().isAfter(last.date())) continue;
            if (!id.equals(row.securityId()) || !identity.isin().equals(row.isin())
                    || !last.date().equals(previousSession(row.candle().date()))
                    || Math.abs(last.close() - row.previousClose()) > identity.instrument().tickSize().doubleValue() + 1e-7) break;
            bars.add(row.candle());
        }
        if (!through.equals(bars.getLast().date())) return Optional.empty();
        return Optional.of(new Prepared(id, bars.stream().map(c -> new StrategyCandle(c.date(), c.time(),
                c.open(), c.high(), c.low(), c.close(), c.volume())).toList()));
    }

    static List<Signal> topByVolume(List<Signal> signals) {
        return signals.stream().sorted(Comparator.comparingLong(Signal::volume).reversed()
                .thenComparing(Signal::symbol)).limit(5).toList();
    }

    static Optional<StrategyCandle> currentBar(JSONObject quote, LocalDateTime received) {
        if (quote == null || quote.optJSONObject("ohlc") == null) return Optional.empty();
        try {
            var traded = LocalDateTime.parse(quote.optString("last_trade_time"), TRADE_TIME);
            if (traded.isBefore(received.minusMinutes(2)) || traded.isAfter(received)) return Optional.empty();
        } catch (DateTimeParseException invalid) {
            return Optional.empty();
        }
        var daily = quote.getJSONObject("ohlc");
        double open = daily.optDouble("open"), high = daily.optDouble("high");
        double low = daily.optDouble("low"), close = quote.optDouble("last_price");
        long volume = quote.optLong("volume", 0);
        if (!positive(open) || !positive(close) || !positive(low) || !positive(high) || volume <= 0
                || low > Math.min(open, close) || high < Math.max(open, close)) return Optional.empty();
        return Optional.of(new StrategyCandle(received.toLocalDate(), received.toLocalTime(), open, high, low, close, volume));
    }

    private static boolean positive(double value) { return Double.isFinite(value) && value > 0; }

    private LocalDate previousSession(LocalDate day) {
        do { day = day.minusDays(1); } while (!FnoBtstRules.tradingDay(calendar, day));
        return day;
    }
}
