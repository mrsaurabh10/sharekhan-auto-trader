package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.*;
import java.util.*;
import org.com.sharekhan.cache.QuoteCacheService;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.com.sharekhan.repository.ScriptMasterRepository;
import org.com.sharekhan.ws.WebSocketSubscriptionService;
import org.junit.jupiter.api.*;

class CoveredCallQuotesTest {
  static class MutableClock extends Clock {
    Instant at = Instant.parse("2026-12-02T06:00:00Z");

    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    public Clock withZone(ZoneId zone) {
      return Clock.fixed(at, zone);
    }

    public Instant instant() {
      return at;
    }
  }

  ScriptMasterRepository scripts = mock(ScriptMasterRepository.class);
  QuoteCacheService cache = mock(QuoteCacheService.class);
  WebSocketSubscriptionService feeds = mock(WebSocketSubscriptionService.class);
  org.com.sharekhan.service.ShoonyaQuoteService shoonya =
      mock(org.com.sharekhan.service.ShoonyaQuoteService.class);
  MutableClock clock = new MutableClock();
  CoveredCallQuotes service = new CoveredCallQuotes(scripts, cache, feeds, shoonya, clock);
  ScriptMasterEntity call;

  @BeforeEach
  void setup() {
    var stock =
        ScriptMasterEntity.builder()
            .scripCode(11)
            .exchange("NC")
            .tradingSymbol("POLICYBZR")
            .strikePrice(0d)
            .build();
    call =
        ScriptMasterEntity.builder()
            .scripCode(22)
            .exchange("NF")
            .tradingSymbol("POLICYBZR")
            .optionType("CE")
            .instrumentType("OS")
            .expiry("29/12/2026")
            .strikePrice(1180d)
            .lotSize(350)
            .build();
    when(scripts.findById(11)).thenReturn(Optional.of(stock));
    when(scripts.findById(22)).thenReturn(Optional.of(call));
    when(feeds.retainFullFeed(anyString(), anyString())).thenReturn(true);
    when(cache.getSharekhanSnapshot(11))
        .thenReturn(Optional.of(quote(11, "NC", 1166.4, 1166.1, 1166.5, 1000, clock.at, clock.at)));
    when(cache.getSharekhanSnapshot(22))
        .thenReturn(Optional.of(quote(22, "NF", 58, 57.1, 57.5, 700, clock.at, clock.at)));
  }

  QuoteCacheService.QuoteSnapshot quote(
      int code,
      String exchange,
      double ltp,
      Double bid,
      Double ask,
      double qty,
      Instant ltpAt,
      Instant bookAt) {
    return QuoteCacheService.QuoteSnapshot.builder()
        .scripCode(code)
        .ltpSource("SHAREKHAN_WS")
        .ltpExchange(exchange)
        .ltpProviderIdentity("scrip:" + code)
        .lastTradedPrice(ltp)
        .lastLtpAt(ltpAt)
        .bookSource("SHAREKHAN_WS")
        .bookExchange(exchange)
        .bookProviderIdentity("scrip:" + code)
        .coherentBook(true)
        .bestBid(bid)
        .bestAsk(ask)
        .bidQuantity(qty)
        .askQuantity(qty)
        .lastBookAt(bookAt)
        .build();
  }

  @Test
  void actualLtpAndBidPremiumAreDifferentAndUseExactLotSize() {
    var r = service.read(11, 22, 2);
    assertThat(r.stock().ltp()).isEqualTo(1166.4);
    assertThat(r.call().ltp()).isEqualTo(58);
    assertThat(r.lotSize()).isEqualTo(350);
    assertThat(r.units()).isEqualTo(700);
    assertThat(r.premiumAtLtpPerLot()).isEqualByComparingTo("20300");
    assertThat(r.premiumAtBidPerLot()).isEqualByComparingTo("19985");
    assertThat(r.premiumAtBidTotal()).isEqualByComparingTo("39970");
    assertThat(r.sufficientBidDepth()).isTrue();
    verify(feeds).retainFullFeed("COVERED_CALL_QUOTES:NC11", "NC11");
    verify(feeds).retainFullFeed("COVERED_CALL_QUOTES:NF22", "NF22");
  }

  @Test
  void ltpIsAvailableWithoutBookOrDepth() {
    when(cache.getSharekhanSnapshot(22))
        .thenReturn(Optional.of(quote(22, "NF", 58, null, null, 0, clock.at, clock.at)));
    var r = service.read(11, 22, 1);
    assertThat(r.call().ltpFresh()).isTrue();
    assertThat(r.premiumAtLtpPerLot()).isEqualByComparingTo("20300");
    assertThat(r.call().bookFresh()).isFalse();
    assertThat(r.premiumAtBidPerLot()).isNull();
    assertThat(r.sufficientBidDepth()).isFalse();
  }

