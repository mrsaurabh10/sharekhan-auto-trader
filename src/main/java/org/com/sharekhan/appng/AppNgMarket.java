package org.com.sharekhan.appng;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.cache.QuoteCacheService.QuoteSnapshot;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.strategy.StrategyCandle;
import org.com.sharekhan.strategy.mcx.NaturalGasContracts;
import org.com.sharekhan.strategy.mcx.NaturalGasMarketData;
import org.com.sharekhan.ws.WebSocketSubscriptionService;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

@Service
@RequiredArgsConstructor
@Slf4j
public class AppNgMarket {
    static final String SYMBOL = "NATURALGAS";
    static final String EXCHANGE = "MX";
    static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");

    private final ScriptMasterRepository scripts;
    private final NaturalGasMarketData candles;
    private final QuoteCacheService quotes;
    private final WebSocketSubscriptionService subscriptions;

    private final Map<Integer, Instant> watched = new LinkedHashMap<>();
    private final Set<Integer> readyBooks = new HashSet<>();

    @org.springframework.beans.factory.annotation.Autowired
    private AppChartData charts;
    private final Map<Integer,String> exchanges = new java.util.concurrent.ConcurrentHashMap<>();
    private record Chain(Instant until, List<ScriptMasterEntity> rows) {}
    private final Map<AppInstrument,Chain> chains = new java.util.concurrent.ConcurrentHashMap<>();

    List<ScriptMasterEntity> indexChain(int code, boolean reload) {
        var instrument = AppInstrument.of(code);
        var current = chains.compute(instrument, (key, previous) -> {
            if (!reload && previous != null && previous.until().isAfter(Instant.now())) return previous;
            var spot = scripts.findByScripCode(code);
            if (!key.reference(spot)) throw new ResponseStatusException(BAD_REQUEST, "Invalid index reference");
            var rows = scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase(key.derivatives, key.name())
                    .stream().filter(key::option).toList();
            rows.forEach(row -> exchanges.put(row.getScripCode(), key.derivatives));
            return new Chain(Instant.now().plusSeconds(60), rows);
        });
        return current.rows();
    }

    private String exchange(int code) {
        var instrument = AppInstrument.of(code);
        return instrument.spot != 0 ? instrument.cash : exchanges.getOrDefault(code, EXCHANGE);
    }

    public void register(int code, String source) {
        for (var instrument : AppInstrument.values())
            if (instrument.spot != 0 && instrument.source.equals(source)) exchanges.put(code, instrument.derivatives);
    }

    record Price(double amount, boolean fresh) {}
    record Candle(String time, double open, double high, double low, double close) {}

    List<ScriptMasterEntity> chain() {
        return scripts.findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase(EXCHANGE, SYMBOL);
    }

