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
  @Autowired CoveredCallCloseRepository jobs;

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

  @Test
  void combinedExitApprovalAndLegClaimsSurviveReloadAndProtectReservation() {
    var p = new CoveredCallPosition();
    p.setId("combined");
    p.setBrokerId(2L);
    p.setCloseJobId("job");
    p.setCloseStockPending(true);
    positions.saveAndFlush(p);
    var j = new CoveredCallCloseJob();
    j.setId("job");
    j.setPositionId("combined");
    j.setBrokerId(2L);
    j.setUnits(350);
    j.setCallLimit(50d);
    j.setStockLimit(1185d);
    j.setState("CALL_CLAIMED");
    j.setCallClaimedAt(java.time.Instant.now());
    jobs.saveAndFlush(j);
    entityManager.clear();
    var saved = jobs.findByPositionId("combined").orElseThrow();
    assertThat(saved.getCallClaimedAt()).isNotNull();
    assertThat(saved.getUnits()).isEqualTo(350);
    assertThat(saved.getStockLimit()).isEqualTo(1185d);
    assertThat(positions.releaseWithoutCombinedExit("combined")).isZero();
    entityManager.clear();
    assertThat(positions.findById("combined").orElseThrow().isReleased()).isFalse();
  }

  @Test
  void oneDurableExitPerCoveredAllocation() {
    var a = new CoveredCallCloseJob();
    a.setId("a");
    a.setPositionId("one");
    jobs.saveAndFlush(a);
    var b = new CoveredCallCloseJob();
    b.setId("b");
    b.setPositionId("one");
    assertThatThrownBy(() -> jobs.saveAndFlush(b))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
  }

  @Test
  void acquisitionExitLinkCannotBeDuplicatedAcrossAllocations() {
    var a = new CoveredCallCloseJob();
    a.setId("stock-a");
    a.setPositionId("position-a");
    a.setStockTradeId(500L);
    jobs.saveAndFlush(a);
    var b = new CoveredCallCloseJob();
    b.setId("stock-b");
    b.setPositionId("position-b");
    b.setStockTradeId(500L);
    assertThatThrownBy(() -> jobs.saveAndFlush(b))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
  }
}
