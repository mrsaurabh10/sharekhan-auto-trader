package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;

import java.time.*;
import org.junit.jupiter.api.Test;

class CoveredCallCloseSessionTest {
  Instant at(String local) {
    return LocalDateTime.parse(local).atZone(CoveredCallCloseSession.IST).toInstant();
  }

  @Test
  void cashContinuousBoundaryNeverSilentlyBecomesCasOrAfterMarket() {
    assertThat(CoveredCallCloseSession.open(at("2026-12-02T09:14:59"))).isFalse();
    assertThat(CoveredCallCloseSession.open(at("2026-12-02T09:15:00"))).isTrue();
    assertThat(CoveredCallCloseSession.open(at("2026-12-02T15:14:59"))).isTrue();
    for (String t : new String[] {"15:15:00", "15:25:00", "15:35:00", "15:55:00", "16:00:00"})
      assertThat(CoveredCallCloseSession.open(at("2026-12-02T" + t))).isFalse();
    assertThat(CoveredCallCloseSession.open(at("2026-12-05T10:00:00"))).isFalse();
  }
}
