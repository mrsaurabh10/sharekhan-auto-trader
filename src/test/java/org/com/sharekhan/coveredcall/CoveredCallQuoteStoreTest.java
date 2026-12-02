package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;

import jakarta.persistence.EntityManager;
import java.time.Instant;
import org.com.sharekhan.entity.ScriptMasterEntity;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

@DataJpaTest
@Import(CoveredCallQuoteStore.class)
class CoveredCallQuoteStoreTest {
  @Autowired CoveredCallQuoteStore store;
  @Autowired EntityManager em;

  @Test
  void lastVerifiedPriceSurvivesReloadWithoutCrossingContractOrMovingBackwards() {
    var script =
        ScriptMasterEntity.builder()
            .scripCode(143059)
            .exchange("NF")
            .instrumentType("OS")
            .tradingSymbol("POLICYBZR")
            .expiry("29/12/2026")
            .strikePrice(1200d)
            .optionType("CE")
            .lotSize(350)
            .build();
    var at = Instant.now().minusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    store.remember(script, 63.55, at);
    em.clear();
    var saved = store.read(script).orElseThrow();
    assertThat(saved.getLtp()).isEqualTo(63.55);
    assertThat(saved.getLtpAt()).isEqualTo(at);
    store.remember(script, 1, at.minusSeconds(1));
    em.clear();
    assertThat(store.read(script).orElseThrow().getLtp()).isEqualTo(63.55);
    store.remember(script, 64, at.plusSeconds(1));
    em.clear();
    assertThat(store.read(script).orElseThrow().getLtp()).isEqualTo(64);
    script.setStrikePrice(1180d);
    assertThat(store.read(script)).isEmpty();
    script.setStrikePrice(1200d);
    script.setExpiry("26/01/2027");
    assertThat(store.read(script)).isEmpty();
  }
}