    ScriptMasterEntity future(List<ScriptMasterEntity> chain, int code) {
        if (AppInstrument.of(code).spot != 0) {
            var row = scripts.findByScripCode(code);
            if (!AppInstrument.of(code).reference(row)) throw new ResponseStatusException(BAD_REQUEST, "Invalid index");
            return row;
        }
        return chain.stream().filter(AppNgMarket::isFuture)
                .filter(row -> row.getScripCode() == code).findFirst()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "Unknown Natural Gas futures contract"));
    }

    static Optional<LocalDate> optionExpiry(List<ScriptMasterEntity> chain, ScriptMasterEntity future, LocalDate today) {
        LocalDate futuresExpiry = NaturalGasContracts.expiry(future);
        long matchingFutures = chain.stream().filter(AppNgMarket::isFuture)
                .filter(row -> YearMonth.from(NaturalGasContracts.expiry(row)).equals(YearMonth.from(futuresExpiry))).count();
        if (matchingFutures != 1) return Optional.empty();
        List<LocalDate> expiries = chain.stream().filter(AppNgMarket::isOption)
                .map(NaturalGasContracts::expiry)
                .filter(date -> date.isAfter(today) && date.isBefore(futuresExpiry))
                .filter(date -> YearMonth.from(date).equals(YearMonth.from(futuresExpiry)))
                .distinct()
                .toList();
        return expiries.size() == 1 ? Optional.of(expiries.getFirst()) : Optional.empty();
    }

    ScriptMasterEntity option(List<ScriptMasterEntity> chain, int code) {
        return chain.stream().filter(AppNgMarket::isOption)
                .filter(row -> row.getScripCode() == code).findFirst()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "Unknown option contract"));
    }

    private static boolean isFuture(ScriptMasterEntity row) {
        return NaturalGasContracts.expiry(row) != null && row.getInstrumentType() != null
                && row.getInstrumentType().toUpperCase(Locale.ROOT).startsWith("F")
                && (row.getStrikePrice() == null || row.getStrikePrice() == 0)
                && !isOption(row);
    }

    private static boolean isOption(ScriptMasterEntity row) {
        return ("CE".equals(row.getOptionType()) || "PE".equals(row.getOptionType()))
                && NaturalGasContracts.expiry(row) != null;
    }

    void retainStream(String owner, int future, Set<Integer> previous, Set<Integer> next) {
        for (int code : previous) {
            if (next.contains(code)) continue;
            String name = owner + ":" + code;
            subscriptions.releaseFullFeed(name);
            if (code != future || AppInstrument.of(code).spot != 0) subscriptions.releaseLtpFeed(name);
        }
        for (int code : next) {
            if (previous.contains(code)) continue;
            String name = owner + ":" + code;
            if (AppInstrument.of(code).spot == 0) subscriptions.retainFullFeed(name, exchange(code) + code);
            if (code != future || AppInstrument.of(code).spot != 0) subscriptions.retainLtpFeed(name, exchange(code) + code);
        }
    }

    synchronized void watch(int code) {
        String owner = "app-ng:" + code;
        String key = exchange(code) + code;
        boolean ltp = subscriptions.retainLtpFeed(owner, key);
        boolean full = subscriptions.retainFullFeed(owner, key);
        if (ltp || full) watched.put(code, Instant.now());
        var currentBook = book(code);
        if (currentBook.isEmpty()) {
            readyBooks.remove(code);
            if (full) subscriptions.refreshFullFeed(owner, key);
        } else if (readyBooks.add(code)) {
            log.info("APP_NG_BOOK_READY | scripCode={} | observedAt={}", code, currentBook.get().getLastBookAt());
        }
    }

    synchronized void watchFuture(int code) {
        String owner = "app-ng:" + code;
        String key = exchange(code) + code;
        if (AppInstrument.of(code).spot != 0) {
            if (subscriptions.retainLtpFeed(owner, key)) watched.put(code, Instant.now());
            return;
        }
        if (subscriptions.retainFullFeed(owner, key)) {
            watched.put(code, Instant.now());
            Price current = price(code);
            if (current == null || !current.fresh()) subscriptions.refreshFullFeed(owner, key);
        }
    }

    @Scheduled(fixedDelay = 60_000)
    synchronized void releaseIdleFeeds() {
        Instant idle = Instant.now().minusSeconds(120);
        watched.entrySet().removeIf(feed -> {
            if (!feed.getValue().isBefore(idle)) return false;
            String owner = "app-ng:" + feed.getKey();
            subscriptions.releaseFullFeed(owner);
            subscriptions.releaseLtpFeed(owner);
            readyBooks.remove(feed.getKey());
            return true;
        });
    }

    /** The last traded price carried by the exact contract's Sharekhan stream. */
    public Optional<QuoteSnapshot> exactLtp(int code) {
        return quotes.getSharekhanSnapshot(code)
                .filter(quote -> positive(quote.getLastTradedPrice()))
                .filter(quote -> identity(code, quote.getLtpSource(), quote.getLtpProviderIdentity(), quote.getLtpExchange()))
                .filter(quote -> quote.getLastLtpAt() != null);
    }

    Price price(int code) {
        return exactLtp(code).map(quote -> new Price(quote.getLastTradedPrice(),
                fresh(quote.getLastLtpAt(), Instant.now()))).orElse(null);
    }

    Optional<QuoteSnapshot> book(int code) {
        Instant now = Instant.now();
        return quotes.getSharekhanSnapshot(code)
                .filter(quote -> identity(code, quote.getBookSource(), quote.getBookProviderIdentity(), quote.getBookExchange()))
                .filter(quote -> fresh(quote.getLastBookAt(), now) && quote.isCoherentBook())
                .filter(quote -> positive(quote.getBestBid()) && positive(quote.getBestAsk())
                        && quote.getBestBid() <= quote.getBestAsk());
    }

    private boolean identity(int code, String source, String id, String exchange) {
        return "SHAREKHAN_WS".equals(source) && ("scrip:" + code).equals(id) && (exchange == null || exchange(code).equalsIgnoreCase(exchange)
                || (EXCHANGE.equals(exchange(code)) && "MCX".equalsIgnoreCase(exchange)));
    }

    private boolean fresh(Instant observed, Instant now) {
        return observed != null && !observed.isAfter(now) && !observed.isBefore(now.minusSeconds(15));
    }

    static boolean positive(Double value) {
        return value != null && Double.isFinite(value) && value > 0;
    }

    record Contract(int id, String expiry, String optionExpiry) {}
    record Instrument(String symbol, String source, String exchange, List<Contract> contracts) {}

    List<Instrument> instruments() {
        var result = new ArrayList<Instrument>();
        var now = LocalDateTime.now(MARKET_ZONE);
        for (var instrument : AppInstrument.values()) {
            var contracts = new ArrayList<Contract>();
            if (instrument.spot == 0) {
                var rows = chain();
                rows.stream().filter(AppNgMarket::isFuture)
                        .filter(row -> NaturalGasContracts.expiry(row).isAfter(now.toLocalDate()))
                        .sorted(Comparator.comparing(row -> NaturalGasContracts.expiry(row)))
                        .forEach(row -> optionExpiry(rows, row, now.toLocalDate()).ifPresent(date ->
                                contracts.add(new Contract(row.getScripCode(), row.getExpiry(), date.toString()))));
            } else if (instrument.reference(scripts.findByScripCode(instrument.spot))) {
                for (var date : AppInstrument.expiries(indexChain(instrument.spot, false), now))
                    contracts.add(new Contract(instrument.spot, date.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/uuuu")), date.toString()));
            }
            result.add(new Instrument(instrument.name(), instrument.source, instrument.derivatives, contracts));
        }
        return result;
    }

    record BoardQuote(int id, Double price, Double previousClose, boolean fresh) {}

    List<BoardQuote> dashboard(Set<Integer> codes) {
        return codes.stream().map(id -> {
            if (AppInstrument.of(id).spot == 0) watchFuture(id);
            var price = price(id);
            var previous = charts.previous(id);
            return new BoardQuote(id, price == null ? null : price.amount(), previous, price != null && price.fresh());
        }).toList();
    }

    List<Candle> chart(int futureId, int minutes) {
        return chart(futureId, minutes, false);
    }

    List<Candle> chart(int futureId, int minutes, boolean live) {
        if (minutes != 5 && minutes != 15) throw new ResponseStatusException(BAD_REQUEST, "Use a 5m or 15m interval");
        Map<LocalDateTime, Candle> buckets = new LinkedHashMap<>();
        LocalDateTime now = LocalDateTime.now(MARKET_ZONE);
        boolean index = AppInstrument.of(futureId).spot != 0;
        var source = (index ? charts.index(futureId, now) : candles.candles(futureId, now)).stream();
        if (live && !index) source = java.util.stream.Stream.concat(source, candles.forming(futureId, now).stream());
        source
                .filter(candle -> candle.date() != null && candle.time() != null)
                .filter(candle -> positive(candle.open()) && positive(candle.high()) && positive(candle.low()) && positive(candle.close()))
                .sorted(Comparator.comparing(StrategyCandle::date).thenComparing(StrategyCandle::time))
                .forEach(candle -> {
                    LocalDateTime time = candle.date().atTime(candle.time().getHour(), candle.time().getMinute() / minutes * minutes);
                    buckets.merge(time, new Candle(time.toString(), candle.open(), candle.high(), candle.low(), candle.close()),
                            (first, last) -> new Candle(first.time(), first.open(), Math.max(first.high(), last.high()),
                                    Math.min(first.low(), last.low()), last.close()));
                });
        List<Candle> chart = new ArrayList<>(buckets.values());
        return chart.subList(Math.max(0, chart.size() - 80), chart.size());
    }
}
