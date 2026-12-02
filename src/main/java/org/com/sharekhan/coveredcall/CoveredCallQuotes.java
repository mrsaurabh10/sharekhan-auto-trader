package org.com.sharekhan.coveredcall;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.ws.WebSocketSubscriptionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Bounded page-owned feeds. Observations never submit orders or authenticate an account. */
@Service
public class CoveredCallQuotes {
  private final ScriptMasterRepository scripts;
  private final QuoteCacheService cache;
  private final WebSocketSubscriptionService feeds;
  private final Clock clock;
  private CoveredCallQuoteStore quoteStore;

  @Autowired
  void setQuoteStore(CoveredCallQuoteStore quoteStore) {
    this.quoteStore = quoteStore;
  }

  private final org.com.sharekhan.service.ShoonyaQuoteService shoonya;

  private record Key(
      Integer code,
      String exchange,
      String symbol,
      String expiry,
      String side,
      Double strike,
      Integer lotSize) {}

  private record Attempt(Instant at, Price price) {}

  private final Map<Key, Attempt> fallback = new HashMap<>();
  private final Map<String, Instant> leases = new HashMap<>();

  @Autowired
  public CoveredCallQuotes(
      ScriptMasterRepository scripts,
      QuoteCacheService cache,
      WebSocketSubscriptionService feeds,
      org.com.sharekhan.service.ShoonyaQuoteService shoonya) {
    this(scripts, cache, feeds, shoonya, Clock.systemUTC());
  }

  CoveredCallQuotes(
      ScriptMasterRepository scripts,
      QuoteCacheService cache,
      WebSocketSubscriptionService feeds,
      org.com.sharekhan.service.ShoonyaQuoteService shoonya,
      Clock clock) {
    this.scripts = scripts;
    this.cache = cache;
    this.feeds = feeds;
    this.clock = clock;
    this.shoonya = shoonya;
  }

  public record Price(
      Integer scripCode,
      Double ltp,
      Instant ltpAt,
      boolean ltpFresh,
      Double bid,
      Double ask,
      Double bidQuantity,
      Double askQuantity,
      Instant bookAt,
      boolean bookFresh) {}

  public record Market(
      Price stock,
      Price call,
      Integer lotSize,
      Long units,
      BigDecimal premiumAtLtpPerLot,
      BigDecimal premiumAtBidPerLot,
      BigDecimal premiumAtBidTotal,
      boolean sufficientBidDepth,
      Instant checkedAt,
      boolean stockMarketClosed,
      boolean callMarketClosed) {}

  public synchronized Market read(int stockCode, Integer callCode, int lots) {
    if (lots < 1 || lots > 1000) throw bad("Choose between 1 and 1000 lots");
    var stock = scripts.findById(stockCode).orElseThrow(() -> bad("Choose a stock"));
    if (!"NC".equals(stock.getExchange())
        || (stock.getExpiry() != null && !stock.getExpiry().isBlank())
        || (stock.getStrikePrice() != null && stock.getStrikePrice() != 0))
      throw bad("Choose an NSE cash stock");
    ScriptMasterEntity call = null;
    if (callCode != null) {
      call = scripts.findById(callCode).orElseThrow(() -> bad("Choose an exact stock call"));
      if (!"NF".equals(call.getExchange())
          || !"OS".equals(call.getInstrumentType())
          || !"CE".equals(call.getOptionType())
          || !stock.getTradingSymbol().equals(call.getTradingSymbol())
          || call.getLotSize() == null
          || call.getLotSize() < 1
          || call.getStrikePrice() == null
          || !positive(call.getStrikePrice())
          || !unexpired(call.getExpiry())) throw bad("Choose an unexpired call for this stock");
    }
    expire();
    watch(stock);
    if (call != null) watch(call);
    var now = clock.instant();
    var stockPrice = price(stock, now);
    var callPrice = call == null ? null : price(call, now);
    now = clock.instant();
    stockPrice = observed(remember(stock, stockPrice, now), now, quoteSessionOpen(stock, now));
    if (callPrice != null)
      callPrice = observed(remember(call, callPrice, now), now, quoteSessionOpen(call, now));
    Integer size = call == null ? null : call.getLotSize();
    Long units = size == null ? null : CoveredCallRules.units(lots, size);
    return new Market(
        stockPrice,
        callPrice,
        size,
        units,
        callPrice != null && callPrice.ltpFresh() ? multiply(callPrice.ltp(), size) : null,
        callPrice != null && callPrice.bookFresh() ? multiply(callPrice.bid(), size) : null,
        callPrice != null && callPrice.bookFresh() ? multiply(callPrice.bid(), units) : null,
        callPrice != null
            && callPrice.bookFresh()
            && callPrice.bidQuantity() != null
            && callPrice.bidQuantity() >= units,
        now,
        !quoteSessionOpen(stock, now),
        call != null && !quoteSessionOpen(call, now));
  }