  @Test
  void newBookNeverRefreshesStaleLtp() {
    when(cache.getSharekhanSnapshot(22))
        .thenReturn(
            Optional.of(quote(22, "NF", 58, 57.1, 57.5, 350, clock.at.minusSeconds(20), clock.at)));
    var r = service.read(11, 22, 1);
    assertThat(r.call().ltp()).isEqualTo(58);
    assertThat(r.call().ltpFresh()).isFalse();
    assertThat(r.premiumAtLtpPerLot()).isNull();
    assertThat(r.call().bookFresh()).isTrue();
    assertThat(r.premiumAtBidPerLot()).isEqualByComparingTo("19985");
  }

  @Test
  void unknownIdentityIsNeverDisplayed() {
    when(cache.getSharekhanSnapshot(22))
        .thenReturn(
            Optional.of(
                QuoteCacheService.QuoteSnapshot.builder()
                    .scripCode(22)
                    .lastTradedPrice(999d)
                    .ltpSource("SHAREKHAN_WS")
                    .ltpExchange("NF")
                    .ltpProviderIdentity("scrip:99")
                    .lastLtpAt(clock.at)
                    .build()));
    assertThat(service.read(11, 22, 1).call().ltp()).isNull();
  }

  @Test
  void staleOrFutureBooksDoNotPublishCollectiblePremium() {
    for (var at : List.of(clock.at.minusSeconds(6), clock.at.plusSeconds(1))) {
      when(cache.getSharekhanSnapshot(22))
          .thenReturn(Optional.of(quote(22, "NF", 58, 57.1, 57.5, 700, at, at)));
      var r = service.read(11, 22, 1);
      assertThat(r.call().ltpFresh()).isFalse();
      assertThat(r.call().bookFresh()).isFalse();
      assertThat(r.premiumAtBidTotal()).isNull();
    }
  }

  @Test
  void quantityShortfallIsVisibleWithoutHidingPrices() {
    var r = service.read(11, 22, 3);
    assertThat(r.call().ltp()).isEqualTo(58);
    assertThat(r.premiumAtBidTotal()).isEqualByComparingTo("59955");
    assertThat(r.sufficientBidDepth()).isFalse();
  }

  @Test
  void stockQuotesDoNotRequireAnAccountOrAnOption() {
    var r = service.read(11, null, 1);
    assertThat(r.stock().ltpFresh()).isTrue();
    assertThat(r.call()).isNull();
    assertThat(r.lotSize()).isNull();
    verify(feeds, never()).retainFullFeed("COVERED_CALL_QUOTES:NF22", "NF22");
  }

  @Test
  void idlePageOwnersExpireWithoutReleasingOtherConsumers() {
    service.read(11, 22, 1);
    clock.at = clock.at.plusSeconds(21);
    service.expire();
    verify(feeds).releaseFullFeed("COVERED_CALL_QUOTES:NC11");
    verify(feeds).releaseFullFeed("COVERED_CALL_QUOTES:NF22");
    verify(feeds, never()).unsubscribeFromScripDepth(anyString());
  }

