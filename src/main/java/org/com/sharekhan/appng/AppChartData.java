package org.com.sharekhan.appng;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.service.SharekhanHistoricalService;
import org.com.sharekhan.strategy.StrategyCandle;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

@Component
@RequiredArgsConstructor
@Slf4j
public class AppChartData {
    public record Tick(int id, double price, Instant at) {}
    private record Seed(Instant refresh, LocalDate day, Double previous, List<StrategyCandle> candles) {}
    private final SharekhanHistoricalService history;
    private final ApplicationEventPublisher events;
    private final ExecutorService loader = Executors.newFixedThreadPool(2);
    private final Map<Integer,Seed> seeds = new ConcurrentHashMap<>();
    private final Set<Integer> loading = ConcurrentHashMap.newKeySet();
    private final Map<Integer,TreeMap<LocalDateTime,StrategyCandle>> observed = new HashMap<>();

    @PreDestroy void close() { loader.shutdownNow(); }

    private Seed seed(int id) {
        var now = Instant.now();
        var day = now.atZone(AppNgMarket.MARKET_ZONE).toLocalDate();
        var old = seeds.get(id);
        if ((old == null || !day.equals(old.day()) || now.isAfter(old.refresh())) && loading.add(id)) {
            loader.execute(() -> {
                try {
                    var bars = history.getRecentHistoricalCandles(id,"5minute").stream()
                            .filter(c -> c.date() != null && c.time() != null && AppNgMarket.positive(c.open()) && AppNgMarket.positive(c.high()) && AppNgMarket.positive(c.low()) && AppNgMarket.positive(c.close()))
                            .sorted(Comparator.comparing(c -> c.date().atTime(c.time())))
                            .map(c -> new StrategyCandle(c.date(), c.time(), c.open(), c.high(), c.low(), c.close(), c.volume()))
                            .toList();
                    Double prior = null;
                    for (var bar : bars) if (bar.date().isBefore(day)) prior = bar.close();
                    if (prior == null && old != null && day.equals(old.day())) prior = old.previous();
                    seeds.put(id, new Seed(Instant.now().plusSeconds(bars.isEmpty() ? 60 : 300), day, prior,
                            bars.isEmpty() && old != null ? old.candles() : bars));
                } catch (RuntimeException unavailable) {
                    log.warn("Chart history unavailable for {}", id);
                    seeds.put(id, new Seed(Instant.now().plusSeconds(60), day,
                            old != null && day.equals(old.day()) ? old.previous() : null, old == null ? List.of() : old.candles()));
                } finally {
                    loading.remove(id);
                    events.publishEvent(new AppNgStream.QuoteChanged(id));
                }
            });
        }
        return old != null && day.equals(old.day()) ? old : null;
    }

    Double previous(int id) {
        var seed = seed(id);
        return seed == null ? null : seed.previous();
    }

    @EventListener
    synchronized void tick(Tick tick) {
        var time = LocalDateTime.ofInstant(tick.at(), AppNgMarket.MARKET_ZONE);
        if (AppInstrument.of(tick.id()).spot == 0 || !AppInstrument.indexSession(time)
                || !AppNgMarket.positive(tick.price())) return;
        var key = time.withMinute(time.getMinute()/5*5).withSecond(0).withNano(0);
        var bars = observed.computeIfAbsent(tick.id(), ignored -> new TreeMap<>());
        var p = tick.price();
        bars.merge(key, new StrategyCandle(key.toLocalDate(), key.toLocalTime(), p,p,p,p,null),
                (a,b) -> new StrategyCandle(a.date(),a.time(),a.open(),Math.max(a.high(),p),Math.min(a.low(),p),p,null));
        while (bars.size() > 240) bars.pollFirstEntry();
    }

    synchronized List<StrategyCandle> index(int id, LocalDateTime now) {
        var bars = new TreeMap<LocalDateTime,StrategyCandle>();
        var history = seed(id);
        if (history != null) for (var bar : history.candles()) {
            var time = bar.date().atTime(bar.time());
            if (AppInstrument.indexSession(time) && !time.isAfter(now)) bars.put(time, bar);
        }
        observed.getOrDefault(id, new TreeMap<>()).forEach((key, live) -> bars.merge(key, live,
                (a,b) -> key.plusMinutes(5).isAfter(now)
                        ? new StrategyCandle(a.date(), a.time(), a.open(), Math.max(a.high(),b.high()),
                        Math.min(a.low(),b.low()),b.close(),null) : a));
        return List.copyOf(bars.values());
    }
}
