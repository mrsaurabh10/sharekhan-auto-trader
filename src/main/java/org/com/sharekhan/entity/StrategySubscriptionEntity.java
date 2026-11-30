package org.com.sharekhan.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "strategy_subscriptions")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StrategySubscriptionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String templateId;

    @Column(nullable = false)
    private String symbol;
    private String exchange;

    private Integer lots;
    @Column(precision = 19, scale = 2)
    private java.math.BigDecimal investmentPerStock;
    @Column(precision = 19, scale = 2)
    private java.math.BigDecimal profitTargetPerLot;
    @Embedded
    private org.com.sharekhan.strategy.run.StrategyRiskSettings riskSettings;
    private Boolean intraday;
    private Long appUserId;
    private Long brokerCredentialsId;
    private String source;

    @Column(nullable = false)
    private String status;

    @Column(length = 4096)
    private String lastMessage;
    private String lastEvaluationStatus;
    private Long generatedTradeRequestId;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private LocalDateTime lastEvaluatedAt;
    private LocalDateTime completedAt;

    @PrePersist
    void prePersist() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    void preUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
