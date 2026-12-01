package org.com.sharekhan.coveredcall;

import java.math.*;
import org.com.sharekhan.dto.TriggerRequest;

public final class CoveredCallRules {
  private CoveredCallRules() {}

  public static final String PREFIX = "covered-call:";
  private static final ThreadLocal<String> AUTHORIZED = new ThreadLocal<>();

  public static boolean owns(String source) {
    return source != null && source.startsWith(PREFIX);
  }

  public static boolean authorized(TriggerRequest r) {
    return owns(r.getSource()) && r.getSource().equals(AUTHORIZED.get());
  }

  public static <T> T authorized(String source, java.util.function.Supplier<T> work) {
    if (AUTHORIZED.get() != null) throw new IllegalStateException("Nested covered call submission");
    AUTHORIZED.set(source);
    try {
      return work.get();
    } finally {
      AUTHORIZED.remove();
    }
  }

  public static long units(int lots, int size) {
    if (lots < 1 || lots > 1000 || size < 1)
      throw new IllegalArgumentException("Choose 1–1000 lots and a valid contract lot size");
    return Math.multiplyExact((long) lots, size);
  }

  public static BigDecimal pnl(
      double cost, double stock, double premium, double buyback, long units) {
    for (double v : new double[] {cost, stock, premium, buyback})
      if (!Double.isFinite(v) || v < 0) throw new IllegalArgumentException("Invalid price");
    return BigDecimal.valueOf(stock)
        .subtract(BigDecimal.valueOf(cost))
        .add(BigDecimal.valueOf(premium))
        .subtract(BigDecimal.valueOf(buyback))
        .multiply(BigDecimal.valueOf(units))
        .setScale(2, RoundingMode.HALF_UP);
  }
}