  @Test
  void invalidContractsOrLotsNeverSubscribe() {
    call.setTradingSymbol("OTHER");
    assertThatThrownBy(() -> service.read(11, 22, 1)).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> service.read(11, 22, 0)).isInstanceOf(RuntimeException.class);
    verifyNoInteractions(feeds, cache);
  }

  @Test
  void freshSnapshotsDoNotFetchFallback() {
    service.read(11, 22, 1);
    verifyNoInteractions(shoonya);
  }

  @Test
  void quietWebsocketUsesVerifiedCurrentSnapshotWithoutInventingLtp() {
    when(cache.getSharekhanSnapshot(22))
        .thenReturn(
            Optional.of(
                quote(
                    22,
                    "NF",
                    58,
                    57.1,
                    57.5,
                    350,
                    clock.at.minusSeconds(20),
                    clock.at.minusSeconds(20))));
    var q =
        new org.com.sharekhan.service.ShoonyaQuoteService.LiveQuote(
            "POLICYBZR29DEC26C1180",
            "T22",
            "POLICYBZR29DEC26C1180",
            "T22",
            59d,
            58.5,
            59.5,
            350d,
            700d);
    when(shoonya.getExactQuote(call))
        .thenReturn(
            Optional.of(
                new org.com.sharekhan.service.ShoonyaQuoteService.ExactQuote(
                    q, "NFO", clock.at, clock.at.minusSeconds(60), clock.at)));
    var r = service.read(11, 22, 1);
    assertThat(r.call().ltp()).isEqualTo(59);
    assertThat(r.call().bid()).isEqualTo(58.5);
    assertThat(r.premiumAtLtpPerLot()).isEqualByComparingTo("20650");
    assertThat(r.premiumAtBidPerLot()).isEqualByComparingTo("20475");
    service.read(11, 22, 1);
    verify(shoonya, times(1)).getExactQuote(call);
  }

  @Test
  void staleWrongIdentityOrWrongExchangeFallbackCannotRefreshPrices() {
    when(cache.getSharekhanSnapshot(22)).thenReturn(Optional.empty());
    var q =
        new org.com.sharekhan.service.ShoonyaQuoteService.LiveQuote(
            "EXPECTED", "T22", "WRONG", "T99", 59d, 58.5, 59.5);
    when(shoonya.getExactQuote(call))
        .thenReturn(
            Optional.of(
                new org.com.sharekhan.service.ShoonyaQuoteService.ExactQuote(
                    q, "NFO", clock.at, clock.at, clock.at)));
    assertThat(service.read(11, 22, 1).call().ltp()).isNull();
    clock.at = clock.at.plusSeconds(3);
    q =
        new org.com.sharekhan.service.ShoonyaQuoteService.LiveQuote(
            "EXPECTED", "T22", "EXPECTED", "T22", 59d, 58.5, 59.5);
    when(shoonya.getExactQuote(call))
        .thenReturn(
            Optional.of(
                new org.com.sharekhan.service.ShoonyaQuoteService.ExactQuote(
                    q, "NFO", clock.at, clock.at, clock.at.minusSeconds(20))));
    assertThat(service.read(11, 22, 1).call().ltpFresh()).isFalse();
    clock.at = clock.at.plusSeconds(3);
    when(shoonya.getExactQuote(call))
        .thenReturn(
            Optional.of(
                new org.com.sharekhan.service.ShoonyaQuoteService.ExactQuote(
                    q, "NSE", clock.at, clock.at, clock.at)));
    var retained = service.read(11, 22, 1).call();
    assertThat(retained.ltp()).isEqualTo(59);
    assertThat(retained.ltpFresh()).isFalse();
    assertThat(retained.ltpAt()).isEqualTo(clock.at.minusSeconds(23));
  }

  @Test
  void cachedFallbackAgesOutWithoutTimestampRewriting() {
    when(cache.getSharekhanSnapshot(22)).thenReturn(Optional.empty());
    var q =
        new org.com.sharekhan.service.ShoonyaQuoteService.LiveQuote(
            "EXPECTED", "T22", "EXPECTED", "T22", 59d, 58.5, 59.5);
    var at = clock.at.minusSeconds(4);
    when(shoonya.getExactQuote(call))
        .thenReturn(
            Optional.of(
                new org.com.sharekhan.service.ShoonyaQuoteService.ExactQuote(
                    q, "NFO", clock.at, at, at)));
    assertThat(service.read(11, 22, 1).call().ltpFresh()).isTrue();
    clock.at = clock.at.plusMillis(1500);
    assertThat(service.read(11, 22, 1).premiumAtBidPerLot()).isNull();
    verify(shoonya, times(1)).getExactQuote(call);
  }

  @Test
  void slowFallbackCannotLeaveTheEarlierStockSnapshotMarkedFresh() {
    when(cache.getSharekhanSnapshot(22)).thenReturn(Optional.empty());
    when(shoonya.getExactQuote(call))
        .thenAnswer(
            i -> {
              clock.at = clock.at.plusSeconds(10);
              var q =
                  new org.com.sharekhan.service.ShoonyaQuoteService.LiveQuote(
                      "EXPECTED", "T22", "EXPECTED", "T22", 59d, 58.5, 59.5);
              return Optional.of(
                  new org.com.sharekhan.service.ShoonyaQuoteService.ExactQuote(
                      q, "NFO", clock.at, clock.at, clock.at));
            });
    var result = service.read(11, 22, 1);
    assertThat(result.stock().ltpFresh()).isFalse();
    assertThat(result.call().ltpFresh()).isTrue();
    assertThat(result.checkedAt()).isEqualTo(clock.at);
  }

  @Test
  void afterMarketColdCacheShowsDatedExactLtpButNeverCollectiblePremium() {
    clock.at = Instant.parse("2026-12-02T17:00:00Z");
    when(cache.getSharekhanSnapshot(anyInt())).thenReturn(Optional.empty());
    var close = Instant.parse("2026-12-02T10:00:00Z");
    for (int code : List.of(11, 22)) {
      var script = scripts.findById(code).orElseThrow();
      var q =
          new org.com.sharekhan.service.ShoonyaQuoteService.LiveQuote(
              "EXACT" + code,
              "T" + code,
              "EXACT" + code,
              "T" + code,
              code == 11 ? 1180d : 63.55,
              60d,
              64d);
      when(shoonya.getExactQuote(script))
          .thenReturn(
              Optional.of(
                  new org.com.sharekhan.service.ShoonyaQuoteService.ExactQuote(
                      q, code == 11 ? "NSE" : "NFO", clock.at, close, close)));
    }
    var r = service.read(11, 22, 1);
    assertThat(r.stock().ltp()).isEqualTo(1180);
    assertThat(r.call().ltp()).isEqualTo(63.55);
    assertThat(r.call().ltpAt()).isEqualTo(close);
    assertThat(r.stockMarketClosed()).isTrue();
    assertThat(r.callMarketClosed()).isTrue();
    assertThat(r.stock().ltpFresh()).isFalse();
    assertThat(r.call().ltpFresh()).isFalse();
    assertThat(r.call().bookFresh()).isFalse();
    assertThat(r.premiumAtBidTotal()).isNull();
    assertThat(r.sufficientBidDepth()).isFalse();
    clock.at = clock.at.plusSeconds(10);
    assertThat(service.read(11, 22, 1).call().ltpAt()).isEqualTo(close);
    verify(shoonya, times(1)).getExactQuote(call);
    clock.at = clock.at.plusSeconds(21);
    when(shoonya.getExactQuote(call)).thenReturn(Optional.empty());
    assertThat(service.read(11, 22, 1).call().ltp()).isEqualTo(63.55);
    assertThat(service.read(11, 22, 1).call().ltpFresh()).isFalse();
  }

  @Test
  void freshRestResponseAfterCloseDoesNotLabelOldPriceLive() {
    clock.at = Instant.parse("2026-12-02T17:00:00Z");
    when(cache.getSharekhanSnapshot(22)).thenReturn(Optional.empty());
    var last = clock.at.minusSeconds(7200);
    var q =
        new org.com.sharekhan.service.ShoonyaQuoteService.LiveQuote(
            "EXACT", "T22", "EXACT", "T22", 63.55, 60d, 64d);
    when(shoonya.getExactQuote(call))
        .thenReturn(
            Optional.of(
                new org.com.sharekhan.service.ShoonyaQuoteService.ExactQuote(
                    q, "NFO", clock.at, last, clock.at)));
    var r = service.read(11, 22, 1);
    assertThat(r.call().ltp()).isEqualTo(63.55);
    assertThat(r.call().ltpAt()).isEqualTo(last);
    assertThat(r.call().ltpFresh()).isFalse();
    assertThat(r.premiumAtBidTotal()).isNull();
  }

  @Test
  void staleRestLtpCanBeDisplayedDuringMarketButCannotBecomeExecutable() {
    when(cache.getSharekhanSnapshot(22)).thenReturn(Optional.empty());
    var at = clock.at.minusSeconds(30);
    var q =
        new org.com.sharekhan.service.ShoonyaQuoteService.LiveQuote(
            "EXACT", "T22", "EXACT", "T22", 63.55, 60d, 64d);
    when(shoonya.getExactQuote(call))
        .thenReturn(
            Optional.of(
                new org.com.sharekhan.service.ShoonyaQuoteService.ExactQuote(
                    q, "NFO", clock.at, at, at)));
    var r = service.read(11, 22, 1);
    assertThat(r.call().ltp()).isEqualTo(63.55);
    assertThat(r.call().ltpFresh()).isFalse();
    assertThat(r.callMarketClosed()).isFalse();
    assertThat(r.premiumAtBidTotal()).isNull();
    clock.at = clock.at.plusSeconds(3);
    when(shoonya.getExactQuote(call))
        .thenReturn(
            Optional.of(
                new org.com.sharekhan.service.ShoonyaQuoteService.ExactQuote(
                    q, "NFO", clock.at, clock.at, clock.at.plusSeconds(1))));
    assertThat(service.read(11, 22, 1).call().ltpAt()).isEqualTo(at);
  }

  @Test
  void coldRestartRestoresPersistedLtpAsReferenceOnlyWhenQuoteSessionIsUnavailable() {
    when(cache.getSharekhanSnapshot(anyInt())).thenReturn(Optional.empty());
    var store = mock(CoveredCallQuoteStore.class);
    var stored = new CoveredCallLastQuote();
    stored.setLtp(63.55);
    stored.setLtpAt(clock.at.minusSeconds(1));
    when(store.read(call)).thenReturn(Optional.of(stored));
    var restarted = new CoveredCallQuotes(scripts, cache, feeds, shoonya, clock);
    restarted.setQuoteStore(store);
    var r = restarted.read(11, 22, 1);
    assertThat(r.call().ltp()).isEqualTo(63.55);
    assertThat(r.call().ltpAt()).isEqualTo(stored.getLtpAt());
    assertThat(r.call().ltpFresh()).isFalse();
    assertThat(r.call().bookFresh()).isFalse();
    assertThat(r.premiumAtBidTotal()).isNull();
    verify(store, never()).remember(any(), anyDouble(), any());
  }
}
