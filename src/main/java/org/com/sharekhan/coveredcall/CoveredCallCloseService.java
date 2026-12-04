package org.com.sharekhan.coveredcall;

import static org.springframework.http.HttpStatus.*;

import jakarta.persistence.*;
import java.math.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.com.sharekhan.onboarding.UserTradingAccess;
import org.com.sharekhan.repository.*;
import org.com.sharekhan.service.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class CoveredCallCloseService {
  private final CoveredCallService accounts;
  private final CoveredCallRepository positions;
  private final CoveredCallCloseRepository jobs;
  private final BrokerCredentialsRepository brokers;
  private final TriggerTradeRequestRepository requests;
  private final TriggeredTradeSetupRepository trades;
  private final ScriptMasterRepository scripts;
  private final CoveredCallHoldings holdings;
  private final CoveredCallExposure exposure;
  private final CoveredCallQuotes quotes;
  private final CoveredCallCloseOrders orders;
  private final UserTradingAccess access;
  private final TransactionTemplate transactions;
  private final TradeAuditService audit;
  @PersistenceContext private EntityManager em;
  private Clock clock = Clock.systemUTC();
  private static final Set<String> RUNNING =
      Set.of(
          "READY_CALL",
          "READY_STOCK",
          "CALL_CLAIMED",
          "STOCK_CLAIMED",
          "CALL_PENDING",
          "STOCK_PENDING",
          "PAUSED",
          "NEEDS_REVIEW");

  public record Limits(
      Double callLimit, Double stockLimit, String requestKey, String fingerprint) {}

  private record Context(
      CoveredCallPosition p,
      BrokerCredentialsEntity b,
      TriggeredTradeSetupEntity call,
      ScriptMasterEntity stock,
      ScriptMasterEntity option) {}

  private Context context(String id, boolean owned) {
    var p = positions.findById(id).orElseThrow(() -> bad("Covered call not found"));
    var b =
        owned ? accounts.account(p.getBrokerId()) : brokers.findById(p.getBrokerId()).orElseThrow();
    if (!"SELL_CALL".equals(p.getKind())
        || !Objects.equals(b.getAppUserId(), p.getUserId())
        || !"SHAREKHAN".equalsIgnoreCase(b.getBrokerName()))
      throw bad("Choose a supported covered call");
    var rs = requests.findBySource(CoveredCallRules.PREFIX + p.getId());
    var ts = rs.stream().flatMap(r -> trades.findByTriggerRequestId(r.getId()).stream()).toList();
    if (ts.size() != 1)
      throw bad("A single fully filled call entry must be verified before closing");
    var t = ts.getFirst();
    if (p.getUnits() <= 0
        || !Boolean.FALSE.equals(t.getIntraday())
        || !p.getSymbol().equals(t.getSymbol())
        || t.getOrderId() == null
        || !t.getOrderId().matches("[1-9][0-9]*")
        || !Objects.equals(t.getAppUserId(), p.getUserId())
        || !Objects.equals(t.getBrokerCredentialsId(), p.getBrokerId())
        || !Objects.equals(t.getScripCode(), p.getCallCode())
        || !Objects.equals(t.getQuantity(), p.getUnits())
        || !"SELL".equals(t.getEntryAction())
        || !"NF".equals(t.getExchange())
        || !Objects.equals(t.getSource(), CoveredCallRules.PREFIX + p.getId())
        || !Objects.equals(t.getExpiry(), p.getCallExpiry())
        || !Objects.equals(t.getStrikePrice(), p.getCallStrike())
        || !"CE".equals(t.getOptionType())
        || !positive(t.getActualEntryPrice()))
      throw bad("Call entry identity or full fill could not be verified");
    var stock = scripts.findById(p.getStockCode()).orElseThrow();
    var call = scripts.findById(p.getCallCode()).orElseThrow();
    if (!"NC".equals(stock.getExchange())
        || !p.getSymbol().equals(stock.getTradingSymbol())
        || !"NF".equals(call.getExchange())
        || !"OS".equals(call.getInstrumentType())
        || call.getLotSize() == null
        || call.getLotSize() <= 0
        || p.getUnits() % call.getLotSize() != 0
        || !Objects.equals(call.getLotSize(), p.getCallLotSize())
        || !"CE".equals(call.getOptionType())
        || !p.getSymbol().equals(call.getTradingSymbol())
        || !Objects.equals(call.getExpiry(), p.getCallExpiry())
        || !Objects.equals(call.getStrikePrice(), p.getCallStrike()))
      throw bad("Covered-call contract changed");
    return new Context(p, b, t, stock, call);
  }

  public Map<String, Object> review(String id, Limits limits) {
    var c = context(id, true);
    var j = jobs.findByPositionId(id).orElse(null);
    boolean closed = closed(c.call());
    if (j == null && c.call().getStatus() != TriggeredTradeStatus.EXECUTED && !closed)
      throw bad("Call entry is pending or another buyback needs review");
    var out = view(c, j);
    try {
      var market =
          quotes.read(
              c.p().getStockCode(),
              c.p().getCallCode(),
              Math.toIntExact(c.p().getUnits() / c.p().getCallLotSize()));
      out.put("market", market);
      out.put(
          "combinedMarkGrossPnl",
          market != null
                  && market.stock() != null
                  && market.stock().bookFresh()
                  && (closed || market.call() != null && market.call().bookFresh())
              ? pnl(
                  c.p().getStockCost(),
                  market.stock().bid(),
                  c.call().getActualEntryPrice(),
                  closed ? c.call().getExitPrice() : market.call().ask(),
                  c.p().getUnits())
              : null);
    } catch (RuntimeException unavailable) {
      out.put("market", null);
    }
    out.put("callAlreadyClosed", closed);
    out.put(
        "canConfirm",
        (j == null || Boolean.TRUE.equals(out.get("canResume")))
            && CoveredCallCloseSession.open(clock.instant()));
    try {
      verifyShares(c);
    } catch (RuntimeException unavailable) {
      out.put("canConfirm", false);
      out.put("stockExitReason", unavailable instanceof ResponseStatusException ex
          ? ex.getReason() : "Stock delivery eligibility could not be verified");
    }
    out.put("stockTick", c.stock().getTickSize());
    out.put("callTick", c.option().getTickSize());
    out.put("sessionOpen", CoveredCallCloseSession.open(clock.instant()));
    out.put(
        "sessionMessage",
        "Both-leg automation uses the 09:15–15:15 IST cash continuous session. No CAS, post-close"
            + " or AMO orders; later stock closure requires a fresh review.");
    if (limits != null) {
      if (!closed) CoveredCallCloseSession.price(limits.callLimit(), c.option().getTickSize());
      CoveredCallCloseSession.price(limits.stockLimit(), c.stock().getTickSize());
      double callPrice = closed ? c.call().getExitPrice() : limits.callLimit();
      out.put("reviewCallLimit", callPrice);
      out.put("reviewStockLimit", limits.stockLimit());
      out.put(
          "combinedAtLimits",
          pnl(
              c.p().getStockCost(),
              limits.stockLimit(),
              c.call().getActualEntryPrice(),
              callPrice,
              c.p().getUnits()));
      out.put("fingerprint", fingerprint(c, j, callPrice, limits.stockLimit()));
    }
    return out;
  }

  public Map<String, Object> confirm(String id, Limits limits) {
    var owned = context(id, true);
    if (limits == null
        || limits.requestKey() == null
        || !limits.requestKey().matches("[a-zA-Z0-9-]{16,64}"))
      throw bad("Refresh the combined-exit review");
    String jobId =
        atomic(
            status -> {
              brokers.lockForCoveredCall(owned.p().getBrokerId()).orElseThrow();
              var c = context(id, false);
              refresh(c.p());
              refresh(c.call());
              var old = jobs.findByPositionId(id).orElse(null);
              if (old != null) refresh(old);
              if (old != null && limits.requestKey().equals(old.getRequestKey()))
                return old.getId();
              boolean done = closed(c.call());
              boolean retryUnsent =
                  old != null
                      && old.getCallClaimedAt() == null
                      && old.getStockClaimedAt() == null
                      && Set.of("NEEDS_REVIEW", "PAUSED").contains(old.getState());
              if (old != null
                  && !retryUnsent
                  && (old.getStockClaimedAt() != null
                      || !done
                      || !Set.of("STOCK_REVIEW_REQUIRED", "PAUSED").contains(old.getState())))
                throw bad("This exit already has a broker order; review its existing status");
              if (old == null && c.call().getStatus() != TriggeredTradeStatus.EXECUTED && !done)
                throw bad("Existing call exit requires review");
              if (!done && c.call().getExitOrderId() != null)
                throw bad("Call buyback already exists; do not submit another");
              if (!done)
                CoveredCallCloseSession.price(limits.callLimit(), c.option().getTickSize());
              CoveredCallCloseSession.price(limits.stockLimit(), c.stock().getTickSize());
              double callPrice = done ? c.call().getExitPrice() : limits.callLimit();
              if (!Objects.equals(
                  limits.fingerprint(), fingerprint(c, old, callPrice, limits.stockLimit())))
                throw bad("Position changed; review both legs again");
              requireSession(null);
              access.requireReady(c.p().getUserId(), c.b().getId());
              verifyShares(c);
              if (!done && orders.callNet(c.b(), c.option()) != -trackedCalls(c, true))
                throw bad("Broker no longer has the full short call; no buyback submitted");
              var j = old == null ? new CoveredCallCloseJob() : old;
              if (old == null) {
                j.setId(UUID.randomUUID().toString());
                j.setPositionId(id);
                j.setUserId(c.p().getUserId());
                j.setBrokerId(c.b().getId());
                j.setCallTradeId(c.call().getId());
                j.setUnits(c.p().getUnits());
                j.setStockCost(c.p().getStockCost());
                j.setCallPremium(c.call().getActualEntryPrice());
                j.setStockTradeId(stockTrade(c));
                j.setCallInitiallyClosed(done);
              }
              j.setRequestKey(limits.requestKey());
              j.setApprovedAt(clock.instant());
              j.setApprovedDate(CoveredCallCloseSession.date(clock.instant()));
              if (old == null || old.getCallClaimedAt() == null) j.setCallLimit(callPrice);
              j.setStockLimit(limits.stockLimit());
              if (done) {
                j.setCallFilled(j.getUnits());
                j.setCallFillPrice(c.call().getExitPrice());
                j.setCallFillTime(c.call().getExitedAt());
                j.setCallOrderId(c.call().getExitOrderId());
                j.setCallStatus("FULLYEXECUTED");
              } else j.setCallStatus("NOT_SUBMITTED");
              j.setStockStatus("NOT_SUBMITTED");
              j.setState(done ? "READY_STOCK" : "READY_CALL");
              j.setMessage(
                  done
                      ? "Call already closed; allocated shares reserved for the reviewed stock exit"
                      : "Approved: buy back call first, then sell only allocated shares");
              c.p().setCloseJobId(j.getId());
              c.p().setCloseStockPending(true);
              c.p().setReleased(false);
              positions.saveAndFlush(c.p());
              jobs.saveAndFlush(j);
              event(c, j, "COMBINED_EXIT_APPROVED");
              return j.getId();
            });
    if (Set.of("READY_CALL", "READY_STOCK").contains(jobs.findById(jobId).orElseThrow().getState()))
      advance(jobId);
    return view(context(id, true), jobs.findById(jobId).orElseThrow());
  }

  public Map<String, Object> pause(String id) {
    var c = context(id, true);
    var j =
        lockedByPosition(
            c.p(),
            job -> {
              if (job.getStockClaimedAt() != null)
                throw bad("Stock order already sent; manage that existing broker order");
              job.setState("PAUSED");
              job.setMessage("Stock sale paused. An existing call buyback order is not cancelled.");
              if (job.getCallFilled() == job.getUnits()
                  && "FULLYEXECUTED".equals(job.getCallStatus())) {
                var p = positions.findById(job.getPositionId()).orElseThrow();
                refresh(p);
                p.setCloseStockPending(false);
                p.setReleased(true);
                positions.saveAndFlush(p);
                job.setMessage(
                    "Stock sale paused; shares remain held and their allocation is released. Fresh"
                        + " review is needed to resume.");
              }
              return job;
            });
    return view(c, j);
  }

  public List<Map<String, Object>> list(Long brokerId) {
    accounts.account(brokerId);
    var result = new ArrayList<Map<String, Object>>();
    for (var j : jobs.findByBrokerId(brokerId))
      result.add(view(context(j.getPositionId(), false), j));
    return result;
  }

  @Scheduled(fixedDelay = 3000, initialDelay = 15000)
  public synchronized void tick() {
    for (var j : jobs.findByStateIn(RUNNING))
      try {
        advance(j.getId());
      } catch (RuntimeException e) {
        attention(
            j.getId(),
            "Closing status could not be verified. Existing orders are not resubmitted.");
      }
  }

  void advance(String id) {
    var j = jobs.findById(id).orElseThrow();
    if ("READY_CALL".equals(j.getState())) dispatch(id, true);
    else if ("READY_STOCK".equals(j.getState())) dispatch(id, false);
    else if ("CALL_PENDING".equals(j.getState())) poll(id, true);
    else if ("STOCK_PENDING".equals(j.getState())) poll(id, false);
    else if (Set.of("PAUSED", "NEEDS_REVIEW").contains(j.getState())) {
      if (j.getCallOrderId() != null
          && !"FULLYEXECUTED".equals(j.getCallStatus())
          && !terminal(j.getCallStatus())) poll(id, true);
      else if (j.getStockOrderId() != null
          && !"FULLYEXECUTED".equals(j.getStockStatus())
          && !terminal(j.getStockStatus())) poll(id, false);
    } else if (Set.of("CALL_CLAIMED", "STOCK_CLAIMED").contains(j.getState())
        && ("CALL_CLAIMED".equals(j.getState()) ? j.getCallClaimedAt() : j.getStockClaimedAt())
            .isBefore(clock.instant().minusSeconds(45)))
      attention(
          id,
          "Order delivery needs broker review after interruption. No replacement order will be"
              + " sent.");
  }

  /**
   * Persist a one-way delivery claim first. An uncertain claim is never permission to place again.
   */
  private void dispatch(String id, boolean call) {
    CoveredCallCloseJob claimed;
    try {
      claimed =
          locked(
              id,
              j -> {
                if (!(call ? "READY_CALL" : "READY_STOCK").equals(j.getState())
                    || (call ? j.getCallClaimedAt() : j.getStockClaimedAt()) != null) return null;
                var c = context(j.getPositionId(), false);
                refresh(c.call());
                requireSession(j);
                access.requireReady(j.getUserId(), j.getBrokerId());
                if (call) {
                  verifyShares(c);
                  if (c.call().getStatus() != TriggeredTradeStatus.EXECUTED
                      || c.call().getExitOrderId() != null
                      || orders.callNet(c.b(), c.option()) != -trackedCalls(c, true))
                    throw bad("Short call changed; review broker exposure before buying back");
                  j.setCallClaimedAt(clock.instant());
                  j.setCallStatus("DELIVERY_UNCERTAIN");
                  c.call().setStatus(TriggeredTradeStatus.EXIT_ORDER_PLACED);
                  c.call().setExitReason(CoveredCallCloseSession.REASON);
                  trades.saveAndFlush(c.call());
                } else {
                  if (j.getCallFilled() != j.getUnits() || !closed(c.call()))
                    throw bad("Full call buyback is not confirmed; shares will not be sold");
                  long net = orders.callNet(c.b(), c.option());
                  if (net != -trackedCalls(c, false)) throw new AwaitBrokerPosition();
                  verifyShares(c);
                  j.setStockClaimedAt(clock.instant());
                  j.setStockStatus("DELIVERY_UNCERTAIN");
                  if (j.getStockTradeId() != null) {
                    var t = trades.findById(j.getStockTradeId()).orElseThrow();
                    refresh(t);
                    if (t.getStatus() != TriggeredTradeStatus.EXECUTED
                        || t.getExitOrderId() != null)
                      throw bad("Tracked stock exit changed; broker review required");
                    t.setStatus(TriggeredTradeStatus.EXIT_ORDER_PLACED);
                    t.setExitReason(CoveredCallCloseSession.REASON);
                    trades.saveAndFlush(t);
                  }
                }
                j.setState(call ? "CALL_CLAIMED" : "STOCK_CLAIMED");
                j.setMessage(
                    call
                        ? "Sending the approved call buyback limit; shares remain held"
                        : "Call fully closed; sending the approved allocated-share sell limit");
                jobs.saveAndFlush(j);
                event(c, j, call ? "CALL_LIMIT_CLAIMED" : "STOCK_LIMIT_CLAIMED");
                return j;
              });
    } catch (AwaitBrokerPosition waiting) {
      locked(
          id,
          j -> {
            j.setState("READY_STOCK");
            j.setMessage(
                "Call fill confirmed; waiting for broker positions to reconcile before selling"
                    + " shares. No stock order sent.");
            jobs.saveAndFlush(j);
            return j;
          });
      return;
    } catch (RuntimeException blocked) {
      blocked(id);
      return;
    }
    if (claimed == null) return;
    try {
      var c = context(claimed.getPositionId(), false);
      String order =
          orders.place(
              c.b(),
              call ? c.option() : c.stock(),
              call,
              claimed.getUnits(),
              call ? claimed.getCallLimit() : claimed.getStockLimit());
      locked(
          id,
          j -> {
            if (call) {
              j.setCallOrderId(order);
              j.setCallStatus("PENDING");
            } else {
              j.setStockOrderId(order);
              j.setStockStatus("PENDING");
            }
            var t =
                call
                    ? trades.findById(j.getCallTradeId()).orElseThrow()
                    : j.getStockTradeId() == null
                        ? null
                        : trades.findById(j.getStockTradeId()).orElseThrow();
            if (t != null) {
              refresh(t);
              t.setExitOrderId(order);
              t.setExitOrderPlacedAt(
                  LocalDateTime.ofInstant(clock.instant(), CoveredCallCloseSession.IST));
              t.setExitReason(CoveredCallCloseSession.REASON);
              t.setStatus(TriggeredTradeStatus.EXIT_ORDER_PLACED);
              trades.saveAndFlush(t);
            }
            boolean held = Set.of("PAUSED", "NEEDS_REVIEW").contains(j.getState());
            if (!held) j.setState(call ? "CALL_PENDING" : "STOCK_PENDING");
            j.setMessage(
                held
                    ? "Broker order acknowledged; follow-up stock submission remains paused or"
                        + " requires review"
                    : call
                        ? "Call buyback pending; no stock sell sent"
                        : "Call closed; stock sell pending");
            jobs.saveAndFlush(j);
            event(c, j, call ? "CALL_LIMIT_ACCEPTED" : "STOCK_LIMIT_ACCEPTED");
            return j;
          });
    } catch (CoveredCallCloseOrders.NotSent notSent) {
      locked(
          id,
          j -> {
            var t =
                trades
                    .findById(
                        call
                            ? j.getCallTradeId()
                            : j.getStockTradeId() == null ? -1L : j.getStockTradeId())
                    .orElse(null);
            if (t != null
                && t.getExitOrderId() == null
                && t.getStatus() == TriggeredTradeStatus.EXIT_ORDER_PLACED
                && CoveredCallCloseSession.REASON.equals(t.getExitReason())) {
              t.setStatus(TriggeredTradeStatus.EXECUTED);
              t.setExitReason(null);
              trades.saveAndFlush(t);
            }
            if (call) {
              j.setCallClaimedAt(null);
              j.setCallStatus("NOT_SUBMITTED");
            } else {
              j.setStockClaimedAt(null);
              j.setStockStatus("NOT_SUBMITTED");
            }
            j.setState(call ? "NEEDS_REVIEW" : "STOCK_REVIEW_REQUIRED");
            j.setMessage(
                "No order sent: the submission window closed. Fresh next-session review required.");
            jobs.saveAndFlush(j);
            return j;
          });
    } catch (RuntimeException uncertain) {
      attention(
          id, "Order delivery requires broker review. No order will be resubmitted automatically.");
    }
  }

  /** Read-only reconciliation; only an exact full call fill can unlock the stock leg. */
  private void poll(String id, boolean call) {
    var before = jobs.findById(id).orElseThrow();
    var c = context(before.getPositionId(), false);
    var fill =
        orders.read(
            c.b(),
            call ? c.option() : c.stock(),
            call,
            before.getUnits(),
            call ? before.getCallLimit() : before.getStockLimit(),
            call ? before.getCallOrderId() : before.getStockOrderId(),
            before.getApprovedDate());
    boolean follow =
        Boolean.TRUE.equals(
            locked(
                id,
                j -> {
                  boolean paused = "PAUSED".equals(j.getState()),
                      needsReview = "NEEDS_REVIEW".equals(j.getState());
                  if (!(call ? "CALL_PENDING" : "STOCK_PENDING").equals(j.getState())
                      && !paused
                      && !needsReview) return false;
                  double limit = call ? j.getCallLimit() : j.getStockLimit();
                  if (fill.filled() < 0
                      || fill.filled() > j.getUnits()
                      || (fill.filled() > 0
                          && (fill.price() == null
                              || !Double.isFinite(fill.price())
                              || fill.price() <= 0
                              || fill.time() == null
                              || (call
                                  ? fill.price() > limit + 1e-7
                                  : fill.price() < limit - 1e-7)))
                      || ("FULLYEXECUTED".equals(fill.status()) && fill.filled() != j.getUnits()))
                    throw bad("Closing fill is inconsistent with the approved allocation or limit");
                  if (fill.filled() < (call ? j.getCallFilled() : j.getStockFilled()))
                    throw bad("Closing fills moved backwards");
                  if (call) {
                    j.setCallFilled(fill.filled());
                    j.setCallFillPrice(fill.price());
                    j.setCallFillTime(fill.time());
                    j.setCallStatus(fill.status());
                  } else {
                    j.setStockFilled(fill.filled());
                    j.setStockFillPrice(fill.price());
                    j.setStockFillTime(fill.time());
                    j.setStockStatus(fill.status());
                  }
                  if (fill.filled() == j.getUnits() && "FULLYEXECUTED".equals(fill.status())) {
                    if (call) {
                      finishTrade(c.call(), j.getCallOrderId(), fill);
                      j.setState(
                          paused
                              ? "PAUSED"
                              : needsReview ? "STOCK_REVIEW_REQUIRED" : "READY_STOCK");
                      j.setMessage(
                          paused
                              ? "Call closed; stock sale paused and shares remain held"
                              : needsReview
                                  ? "Call closed; stock sale needs a fresh review"
                                  : "Call fully closed; checking remaining stock exit");
                      if (paused) {
                        var p = positions.findById(j.getPositionId()).orElseThrow();
                        refresh(p);
                        p.setCloseStockPending(false);
                        p.setReleased(true);
                        positions.saveAndFlush(p);
                      }
                    } else {
                      if (j.getStockTradeId() != null)
                        finishTrade(
                            trades.findById(j.getStockTradeId()).orElseThrow(),
                            j.getStockOrderId(),
                            fill);
                      var p = positions.findById(j.getPositionId()).orElseThrow();
                      refresh(p);
                      p.setCloseStockPending(false);
                      p.setReleased(true);
                      positions.saveAndFlush(p);
                      j.setState("CLOSED");
                      j.setMessage("Both legs fully closed for all allocated shares");
                    }
                    event(c, j, call ? "CALL_FULLY_CLOSED" : "BOTH_LEGS_CLOSED");
                  } else if (fill.terminal()) {
                    j.setState("NEEDS_REVIEW");
                    j.setMessage(
                        call
                            ? "Call buyback did not fully close; no stock sell sent"
                            : "Call closed; stock sale incomplete. Remaining shares are still"
                                + " open.");
                  } else
                    j.setMessage(
                        call
                            ? "Call buyback pending or partial; stock shares remain held"
                            : "Call closed; stock sale pending or partial. Remaining shares are"
                                + " still open.");
                  if ("UNKNOWN".equals(fill.status())) {
                    j.setMessage(
                        "Existing broker order is not visible; no replacement is sent. Review"
                            + " broker history.");
                    if (!CoveredCallCloseSession.date(clock.instant()).equals(j.getApprovedDate()))
                      j.setState("NEEDS_REVIEW");
                  }
                  jobs.saveAndFlush(j);
                  return call && "READY_STOCK".equals(j.getState());
                }));
    if (follow) dispatch(id, false);
  }

  private void finishTrade(
      TriggeredTradeSetupEntity t, String order, CoveredCallCloseOrders.Fill f) {
    t = trades.findById(t.getId()).orElseThrow();
    refresh(t);
    if (t.getStatus() == TriggeredTradeStatus.EXITED_SUCCESS) {
      if (!Objects.equals(t.getExitOrderId(), order))
        throw bad("Another exit already closed this trade");
      return;
    }
    if (t.getExitOrderId() != null && !Objects.equals(t.getExitOrderId(), order))
      throw bad("Another exit requires reconciliation");
    t.setExitOrderId(order);
    t.setExitPrice(f.price());
    t.setExitedAt(f.time());
    t.setExitReason(CoveredCallCloseSession.REASON);
    t.setStatus(TriggeredTradeStatus.EXITED_SUCCESS);
    t.setReason(null);
    t.setComment("Exact full broker exit verified by the reviewed combined-exit workflow");
    t.setPnl(
        BigDecimal.valueOf(f.price())
            .subtract(BigDecimal.valueOf(t.getActualEntryPrice()))
            .multiply(BigDecimal.valueOf(t.getQuantity()))
            .multiply(BigDecimal.valueOf(org.com.sharekhan.util.TradeSide.sign(t)))
            .doubleValue());
    var cost = TradeCostCalculator.calculateCharges(t);
    if (cost != null) {
      t.setTradeCost(cost.totalTradeCost());
      t.setEffectivePnl(cost.effectivePnl());
    }
    trades.saveAndFlush(t);
  }

  private void verifyShares(Context c) {
    exposure.verify(c.b(), c.p().getSymbol());
    long eligible =
        holdings.load(c.b()).stream()
            .filter(h -> c.p().getSymbol().equals(h.symbol()))
            .mapToLong(CoveredCallHoldings.Holding::nseExitEligible)
            .findFirst()
            .orElse(0);
    long others =
        positions.findByBrokerIdOrderByCreatedAtDesc(c.b().getId()).stream()
            .filter(
                p ->
                    !p.isReleased()
                        && "SELL_CALL".equals(p.getKind())
                        && p.getSymbol().equals(c.p().getSymbol())
                        && !p.getId().equals(c.p().getId()))
            .mapToLong(CoveredCallPosition::getUnits)
            .sum();
    if (eligible - others < c.p().getUnits())
      throw bad("Not enough verified NSE-sellable shares for both-leg closure. Same-day BSE buys"
          + " remain excluded from the NSE stock sale until settlement; no combined exit submitted.");
  }

  /**
   * Full same-contract ledger reconciliation prevents buying back another allocation after an
   * unrecorded manual exit.
   */
  private long trackedCalls(Context c, boolean includeSelected) {
    long total = 0;
    for (var p : positions.findByBrokerIdOrderByCreatedAtDesc(c.b().getId())) {
      if ((!includeSelected && p.getId().equals(c.p().getId()))
          || !"SELL_CALL".equals(p.getKind())
          || !Objects.equals(p.getCallCode(), c.p().getCallCode())) continue;
      for (var r : requests.findBySource(CoveredCallRules.PREFIX + p.getId()))
        for (var t : trades.findByTriggerRequestId(r.getId())) {
          if (!Set.of(
                  TriggeredTradeStatus.EXECUTED,
                  TriggeredTradeStatus.EXIT_ORDER_PLACED,
                  TriggeredTradeStatus.TARGET_ORDER_PLACED,
                  TriggeredTradeStatus.EXIT_TRIGGERED)
              .contains(t.getStatus())) continue;
          if (!Objects.equals(t.getBrokerCredentialsId(), c.b().getId())
              || !Objects.equals(t.getAppUserId(), c.p().getUserId())
              || !Objects.equals(t.getScripCode(), c.p().getCallCode())
              || t.getQuantity() == null
              || t.getQuantity() <= 0)
            throw bad("Other call allocations require broker reconciliation");
          long remaining = t.getQuantity();
          var plan = jobs.findByPositionId(p.getId()).orElse(null);
          if (plan != null && Objects.equals(plan.getCallTradeId(), t.getId()))
            remaining = Math.subtractExact(remaining, plan.getCallFilled());
          if (remaining < 0) throw bad("Invalid remaining call quantity");
          total = Math.addExact(total, remaining);
        }
    }
    return total;
  }

  private Long stockTrade(Context c) {
    var found = new ArrayList<TriggeredTradeSetupEntity>();
    for (var p : positions.findByBrokerIdOrderByCreatedAtDesc(c.b().getId())) {
      if (!"BUY_STOCK".equals(p.getKind())
          || !Objects.equals(p.getStockCode(), c.p().getStockCode())) continue;
      for (var r : requests.findBySource(CoveredCallRules.PREFIX + p.getId()))
        for (var t : trades.findByTriggerRequestId(r.getId()))
          if (t.getStatus() == TriggeredTradeStatus.EXECUTED
              && t.getExitOrderId() == null
              && "BUY".equals(t.getEntryAction())
              && Objects.equals(t.getQuantity(), c.p().getUnits())
              && Objects.equals(t.getBrokerCredentialsId(), c.b().getId())
              && Objects.equals(t.getSource(), CoveredCallRules.PREFIX + p.getId())
              && Objects.equals(t.getScripCode(), c.p().getStockCode())
              && "NC".equals(t.getExchange())
              && Boolean.FALSE.equals(t.getIntraday())
              && t.getOrderId() != null
              && t.getOrderId().matches("[1-9][0-9]*")
              && Objects.equals(t.getAppUserId(), c.p().getUserId())
              && positive(t.getActualEntryPrice())
              && c.p().getStockCost() != null
              && Math.abs(t.getActualEntryPrice() - c.p().getStockCost()) < .00001) found.add(t);
    }
    var used =
        jobs.findByBrokerId(c.b().getId()).stream()
            .map(CoveredCallCloseJob::getStockTradeId)
            .filter(Objects::nonNull)
            .collect(java.util.stream.Collectors.toSet());
    found.removeIf(t -> used.contains(t.getId()));
    return found.size() == 1 ? found.getFirst().getId() : null;
  }

  private void requireSession(CoveredCallCloseJob j) {
    if (!CoveredCallCloseSession.open(clock.instant())
        || (j != null
            && !CoveredCallCloseSession.date(clock.instant()).equals(j.getApprovedDate())))
      throw bad(
          "Cash continuous session closed or approval expired; fresh next-session review required");
  }

  private void blocked(String id) {
    locked(
        id,
        j -> {
          j.setState(j.getCallFilled() == j.getUnits() ? "STOCK_REVIEW_REQUIRED" : "NEEDS_REVIEW");
          j.setMessage(
              j.getCallFilled() == j.getUnits()
                  ? "Call closed, allocated shares still open. Market session, coverage or account"
                      + " checks require a fresh review; no stock order sent."
                  : "Buyback admission requires review; shares remain held and no new order is"
                      + " sent.");
          jobs.saveAndFlush(j);
          return j;
        });
  }

  private void attention(String id, String message) {
    locked(
        id,
        j -> {
          if (!"CLOSED".equals(j.getState())) {
            j.setState("NEEDS_REVIEW");
            j.setMessage(message);
            jobs.saveAndFlush(j);
          }
          return j;
        });
  }

  /**
   * Claims must commit independently before any SDK call, even if a future caller has a
   * transaction.
   */
  private <T> T atomic(org.springframework.transaction.support.TransactionCallback<T> work) {
    var manager = transactions.getTransactionManager();
    if (manager == null) return transactions.execute(work); // test-only transaction adapter
    var own = new TransactionTemplate(manager);
    own.setPropagationBehavior(
        org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return own.execute(work);
  }

  private <T> T locked(String id, Function<CoveredCallCloseJob, T> work) {
    var snapshot = jobs.findById(id).orElseThrow();
    return atomic(
        tx -> {
          brokers.lockForCoveredCall(snapshot.getBrokerId()).orElseThrow();
          var j = jobs.findById(id).orElseThrow();
          refresh(j);
          return work.apply(j);
        });
  }

  private CoveredCallCloseJob lockedByPosition(
      CoveredCallPosition p, Function<CoveredCallCloseJob, CoveredCallCloseJob> work) {
    var j = jobs.findByPositionId(p.getId()).orElseThrow(() -> bad("No combined exit exists"));
    return locked(
        j.getId(),
        x -> {
          var r = work.apply(x);
          jobs.saveAndFlush(r);
          return r;
        });
  }

  private void refresh(Object x) {
    if (em != null) em.refresh(x, LockModeType.PESSIMISTIC_WRITE);
  }

  private void event(Context c, CoveredCallCloseJob j, String name) {
    var record =
        TradeAuditEventEntity.builder()
            .occurredAt(LocalDateTime.ofInstant(clock.instant(), CoveredCallCloseSession.IST))
            .appUserId(j.getUserId())
            .triggerRequestId(c.call().getTriggerRequestId())
            .tradeId(j.getCallTradeId())
            .source(CoveredCallRules.PREFIX + j.getPositionId())
            .symbol(c.p().getSymbol())
            .eventType(name)
            .outcome(j.getState())
            .details(
                "Combined exit "
                    + j.getId()
                    + "; allocated shares="
                    + j.getUnits()
                    + "; call limit="
                    + j.getCallLimit()
                    + "; stock limit="
                    + j.getStockLimit())
            .build();
    if (org.springframework.transaction.support.TransactionSynchronizationManager
        .isSynchronizationActive()) {
      org.springframework.transaction.support.TransactionSynchronizationManager
          .registerSynchronization(
              new org.springframework.transaction.support.TransactionSynchronization() {
                @Override
                public void afterCommit() {
                  audit.record(record);
                }
              });
    } else audit.record(record);
  }

  private Map<String, Object> view(Context c, CoveredCallCloseJob j) {
    var m = new LinkedHashMap<String, Object>();
    m.put("positionId", c.p().getId());
    m.put("symbol", c.p().getSymbol());
    m.put("expiry", c.p().getCallExpiry());
    m.put("strike", c.p().getCallStrike());
    m.put("units", c.p().getUnits());
    m.put("stockCost", c.p().getStockCost());
    m.put("callPremium", c.call().getActualEntryPrice());
    m.put("callTradeStatus", c.call().getStatus());
    m.put("callActualBuyback", closed(c.call()) ? c.call().getExitPrice() : null);
    if (j != null) {
      m.put("id", j.getId());
      m.put("state", j.getState());
      m.put("message", j.getMessage());
      m.put("callInitiallyClosed", j.isCallInitiallyClosed());
      m.put("callStatus", j.getCallStatus());
      m.put("stockStatus", j.getStockStatus());
      m.put("callLimit", j.getCallLimit());
      m.put("stockLimit", j.getStockLimit());
      m.put("callOrderId", j.getCallOrderId());
      m.put("stockOrderId", j.getStockOrderId());
      m.put(
          "callClosed",
          j.getCallFilled() == j.getUnits()
              && "FULLYEXECUTED".equals(j.getCallStatus())
              && closed(c.call()));
      m.put("callFilled", j.getCallFilled());
      m.put("stockFilled", j.getStockFilled());
      m.put("callRemaining", j.getUnits() - j.getCallFilled());
      m.put("stockRemaining", j.getUnits() - j.getStockFilled());
      m.put("callFillPrice", j.getCallFillPrice());
      m.put("stockFillPrice", j.getStockFillPrice());
      m.put(
          "canResume",
          j.getStockClaimedAt() == null
              && ((j.getCallFilled() == j.getUnits()
                      && "FULLYEXECUTED".equals(j.getCallStatus())
                      && Set.of("STOCK_REVIEW_REQUIRED", "PAUSED").contains(j.getState()))
                  || (j.getCallClaimedAt() == null
                      && Set.of("NEEDS_REVIEW", "PAUSED").contains(j.getState()))));
      m.put(
          "canPause",
          j.getStockClaimedAt() == null
              && !Set.of("CLOSED", "NEEDS_REVIEW", "PAUSED").contains(j.getState()));
      var realized = realizedPnl(j);
      m.put("realizedGrossPnl", realized);
      m.put("combinedAtLimits", plannedPnl(j));
      m.put("actualCombinedGrossPnl", "CLOSED".equals(j.getState()) ? realized : null);
    }
    return m;
  }

  private String fingerprint(Context c, CoveredCallCloseJob j, double call, double stock) {
    try {
      String value =
          String.join(
              "|",
              c.p().getId(),
              String.valueOf(c.call().getId()),
              String.valueOf(c.call().getStatus()),
              String.valueOf(c.call().getExitOrderId()),
              String.valueOf(c.call().getExitPrice()),
              String.valueOf(c.p().getUnits()),
              String.valueOf(c.p().getStockCost()),
              String.valueOf(c.call().getActualEntryPrice()),
              j == null ? "new" : j.getId() + ":" + j.getVersion(),
              String.valueOf(call),
              String.valueOf(stock),
              CoveredCallCloseSession.date(clock.instant()).toString());
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static BigDecimal realizedPnl(CoveredCallCloseJob j) {
    var value = BigDecimal.ZERO;
    if (j.getCallFilled() > 0) {
      if (j.getCallFillPrice() == null) return null;
      value =
          BigDecimal.valueOf(j.getCallPremium())
              .subtract(BigDecimal.valueOf(j.getCallFillPrice()))
              .multiply(BigDecimal.valueOf(j.getCallFilled()));
    }
    if (j.getStockFilled() > 0) {
      if (j.getStockCost() == null || j.getStockFillPrice() == null) return null;
      value =
          value.add(
              BigDecimal.valueOf(j.getStockFillPrice())
                  .subtract(BigDecimal.valueOf(j.getStockCost()))
                  .multiply(BigDecimal.valueOf(j.getStockFilled())));
    }
    return value.setScale(2, RoundingMode.HALF_UP);
  }

  private static BigDecimal plannedPnl(CoveredCallCloseJob j) {
    if (j.getStockCost() == null) return null;
    var stock =
        BigDecimal.valueOf(j.getStockLimit())
            .multiply(BigDecimal.valueOf(j.getUnits() - j.getStockFilled()));
    if (j.getStockFilled() > 0)
      stock =
          stock.add(
              BigDecimal.valueOf(j.getStockFillPrice())
                  .multiply(BigDecimal.valueOf(j.getStockFilled())));
    var call =
        BigDecimal.valueOf(j.getCallLimit())
            .multiply(BigDecimal.valueOf(j.getUnits() - j.getCallFilled()));
    if (j.getCallFilled() > 0)
      call =
          call.add(
              BigDecimal.valueOf(j.getCallFillPrice())
                  .multiply(BigDecimal.valueOf(j.getCallFilled())));
    return stock
        .subtract(BigDecimal.valueOf(j.getStockCost()).multiply(BigDecimal.valueOf(j.getUnits())))
        .add(BigDecimal.valueOf(j.getCallPremium()).multiply(BigDecimal.valueOf(j.getUnits())))
        .subtract(call)
        .setScale(2, RoundingMode.HALF_UP);
  }

  private static final class AwaitBrokerPosition extends RuntimeException {}

  private static boolean terminal(String s) {
    return s != null && Set.of("CANCELLED", "CANCELED", "REJECTED", "EXPIRED").contains(s);
  }

  private static boolean closed(TriggeredTradeSetupEntity t) {
    return t.getStatus() == TriggeredTradeStatus.EXITED_SUCCESS
        && positive(t.getExitPrice())
        && t.getExitOrderId() != null
        && t.getExitOrderId().matches("[1-9][0-9]*");
  }

  private static boolean positive(Double p) {
    return p != null && Double.isFinite(p) && p > 0;
  }

  private static BigDecimal money(Double p) {
    return p == null || !Double.isFinite(p)
        ? null
        : BigDecimal.valueOf(p).setScale(2, RoundingMode.HALF_UP);
  }

  private static BigDecimal pnl(
      Double cost, Double stock, Double premium, Double buyback, long units) {
    return cost == null || stock == null || premium == null || buyback == null
        ? null
        : CoveredCallRules.pnl(cost, stock, premium, buyback, units);
  }

  private static ResponseStatusException bad(String s) {
    return new ResponseStatusException(CONFLICT, s);
  }
}
