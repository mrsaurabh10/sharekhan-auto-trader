package org.com.sharekhan.coveredcall;

import jakarta.persistence.*;
import java.time.*;
import lombok.*;

/** Durable approval and actual broker fills for a two-leg inventory liquidation. */
@Entity
@Table(
    name = "covered_call_close_job",
    uniqueConstraints = {
      @UniqueConstraint(columnNames = "position_id"),
      @UniqueConstraint(columnNames = "stock_trade_id")
    },
    indexes = {
      @Index(name = "idx_covered_close_state", columnList = "state"),
      @Index(name = "idx_covered_close_broker", columnList = "broker_id")
    })
@Getter
@Setter
@NoArgsConstructor
public class CoveredCallCloseJob {
  @Id private String id;
  @Version private long version;

  @Column(name = "position_id", nullable = false)
  private String positionId;

  private Long userId;

  @Column(name = "broker_id")
  private Long brokerId;

  private Long callTradeId;

  @Column(name = "stock_trade_id")
  private Long stockTradeId;

  private String requestKey;
  private long units;
  private Double stockCost;
  private Double callPremium;
  private Double callLimit;
  private Double stockLimit;
  private Instant approvedAt;
  private LocalDate approvedDate;
  private Instant callClaimedAt;
  private Instant stockClaimedAt;
  private String callOrderId;
  private String stockOrderId;
  private long callFilled;
  private long stockFilled;
  private Double callFillPrice;
  private Double stockFillPrice;
  private LocalDateTime callFillTime;
  private LocalDateTime stockFillTime;
  private String callStatus;
  private boolean callInitiallyClosed;
  private String stockStatus;
  private String state;

  @Column(length = 1000)
  private String message;
}
