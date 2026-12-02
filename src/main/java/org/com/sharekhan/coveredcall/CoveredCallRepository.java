package org.com.sharekhan.coveredcall;

import java.util.*;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CoveredCallRepository extends JpaRepository<CoveredCallPosition, String> {
  List<CoveredCallPosition> findByBrokerIdOrderByCreatedAtDesc(Long brokerId);

  Optional<CoveredCallPosition> findByBrokerIdAndSubmissionKey(Long brokerId, String submissionKey);

  @org.springframework.data.jpa.repository.Modifying
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Query(
      value =
          "UPDATE covered_call_position SET released=true WHERE id=:id AND"
              + " close_stock_pending=false",
      nativeQuery = true)
  int releaseWithoutCombinedExit(@org.springframework.data.repository.query.Param("id") String id);
}
