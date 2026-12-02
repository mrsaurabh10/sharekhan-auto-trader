package org.com.sharekhan.coveredcall;

import java.time.*;

/** Covered stocks have F&O: cash continuous trading ends before the CAS. No AMO rollover. */
public final class CoveredCallCloseSession {
  public static final ZoneId IST = ZoneId.of("Asia/Kolkata");
  public static final String REASON = "COVERED_CALL_CLOSE_BOTH";

  private CoveredCallCloseSession() {}

  public static boolean open(Instant now) {
    var t = now.atZone(IST);
    return t.getDayOfWeek() != DayOfWeek.SATURDAY
        && t.getDayOfWeek() != DayOfWeek.SUNDAY
        && !t.toLocalTime().isBefore(LocalTime.of(9, 15))
        && t.toLocalTime().isBefore(LocalTime.of(15, 15));
  }

  public static LocalDate date(Instant now) {
    return now.atZone(IST).toLocalDate();
  }

  public static void price(Double price, Double tick) {
    if (price == null
        || !Double.isFinite(price)
        || price <= 0
        || tick == null
        || !Double.isFinite(tick)
        || tick <= 0
        || Math.abs(price / tick - Math.rint(price / tick)) > 1e-6)
      throw new IllegalArgumentException(
          "Enter positive limit prices aligned with the contract tick sizes");
  }
}
