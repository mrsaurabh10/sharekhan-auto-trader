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
}
