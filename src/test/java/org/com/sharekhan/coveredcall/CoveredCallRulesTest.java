package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;

import org.com.sharekhan.dto.TriggerRequest;
import org.junit.jupiter.api.Test;

class CoveredCallRulesTest {
  @Test
  void contractUnitsMustUseExactLotSize() {
    assertThat(CoveredCallRules.units(2, 350)).isEqualTo(700);
    assertThatThrownBy(() -> CoveredCallRules.units(0, 350))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> CoveredCallRules.units(1, 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> CoveredCallRules.units(1001, 350))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void combinedPnlIncludesStockDownsideAndCapsUpside() {
    assertThat(CoveredCallRules.pnl(1000, 950, 20, 0, 500)).isEqualByComparingTo("-15000");
    assertThat(CoveredCallRules.pnl(1000, 1030, 20, 0, 500)).isEqualByComparingTo("25000");
    assertThat(CoveredCallRules.pnl(1000, 1100, 20, 50, 500)).isEqualByComparingTo("35000");
    assertThat(CoveredCallRules.pnl(1000, 1200, 20, 150, 500)).isEqualByComparingTo("35000");
  }

  @Test
  void invalidQuotesAreNeverPnl() {
    assertThatThrownBy(() -> CoveredCallRules.pnl(1000, Double.NaN, 20, 0, 500))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void callerCannotForgeSourceAndAuthorizationAlwaysClears() {
    var r = new TriggerRequest();
    r.setSource("covered-call:abc");
    assertThat(CoveredCallRules.authorized(r)).isFalse();
    assertThatThrownBy(
            () ->
                CoveredCallRules.authorized(
                    r.getSource(),
                    () -> {
                      assertThat(CoveredCallRules.authorized(r)).isTrue();
                      throw new IllegalStateException();
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(CoveredCallRules.authorized(r)).isFalse();
  }
}
