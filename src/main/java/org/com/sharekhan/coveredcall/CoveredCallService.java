package org.com.sharekhan.coveredcall;

import static org.springframework.http.HttpStatus.*;

import java.time.*;
import java.time.format.*;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.com.sharekhan.dto.TriggerRequest;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.onboarding.UserTradingAccess;
import org.com.sharekhan.repository.*;
import org.com.sharekhan.service.*;
import org.com.sharekhan.strategy.batman.BatmanBooks;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class CoveredCallService {
  private final BrokerCredentialsRepository brokers;
  private final ScriptMasterRepository scripts;
  private final CoveredCallRepository positions;
  private final TriggerTradeRequestRepository requests;
  private final TriggeredTradeSetupRepository trades;
  private final CoveredCallHoldings holdings;
  private final CoveredCallExposure exposure;
  private final CurrentUserService current;
  private final UserTradingAccess access;
  private final TradeExecutionService execution;
  private final BatmanBooks books;
  private final TransactionTemplate transactions;
  private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

  public record Order(
      Long brokerId,
      Integer stockCode,
      Integer callCode,
      Integer lots,
      Integer shares,
      Double limitPrice,
      String submissionKey) {}

  public BrokerCredentialsEntity account(Long id) {
    var b =
        brokers
            .findById(id)
            .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Broker account not found"));
    if (!current.isAdmin() && !Objects.equals(current.requireAppUserId(), b.getAppUserId()))
      throw new org.springframework.security.access.AccessDeniedException(
          "Choose your own broker account");
    if (b.getAppUserId() == null)
      throw new ResponseStatusException(BAD_REQUEST, "Account must have an owner");
    return b;
  }

  public List<Map<String, Object>> accounts() {
    var all =
        current.isAdmin() ? brokers.findAll() : brokers.findByAppUserId(current.requireAppUserId());
    return all.stream()
        .map(
            b ->
                Map.<String, Object>of(
                    "id",
                    b.getId(),
                    "name",
                    b.getBrokerName() + " · Account " + b.getId(),
                    "holdingsSupported",
                    "SHAREKHAN".equalsIgnoreCase(b.getBrokerName()),
                    "ready",
                    Boolean.TRUE.equals(b.getActive())
                        && Boolean.TRUE.equals(b.getTradingEnabled())
                        && access.connected(b.getId())))
        .toList();
  }

  public List<ScriptMasterEntity> stocks() {
    return scripts.findByExchangeIgnoreCase("NC").stream()
        .filter(s -> s.getExpiry() == null || s.getExpiry().isBlank())
        .filter(s -> s.getStrikePrice() == null || s.getStrikePrice() == 0)
        .sorted(Comparator.comparing(ScriptMasterEntity::getTradingSymbol))
        .toList();
  }

  private ScriptMasterEntity stock(Integer code) {
    var s = scripts.findById(code == null ? -1 : code).orElseThrow(() -> bad("Choose a stock"));
    if (!"NC".equals(s.getExchange())
        || (s.getExpiry() != null && !s.getExpiry().isBlank())
        || (s.getStrikePrice() != null && s.getStrikePrice() != 0))
      throw bad("Choose an NSE cash stock");
    return s;
  }

  public List<ScriptMasterEntity> calls(Integer code) {
    var s = stock(code);
    return scripts
        .findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase("NF", s.getTradingSymbol())
        .stream()
        .filter(
            c ->
                "CE".equals(c.getOptionType())
                    && "OS".equals(c.getInstrumentType())
                    && c.getLotSize() != null
                    && c.getLotSize() > 0
                    && c.getStrikePrice() != null
                    && c.getStrikePrice() > 0)
        .filter(c -> validExpiry(c.getExpiry()))
        .sorted(
            Comparator.comparing((ScriptMasterEntity c) -> date(c.getExpiry()))
                .thenComparing(ScriptMasterEntity::getStrikePrice))
        .toList();
  }

  private ScriptMasterEntity call(Integer code, Integer stock) {
    return calls(stock).stream()
        .filter(c -> c.getScripCode().equals(code))
        .findFirst()
        .orElseThrow(() -> bad("Choose an unexpired call for this stock"));
  }

  private static LocalDate date(String value) {
    return LocalDate.parse(
        value, DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT));
  }

  private static boolean validExpiry(String v) {
    try {
      return !date(v).isBefore(LocalDate.now(IST));
    } catch (Exception ex) {
      return false;
    }
  }

  /** Read broker executions independently of the settlement/holdings report. Never submits orders. */
  public Map<String, Object> brokerReport(Long id, Integer stockCode) {
    var b = account(id);
    if (!"SHAREKHAN".equalsIgnoreCase(b.getBrokerName()))
      throw bad("Broker reports are currently available for Sharekhan only");
    var s = stock(stockCode);
    var snapshot = holdings.exposure(b);
    var report = new LinkedHashMap<String, Object>();
    report.put("brokerId", id);
    report.put("symbol", s.getTradingSymbol());
    report.put("checkedAt", Instant.now());
    report.put("positions", reportRows(snapshot.positions(), b, s));
    report.put("orders", reportRows(snapshot.orders(), b, s));
    try {
      report.put("holdings", holdings.settlementReport(b).stream()
          .filter(h -> s.getTradingSymbol().equalsIgnoreCase(h.symbol())).toList());
      report.put("holdingsVerified", true);
    } catch (RuntimeException unavailable) {
      report.put("holdingsVerified", false);
      report.put("holdingsError", "Settlement holdings could not be verified; balance is unknown");
    }
    return report;
  }

  private List<Map<String, Object>> reportRows(
      org.json.JSONObject response, BrokerCredentialsEntity b, ScriptMasterEntity stock) {
    var rows = CoveredCallHoldings.rows(response);
    var result = new ArrayList<Map<String, Object>>();
    var allowed = Set.of(
        "exchange", "scripCode", "tradingSymbol", "productType", "netQty", "openQty",
        "buyQty", "sellQty", "buyAvgPrice", "sellAvgPrice", "buyValue", "sellValue",
        "buyPrice", "sellPrice", "averagePrice", "ltp", "lastTradedPrice", "mtm",
        "orderId", "exchangeOrderId", "buySell", "execQty", "orderQty", "execPrice",
        "orderPrice", "orderStatus", "orderDateTime", "expiry", "strikePrice", "optionType");
    for (int i = 0; i < rows.length(); i++) {
      var row = rows.getJSONObject(i);
      if (!Objects.equals(row.getLong("customerId"), b.getCustomerId()))
        throw new ResponseStatusException(BAD_GATEWAY, "Broker report account identity mismatch");
      String display = row.getString("tradingSymbol").trim();
      String symbol = stock.getTradingSymbol();
      if (!display.equalsIgnoreCase(symbol)
          && !display.toUpperCase(Locale.ROOT).startsWith(symbol.toUpperCase(Locale.ROOT) + " "))
        continue;
      var instrument = scripts.findById(row.getInt("scripCode")).orElse(null);
      String exchange = row.getString("exchange").toUpperCase(Locale.ROOT);
      if (exchange.equals("NSE")) exchange = "NC";
      if (exchange.equals("NFO")) exchange = "NF";
      var out = new LinkedHashMap<String, Object>();
      // Historical report rows can outlive the master. Reading one never authorizes an order.
      out.put("masterIdentityVerified", instrument != null
          && symbol.equalsIgnoreCase(instrument.getTradingSymbol())
          && exchange.equals(instrument.getExchange()));
      for (String field : allowed) if (row.has(field) && !row.isNull(field)) out.put(field, row.get(field));
      result.add(out);
    }
    return result;
  }

  public List<Map<String, Object>> inventory(Long id) {
    var b = account(id);
    reconcile(b);
    var ps = positions.findByBrokerIdOrderByCreatedAtDesc(id);
    return holdings.load(b).stream()
        .map(
            h -> {
              long reserved =
                  ps.stream()
                      .filter(
                          p ->
                              !p.isReleased()
                                  && "SELL_CALL".equals(p.getKind())
                                  && p.getSymbol().equals(h.symbol()))
                      .mapToLong(CoveredCallPosition::getUnits)
                      .sum();
              Map<String, Object> row = new LinkedHashMap<>();
              row.put("symbol", h.symbol());
              row.put("settled", h.settled());
              row.put("sameDayBseShares", h.otherExchangePositions());
              row.put("nseExitEligible", h.nseExitEligible());
              if (h.settlement() != null) {
                row.put("receivableShares", h.settlement().receivable());
                row.put("poolShares", h.settlement().pool());
                row.put("brokerReportedQuantity", h.settlement().brokerAvailable());
                row.put("investmentQuantity", h.settlement().investment());
                row.put("encumberedShares", h.settlement().encumbered());
                row.put("tradingAllowed", h.settlement().tradingAllowed());
              }
              row.put("deliveryPositions", h.deliveryPositions());
              row.put("eligible", h.eligible());
              row.put("reserved", reserved);
              row.put("available", Math.max(0, h.eligible() - reserved));
              row.put("averagePrice", h.averagePrice());
              return row;
            })
        .toList();
  }

  public Map<String, Object> preview(Order o) {
    var b = account(o.brokerId());
    var s = stock(o.stockCode());
    var c = call(o.callCode(), o.stockCode());
    long units = CoveredCallRules.units(o.lots() == null ? 0 : o.lots(), c.getLotSize());
    var inv = inventory(b.getId());
    var holding =
        inv.stream()
            .filter(h -> s.getTradingSymbol().equals(h.get("symbol")))
            .findFirst()
            .orElse(Map.of("available", 0L));
    long available = ((Number) holding.get("available")).longValue();
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("stock", s);
    result.put("call", c);
    result.put("units", units);
    result.put("available", available);
    result.put("missing", Math.max(0, units - available));
    result.put("receivableShares", holding.getOrDefault("receivableShares", 0L));
    result.put("averagePrice", available >= units ? holding.get("averagePrice") : null);
    result.put("stockQuote", quote(s, true, Math.max(1, units - available)));
    result.put("callQuote", quote(c, false, units));
    result.put("checkedAt", Instant.now());
    return result;
  }

  public Map<String, Object> quote(ScriptMasterEntity s, boolean buy, long units) {
    var q = books.book(s.getScripCode(), s.getExchange(), buy, units);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("fresh", BatmanBooks.valid(q, Instant.now()));
    if (q != null) {
      out.put("bid", q.getBestBid());
      out.put("ask", q.getBestAsk());
      out.put("at", q.getLastBookAt());
    }
    return out;
  }

  public CoveredCallPosition submit(Order o, boolean buy) {
    var b = account(o.brokerId());
    access.requireReady(b.getAppUserId(), b.getId());
    var s = stock(o.stockCode());
    var c = call(o.callCode(), o.stockCode());
    long required = CoveredCallRules.units(o.lots() == null ? 0 : o.lots(), c.getLotSize());
    if (o.limitPrice() == null || !Double.isFinite(o.limitPrice()) || o.limitPrice() <= 0)
      throw bad("Enter a positive limit price");
    if (o.submissionKey() == null || !o.submissionKey().matches("[a-zA-Z0-9-]{16,64}"))
      throw bad("Refresh the review before submitting");
    var old = positions.findByBrokerIdAndSubmissionKey(b.getId(), o.submissionKey());
    if (old.isPresent()) return old.get();
    var instrument = buy ? s : c;
    double tick = instrument.getTickSize() == null ? 0 : instrument.getTickSize();
    if (tick <= 0 || Math.abs(o.limitPrice() / tick - Math.rint(o.limitPrice() / tick)) > 1e-6)
      throw bad("Limit price must follow the contract tick size");
    var p =
        transactions.execute(
            status -> {
              brokers.lockForCoveredCall(b.getId()).orElseThrow();
              var duplicate =
                  positions.findByBrokerIdAndSubmissionKey(b.getId(), o.submissionKey());
              if (duplicate.isPresent()) return duplicate.get();
              var inv = inventory(b.getId());
              var h =
                  inv.stream()
                      .filter(x -> s.getTradingSymbol().equals(x.get("symbol")))
                      .findFirst()
                      .orElse(Map.of("available", 0L));
              long available = ((Number) h.get("available")).longValue();
              long units = buy ? (o.shares() == null ? 0 : o.shares()) : required;
              if (buy && (units < 1 || units > Math.max(0, required - available)))
                throw bad("Buy only the missing shares for this covered call");
              if (!buy) exposure.verify(b, s.getTradingSymbol());
              if (!buy && available < required)
                throw bad(
                    "Insufficient eligible holdings; buy missing shares and wait for settlement"
                        + " first");
              if (buy
                  && positions.findByBrokerIdOrderByCreatedAtDesc(b.getId()).stream()
                      .anyMatch(
                          x ->
                              !x.isReleased()
                                  && "BUY_STOCK".equals(x.getKind())
                                  && x.getSymbol().equals(s.getTradingSymbol())))
                throw bad("A stock purchase already exists; check its order before buying again");
              var created = new CoveredCallPosition();
              created.setId(UUID.randomUUID().toString());
              created.setUserId(b.getAppUserId());
              created.setBrokerId(b.getId());
              created.setSubmissionKey(o.submissionKey());
              created.setStockCode(s.getScripCode());
              created.setCallCode(c.getScripCode());
              created.setCallExpiry(c.getExpiry());
              created.setCallStrike(c.getStrikePrice());
              created.setCallLotSize(c.getLotSize());
              created.setSymbol(s.getTradingSymbol());
              created.setUnits(units);
              created.setEligibleBefore(((Number) h.getOrDefault("eligible", 0L)).longValue());
              created.setStockCost((Double) h.get("averagePrice"));
              created.setLimitPrice(o.limitPrice());
              created.setKind(buy ? "BUY_STOCK" : "SELL_CALL");
              created.setCreatedAt(Instant.now());
              return positions.saveAndFlush(created);
            });
    // A committed reservation survives ambiguous broker outcomes and process restarts.
    if (!p.getId()
        .equals(
            positions
                .findByBrokerIdAndSubmissionKey(b.getId(), o.submissionKey())
                .orElseThrow()
                .getId())) throw bad("Submission changed");
    return dispatchOnce(p, instrument, c, buy);
  }

  private CoveredCallPosition dispatchOnce(
      CoveredCallPosition p, ScriptMasterEntity instrument, ScriptMasterEntity c, boolean buy) {
    // Persist the dispatch claim before any order can be sent. Retries return the original row.
    Boolean claimed =
        transactions.execute(
            status -> {
              brokers.lockForCoveredCall(p.getBrokerId()).orElseThrow();
              var fresh = positions.findById(p.getId()).orElseThrow();
              if (fresh.getRequestId() != null) return false;
              fresh.setRequestId(-1L);
              positions.saveAndFlush(fresh);
              return true;
            });
    if (!Boolean.TRUE.equals(claimed)) return positions.findById(p.getId()).orElseThrow();
    var r = new TriggerRequest();
    r.setUserId(p.getUserId());
    r.setBrokerCredentialsId(p.getBrokerId());
    r.setInstrument(p.getSymbol());
    r.setExchange(instrument.getExchange());
    r.setAction(buy ? "BUY" : "SELL");
    r.setQuantity(
        buy ? Math.toIntExact(p.getUnits()) : Math.toIntExact(p.getUnits() / c.getLotSize()));
    r.setEntryPrice(p.getLimitPrice());
    r.setIntraday(false);
    r.setTslEnabled(false);
    r.setSource(CoveredCallRules.PREFIX + p.getId());
    if (!buy) {
      r.setOptionType("CE");
      r.setStrikePrice(c.getStrikePrice());
      r.setExpiry(c.getExpiry());
    }
    try {
      var saved =
          CoveredCallRules.authorized(r.getSource(), () -> execution.executeTriggeredTrade(r));
      p.setRequestId(saved.getId());
      positions.save(p);
    } catch (org.com.sharekhan.exception.EntryNotReadyException ex) {
      throw new ResponseStatusException(
          CONFLICT,
          ex.getMessage() + ". Refresh and check coverage and prices before a new review.");
    } catch (RuntimeException ex) {
      throw new ResponseStatusException(
          CONFLICT,
          "Order needs review in Covered Call positions. Refresh before retrying; no automatic"
              + " resubmission.");
    }
    return p;
  }

  public List<Map<String, Object>> positionViews(Long id) {
    var b = account(id);
    reconcile(b);
    var result = new ArrayList<Map<String, Object>>();
    for (var p : positions.findByBrokerIdOrderByCreatedAtDesc(id)) {
      var row = new LinkedHashMap<String, Object>();
      row.put("id", p.getId());
      row.put("symbol", p.getSymbol());
      row.put("kind", p.getKind());
      row.put("callCode", p.getCallCode());
      row.put("expiry", p.getCallExpiry());
      row.put("strike", p.getCallStrike());
      row.put("units", p.getUnits());
      row.put("released", p.isReleased());
      row.put("closeJobId", p.getCloseJobId());
      row.put("closeStockPending", p.isCloseStockPending());
      row.put("stockCost", p.getStockCost());
      row.put("limitPrice", p.getLimitPrice());
      row.put("createdAt", p.getCreatedAt());
      var rs = requests.findBySource(CoveredCallRules.PREFIX + p.getId());
      var ts = trades.findBySourceAndAppUserIdAndBrokerCredentialsId(
          CoveredCallRules.PREFIX + p.getId(), p.getUserId(), p.getBrokerId());
      row.put(
          "requests",
          rs.stream()
              .map(
                  r -> {
                    var request = new LinkedHashMap<String, Object>();
                    request.put("id", r.getId());
                    request.put("status", r.getStatus().name());
                    request.put("reason", r.getReason());
                    request.put("message", r.getComment());
                    return request;
                  })
              .toList());
      row.put(
          "trades",
          ts.stream()
              .map(
                  t -> {
                    var tr = new LinkedHashMap<String, Object>();
                    tr.put("id", t.getId());
                    tr.put("status", t.getStatus());
                    tr.put("entryPrice", t.getEntryPrice());
                    tr.put("actualEntryPrice", t.getActualEntryPrice());
                    tr.put("orderId", t.getOrderId());
                    tr.put("exitPrice", t.getExitPrice());
                    tr.put("quantity", t.getQuantity());
                    return tr;
                  })
              .toList());
      long filledUnits =
          ts.stream()
              .filter(
                  t ->
                      t.getActualEntryPrice() != null
                          && t.getQuantity() != null
                          && (t.getStatus() == TriggeredTradeStatus.EXECUTED
                              || t.getStatus() == TriggeredTradeStatus.EXITED_SUCCESS))
              .mapToLong(TriggeredTradeSetupEntity::getQuantity)
              .sum();
      Double premium =
          filledUnits == p.getUnits()
              ? ts.stream()
                      .filter(
                          t ->
                              t.getActualEntryPrice() != null
                                  && t.getQuantity() != null
                                  && (t.getStatus() == TriggeredTradeStatus.EXECUTED
                                      || t.getStatus() == TriggeredTradeStatus.EXITED_SUCCESS))
                      .mapToDouble(t -> t.getActualEntryPrice() * t.getQuantity())
                      .sum()
                  / p.getUnits()
              : Double.NaN;
      var option = scripts.findById(p.getCallCode()).orElse(null);
      var stock = scripts.findById(p.getStockCode()).orElse(null);
      Double stockBid = null, buyback = null;
      if ("SELL_CALL".equals(p.getKind()) && option != null && stock != null) {
        // A mark is indicative: full-size displayed depth is not required to value the position.
        var sq = books.book(stock.getScripCode(), stock.getExchange(), false, 0);
        var oq = books.book(option.getScripCode(), option.getExchange(), true, 0);
        if (BatmanBooks.valid(sq, Instant.now()) && BatmanBooks.valid(oq, Instant.now())) {
          stockBid = sq.getBestBid();
          buyback = oq.getBestAsk();
          row.put("quoteAt", oq.getLastBookAt());
        }
        var closed =
            ts.stream()
                .filter(
                    t ->
                        t.getStatus() == TriggeredTradeStatus.EXITED_SUCCESS
                            && t.getExitPrice() != null)
                .findFirst();
        if (closed.isPresent()) buyback = closed.get().getExitPrice();
      }
      row.put("stockPrice", stockBid);
      row.put("callBuyback", buyback);
      row.put(
          "combinedGrossPnl",
          Double.isFinite(premium)
                  && p.getStockCost() != null
                  && stockBid != null
                  && buyback != null
              ? CoveredCallRules.pnl(p.getStockCost(), stockBid, premium, buyback, p.getUnits())
              : null);
      result.add(row);
    }
    return result;
  }

  private void reconcile(BrokerCredentialsEntity b) {
    for (var p : positions.findByBrokerIdOrderByCreatedAtDesc(b.getId())) {
      if (p.isReleased() || p.isCloseStockPending()) continue;
      var rs = requests.findBySource(CoveredCallRules.PREFIX + p.getId());
      if (rs.size() > 1) continue;
      var ts = trades.findBySourceAndAppUserIdAndBrokerCredentialsId(
          CoveredCallRules.PREFIX + p.getId(), p.getUserId(), p.getBrokerId());
      boolean closed =
          !ts.isEmpty()
              && ts.stream().allMatch(t -> t.getStatus() == TriggeredTradeStatus.EXITED_SUCCESS);
      boolean noOrder =
          rs.size() == 1
              && rs.getFirst().getStatus() == TriggeredTradeStatus.REJECTED
              && org.com.sharekhan.exception.EntryNotReadyException.NO_ORDER_REASON.equals(
                  rs.getFirst().getReason())
              && ts.stream().allMatch(t -> t.getOrderId() == null);
      boolean bought =
          "BUY_STOCK".equals(p.getKind())
              && !ts.isEmpty()
              && ts.stream().allMatch(t -> t.getStatus() == TriggeredTradeStatus.EXECUTED)
              && holdings.load(b).stream()
                  .anyMatch(
                      h ->
                          h.symbol().equals(p.getSymbol())
                              && h.eligible() >= p.getEligibleBefore() + p.getUnits());
      if (closed || noOrder || bought) {
        if (positions.releaseWithoutCombinedExit(p.getId()) == 1) p.setReleased(true);
      }
    }
  }

  private static ResponseStatusException bad(String m) {
    return new ResponseStatusException(BAD_REQUEST, m);
  }
}
