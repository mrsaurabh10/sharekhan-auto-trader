package org.com.sharekhan.coveredcall;

import java.time.LocalDateTime;
import org.com.sharekhan.entity.*;

/** Execution capability; orchestrator never assumes an acknowledgement is a fill. */
public interface CoveredCallCloseOrders {
  final class NotSent extends RuntimeException {
    public NotSent(String message) {
      super(message);
    }
  }

  record Fill(String status, long filled, Double price, LocalDateTime time) {
    public boolean terminal() {
      return java.util.Set.of("CANCELLED", "CANCELED", "REJECTED", "EXPIRED").contains(status);
    }
  }

  String place(
      BrokerCredentialsEntity account,
      ScriptMasterEntity contract,
      boolean buy,
      long units,
      double limit);

  Fill read(
      BrokerCredentialsEntity account,
      ScriptMasterEntity contract,
      boolean buy,
      long units,
      double limit,
      String orderId,
      java.time.LocalDate approvedDate);

  long callNet(BrokerCredentialsEntity account, ScriptMasterEntity contract);
}
