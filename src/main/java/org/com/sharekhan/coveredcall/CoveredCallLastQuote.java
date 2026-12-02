package org.com.sharekhan.coveredcall;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.*;

/** Dated market data only. Restored prices never constitute an executable quote. */
@Entity
@Table(name = "covered_call_last_quote")
@Getter
@Setter
@NoArgsConstructor
public class CoveredCallLastQuote {
  @Id private String id;
  @Version private Long version;

  @Column(name = "instrument_identity", nullable = false, length = 1024)
  private String identity;

  @Column(nullable = false)
  private Double ltp;

  @Column(nullable = false)
  private Instant ltpAt;
}
