package org.com.sharekhan.coveredcall;

import java.util.*;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CoveredCallRepository extends JpaRepository<CoveredCallPosition, String> {
  List<CoveredCallPosition> findByBrokerIdOrderByCreatedAtDesc(Long brokerId);

  Optional<CoveredCallPosition> findByBrokerIdAndSubmissionKey(Long brokerId, String submissionKey);
}
