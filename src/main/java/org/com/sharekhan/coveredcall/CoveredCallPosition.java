package org.com.sharekhan.coveredcall;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.*;

@Entity
@Table(
    name = "covered_call_position",
    uniqueConstraints = @UniqueConstraint(columnNames = {"broker_id", "submission_key"}))
@Getter
@Setter
@NoArgsConstructor
public class CoveredCallPosition {
  @Id private String id;
  private Long userId;

  @Column(name = "broker_id")
  private Long brokerId;

  @Column(name = "submission_key")
  private String submissionKey;

  private Integer stockCode;
  private Integer callCode;
  private String callExpiry;
  private Double callStrike;
  private Integer callLotSize;
  private String symbol;
  private long units;
  private long eligibleBefore;
  private Double stockCost;
  private Double limitPrice;
  private Long requestId;
  private String kind;
  private boolean released;
  private Instant createdAt;
  private String closeJobId;

  @Column(nullable = false, columnDefinition = "boolean default false")
  private boolean closeStockPending;
}