  private Price remember(ScriptMasterEntity script, Price current, Instant now) {
    if (quoteStore == null) return current;
    try {
      if (positive(current.ltp()) && validObservation(current.ltpAt(), now))
        quoteStore.remember(script, current.ltp(), current.ltpAt());
      var stored = quoteStore.read(script).orElse(null);
      if (stored != null
          && positive(stored.getLtp())
          && validObservation(stored.getLtpAt(), now)
          && (!positive(current.ltp())
              || current.ltpAt() == null
              || stored.getLtpAt().isAfter(current.ltpAt())))
        return new Price(
            script.getScripCode(),
            stored.getLtp(),
            stored.getLtpAt(),
            false,
            current.bid(),
            current.ask(),
            current.bidQuantity(),
            current.askQuantity(),
            current.bookAt(),
            current.bookFresh());
    } catch (RuntimeException unavailable) {
      // A cache write conflict or unavailable store must not break a valid provider quote.
    }
    return current;
  }

  private void watch(ScriptMasterEntity script) {
    String owner = "COVERED_CALL_QUOTES:" + script.getExchange() + script.getScripCode();
    if (leases.size() >= 256 && !leases.containsKey(owner)) return;
    if (feeds.retainFullFeed(owner, script.getExchange() + script.getScripCode())) {
      leases.put(owner, clock.instant().plusSeconds(20));
      var q = cache.getSharekhanSnapshot(script.getScripCode()).orElse(null);
      if (q == null
          || !recent(q.getLastLtpAt(), clock.instant())
          || !recent(q.getLastBookAt(), clock.instant()))
        feeds.refreshFullFeed(owner, script.getExchange() + script.getScripCode());
    }
  }

  private Price price(ScriptMasterEntity s, Instant now) {
    var primary = websocketPrice(s, now);
    if (primary.ltpFresh() && primary.bookFresh()) return primary;
    var other = fallback(s, now);
    if (other == null) return primary;
    Price ltp = primary.ltpFresh() ? primary : other.ltpFresh() ? other : latestLtp(primary, other);
    Price book = primary.bookFresh() ? primary : other.bookFresh() ? other : primary;
    return new Price(
        s.getScripCode(),
        ltp.ltp(),
        ltp.ltpAt(),
        ltp.ltpFresh(),
        book.bid(),
        book.ask(),
        book.bidQuantity(),
        book.askQuantity(),
        book.bookAt(),
        book.bookFresh());
  }

  private Price fallback(ScriptMasterEntity s, Instant now) {
    var key =
        new Key(
            s.getScripCode(),
            s.getExchange(),
            s.getTradingSymbol(),
            s.getExpiry(),
            s.getOptionType(),
            s.getStrikePrice(),
            s.getLotSize());
    var previous = fallback.get(key);
    int retrySeconds = quoteSessionOpen(s, now) ? 2 : 30;
    if (previous != null
        && !previous.at().isAfter(now)
        && previous.at().plusSeconds(retrySeconds).isAfter(now)) return previous.price();
    if (fallback.size() >= 256 && !fallback.containsKey(key)) return null;
    fallback.put(key, new Attempt(now, previous == null ? null : previous.price()));
    try {
      var exact = shoonya.getExactQuote(s).orElse(null);
      now = clock.instant();
      String expected = "NC".equals(s.getExchange()) ? "NSE" : "NFO";
      if (exact == null
          || !expected.equals(exact.exchange())
          || exact.quote() == null
          || !exact.quote().hasConfirmedIdentity()
          || !validObservation(exact.providerSnapshotAt(), now)
          || !recent(exact.receivedAt(), now)
          || (exact.providerUpdatedAt() != null && exact.providerUpdatedAt().isAfter(now)))
        return previous == null ? null : previous.price();
      var q = exact.quote();
      boolean live = quoteSessionOpen(s, now) && recent(exact.providerSnapshotAt(), now);
      boolean book = positive(q.bestBid()) && positive(q.bestAsk()) && q.bestBid() <= q.bestAsk();
      // Outside the quote session, show the provider's dated last change when available.
      // A REST response time must never make an old closing price executable.
      Instant ltpAt =
          !quoteSessionOpen(s, now) && exact.providerUpdatedAt() != null
              ? exact.providerUpdatedAt()
              : exact.providerSnapshotAt();
      var price =
          new Price(
              s.getScripCode(),
              positive(q.lastPrice()) ? q.lastPrice() : null,
              ltpAt,
              positive(q.lastPrice()) && live,
              book ? q.bestBid() : null,
              book ? q.bestAsk() : null,
              book ? quantity(q.bidQuantity()) : null,
              book ? quantity(q.askQuantity()) : null,
              exact.providerSnapshotAt(),
              book && live);
      fallback.put(key, new Attempt(clock.instant(), price));
      return price;
    } catch (RuntimeException unavailable) {
      return previous == null ? null : previous.price();
    }
  }

