package org.com.sharekhan.coveredcall;

import java.util.*;
import lombok.RequiredArgsConstructor;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.exception.EntryNotReadyException;
import org.com.sharekhan.onboarding.UserTradingAccess;
import org.com.sharekhan.repository.*;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class CoveredCallGuard {
  private final CoveredCallRepository positions;
  private final BrokerCredentialsRepository brokers;
  private final CoveredCallHoldings holdings;
  private final UserTradingAccess access;
  private final CoveredCallExposure exposure;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  private CoveredCallCloseOrders closeOrders;

  public CoveredCallPosition position(TriggeredTradeSetupEntity trade) {
    if (!CoveredCallRules.owns(trade.getSource()))
      throw new EntryNotReadyException("Missing covered call ownership");
    var p =
        positions
            .findById(trade.getSource().substring(CoveredCallRules.PREFIX.length()))
            .orElseThrow(() -> new EntryNotReadyException("Missing covered call reservation"));
    if (p.isReleased()
        || !Objects.equals(p.getBrokerId(), trade.getBrokerCredentialsId())
        || !Objects.equals(p.getUserId(), trade.getAppUserId())
        || !Objects.equals(p.getUnits(), trade.getQuantity())
        || !Objects.equals(
            "SELL_CALL".equals(p.getKind()) ? p.getCallCode() : p.getStockCode(),
            trade.getScripCode())
        || !Objects.equals(p.getSymbol(), trade.getSymbol())
        || !Objects.equals("SELL_CALL".equals(p.getKind()) ? "SELL" : "BUY", trade.getEntryAction())
        || !Boolean.FALSE.equals(trade.getIntraday())
        || !Objects.equals(p.getLimitPrice(), trade.getEntryPrice()))
      throw new EntryNotReadyException("Covered call order does not match its reservation");
    if ("SELL_CALL".equals(p.getKind())
        && (!Objects.equals(p.getCallExpiry(), trade.getExpiry())
            || !Objects.equals(p.getCallStrike(), trade.getStrikePrice())
            || !"CE".equals(trade.getOptionType())
            || !"NF".equals(trade.getExchange())))
      throw new EntryNotReadyException("Covered call contract has changed since reservation");
    access.requireReady(p.getUserId(), p.getBrokerId());
    if ("SELL_CALL".equals(p.getKind())) {
      var broker = brokers.findById(p.getBrokerId()).orElseThrow();
      exposure.verify(broker, p.getSymbol());
      long eligible =
          holdings.load(broker).stream()
              .filter(h -> h.symbol().equals(p.getSymbol()))
              .mapToLong(CoveredCallHoldings.Holding::eligible)
              .findFirst()
              .orElse(0);
      long reserved =
          positions.findByBrokerIdOrderByCreatedAtDesc(p.getBrokerId()).stream()
              .filter(
                  x ->
                      !x.isReleased()
                          && "SELL_CALL".equals(x.getKind())
                          && x.getSymbol().equals(p.getSymbol()))
              .mapToLong(CoveredCallPosition::getUnits)
              .sum();
      if (eligible < reserved)
        throw new EntryNotReadyException(
            "Holdings no longer cover the reserved calls; no sell order submitted");
    }
    return p;
  }

  /** Generic square-off must not compete with a durable combined exit or sell allocated cover. */
  public void exitAllowed(TriggeredTradeSetupEntity trade) {
    if (!CoveredCallRules.owns(trade.getSource())) return;
    var p =
        positions
            .findById(trade.getSource().substring(CoveredCallRules.PREFIX.length()))
            .orElseThrow();
    if (!Objects.equals(p.getBrokerId(), trade.getBrokerCredentialsId())
        || !Objects.equals(p.getUserId(), trade.getAppUserId()))
      throw new IllegalStateException("Covered exit account mismatch");
    if (p.isCloseStockPending() || CoveredCallCloseSession.REASON.equals(trade.getExitReason()))
      throw new IllegalStateException(
          "Combined exit controls this order; review its existing leg status");
    if (trade.getStatus() == org.com.sharekhan.enums.TriggeredTradeStatus.EXITED_SUCCESS)
      throw new IllegalStateException("Trade is already fully closed; no new order submitted");
    if ("SELL_CALL".equals(p.getKind())
        && trade.getStatus() == org.com.sharekhan.enums.TriggeredTradeStatus.EXECUTED
        && trade.getExitOrderId() == null
        && closeOrders != null) {
      var b = brokers.findById(p.getBrokerId()).orElseThrow();
      var c =
          ScriptMasterEntity.builder()
              .scripCode(p.getCallCode())
              .exchange("NF")
              .tradingSymbol(p.getSymbol())
              .expiry(p.getCallExpiry())
              .optionType("CE")
              .strikePrice(p.getCallStrike())
              .build();
      if (closeOrders.callNet(b, c) > -trade.getQuantity())
        throw new IllegalStateException(
            "Broker no longer shows the full short call; no buyback submitted");
    }
    if ("BUY_STOCK".equals(p.getKind())) {
      var b = brokers.findById(p.getBrokerId()).orElseThrow();
      long eligible =
          holdings.load(b).stream()
              .filter(h -> p.getSymbol().equals(h.symbol()))
              .mapToLong(CoveredCallHoldings.Holding::eligible)
              .findFirst()
              .orElse(0);
      long reserved =
          positions.findByBrokerIdOrderByCreatedAtDesc(p.getBrokerId()).stream()
              .filter(
                  x ->
                      !x.isReleased()
                          && "SELL_CALL".equals(x.getKind())
                          && p.getSymbol().equals(x.getSymbol()))
              .mapToLong(CoveredCallPosition::getUnits)
              .sum();
      if (trade.getQuantity() == null || eligible - reserved < trade.getQuantity())
        throw new IllegalStateException(
            "Stock shares are unavailable or allocated to open calls; close the covered call"
                + " first");
    }
  }
}
