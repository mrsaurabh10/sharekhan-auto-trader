package org.com.sharekhan.coveredcall;

import static org.assertj.core.api.Assertions.*;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

@DataJpaTest
class CoveredCallPersistenceTest {
  @Autowired CoveredCallRepository positions;
  @Autowired EntityManager entityManager;

  @Test
  void reservationAndUncertainSubmissionSurviveReload() {
    var p = new CoveredCallPosition();
    p.setId("reservation-one");
    p.setBrokerId(2L);
    p.setUserId(3L);
    p.setSubmissionKey("submission-key-one");
    p.setSymbol("POLICYBZR");
    p.setCallCode(22);
    p.setUnits(350);
    p.setRequestId(-1L);
    p.setCreatedAt(java.time.Instant.now());
    positions.saveAndFlush(p);
    entityManager.clear();
    var saved = positions.findByBrokerIdAndSubmissionKey(2L, "submission-key-one").orElseThrow();
    assertThat(saved.getUnits()).isEqualTo(350);
    assertThat(saved.getRequestId()).isEqualTo(-1);
    assertThat(saved.isReleased()).isFalse();
    assertThat(positions.findByBrokerIdOrderByCreatedAtDesc(9L)).isEmpty();
  }

  @Test
  void sameAccountCannotPersistDuplicateSubmissionKey() {
    var a = new CoveredCallPosition();
    a.setId("one");
    a.setBrokerId(2L);
    a.setSubmissionKey("same-key");
    positions.saveAndFlush(a);
    var b = new CoveredCallPosition();
    b.setId("two");
    b.setBrokerId(2L);
    b.setSubmissionKey("same-key");
    assertThatThrownBy(() -> positions.saveAndFlush(b))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
  }
}
