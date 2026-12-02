package org.com.sharekhan.coveredcall;

import java.util.*;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CoveredCallCloseRepository extends JpaRepository<CoveredCallCloseJob, String> {
  Optional<CoveredCallCloseJob> findByPositionId(String positionId);

  List<CoveredCallCloseJob> findByBrokerId(Long brokerId);

  List<CoveredCallCloseJob> findByStateIn(Collection<String> states);
}