  private Price websocketPrice(ScriptMasterEntity s, Instant now) {
    var q = cache.getSharekhanSnapshot(s.getScripCode()).orElse(null);
    if (q == null || !Objects.equals(q.getScripCode(), s.getScripCode()))
      return new Price(s.getScripCode(), null, null, false, null, null, null, null, null, false);
    String identity = "scrip:" + s.getScripCode();
    boolean ltpIdentity =
        "SHAREKHAN_WS".equals(q.getLtpSource())
            && s.getExchange().equals(q.getLtpExchange())
            && identity.equals(q.getLtpProviderIdentity());
    boolean bookIdentity =
        "SHAREKHAN_WS".equals(q.getBookSource())
            && s.getExchange().equals(q.getBookExchange())
            && identity.equals(q.getBookProviderIdentity());
    Double ltp =
        ltpIdentity && validObservation(q.getLastLtpAt(), now) && positive(q.getLastTradedPrice())
            ? q.getLastTradedPrice()
            : null;
    boolean book =
        bookIdentity
            && q.isCoherentBook()
            && positive(q.getBestBid())
            && positive(q.getBestAsk())
            && q.getBestBid() <= q.getBestAsk();
    return new Price(
        s.getScripCode(),
        ltp,
        ltpIdentity ? q.getLastLtpAt() : null,
        ltp != null && recent(q.getLastLtpAt(), now),
        book ? q.getBestBid() : null,
        book ? q.getBestAsk() : null,
        book ? quantity(q.getBidQuantity()) : null,
        book ? quantity(q.getAskQuantity()) : null,
        book ? q.getLastBookAt() : null,
        book && recent(q.getLastBookAt(), now));
  }

  private static Price observed(Price p, Instant now, boolean sessionOpen) {
    return new Price(
        p.scripCode(),
        p.ltp(),
        p.ltpAt(),
        sessionOpen && p.ltpFresh() && recent(p.ltpAt(), now),
        p.bid(),
        p.ask(),
        p.bidQuantity(),
        p.askQuantity(),
        p.bookAt(),
        sessionOpen && p.bookFresh() && recent(p.bookAt(), now));
  }

  private static Price latestLtp(Price a, Price b) {
    if (!positive(a.ltp()) || a.ltpAt() == null) return b;
    if (!positive(b.ltp()) || b.ltpAt() == null) return a;
    return b.ltpAt().isAfter(a.ltpAt()) ? b : a;
  }

  private static boolean validObservation(Instant at, Instant now) {
    return at != null && at.isAfter(Instant.EPOCH) && !at.isAfter(now);
  }

  // Display policy only; order placement keeps its own broker/session validation.
  private static boolean quoteSessionOpen(ScriptMasterEntity s, Instant at) {
    var local = at.atZone(ZoneId.of("Asia/Kolkata"));
    return local.getDayOfWeek() != DayOfWeek.SATURDAY
        && local.getDayOfWeek() != DayOfWeek.SUNDAY
        && !local.toLocalTime().isBefore(LocalTime.of(9, 15))
        && local
            .toLocalTime()
            .isBefore("NC".equals(s.getExchange()) ? LocalTime.of(16, 0) : LocalTime.of(15, 40));
  }

  private static Double quantity(Double value) {
    return value != null && Double.isFinite(value) && value >= 0 ? value : null;
  }

  private static BigDecimal multiply(double price, long quantity) {
    return BigDecimal.valueOf(price).multiply(BigDecimal.valueOf(quantity));
  }

  private static boolean positive(Double value) {
    return value != null && Double.isFinite(value) && value > 0;
  }

  private static boolean recent(Instant at, Instant now) {
    return at != null && !at.isAfter(now) && !at.isBefore(now.minusSeconds(5));
  }

  private boolean unexpired(String value) {
    try {
      return !LocalDate.parse(
              value,
              java.time.format.DateTimeFormatter.ofPattern("dd/MM/uuuu")
                  .withResolverStyle(java.time.format.ResolverStyle.STRICT))
          .isBefore(LocalDate.now(clock.withZone(ZoneId.of("Asia/Kolkata"))));
    } catch (RuntimeException ex) {
      return false;
    }
  }

  @Scheduled(fixedDelay = 5000)
  public synchronized void expire() {
    var now = clock.instant();
    fallback.entrySet().removeIf(e -> !e.getValue().at().plusSeconds(60).isAfter(now));
    for (var i = leases.entrySet().iterator(); i.hasNext(); ) {
      var e = i.next();
      if (!e.getValue().isAfter(now)) {
        feeds.releaseFullFeed(e.getKey());
        i.remove();
      }
    }
  }

  @PreDestroy
  public synchronized void close() {
    for (String owner : leases.keySet()) feeds.releaseFullFeed(owner);
    leases.clear();
    fallback.clear();
  }

  private static ResponseStatusException bad(String message) {
    return new ResponseStatusException(BAD_REQUEST, message);
  }
}
