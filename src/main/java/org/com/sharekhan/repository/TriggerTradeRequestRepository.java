package org.com.sharekhan.repository;

import org.com.sharekhan.entity.TriggerTradeRequestEntity;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.time.LocalDateTime;

@Repository
public interface TriggerTradeRequestRepository extends JpaRepository<TriggerTradeRequestEntity, Long> {
    java.util.List<TriggerTradeRequestEntity> findTop10BySourceAndSpotScripCodeAndCreatedAtGreaterThanEqualOrderByIdDesc(
            String source, int futureId, java.time.LocalDateTime from);

    java.util.List<TriggerTradeRequestEntity> findTop50BySourceAndStatusAndReasonOrderByIdAsc(
            String source, TriggeredTradeStatus status, String reason);

    java.util.List<TriggerTradeRequestEntity> findBySourceAndStatusIn(String source, java.util.List<TriggeredTradeStatus> statuses);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from TriggerTradeRequestEntity r where r.id=:id")
    Optional<TriggerTradeRequestEntity> findByIdForReconciliation(@Param("id") Long id);

    java.util.List<TriggerTradeRequestEntity> findBySource(String source);

    List<TriggerTradeRequestEntity> findByStrategyRunId(String runId);

    long countByAppUserId(Long appUserId);

    boolean existsByBrokerCredentialsIdAndStatusIn(Long brokerCredentialsId, List<TriggeredTradeStatus> statuses);

    @Modifying
    @Transactional
    @Query("delete from TriggerTradeRequestEntity r where r.id = :id and (:userId is null or r.appUserId = :userId) "
        + "and r.status in :statuses and not exists (select t.id from TriggeredTradeSetupEntity t where t.triggerRequestId = r.id)")
    int deleteUnsubmittedRequest(@Param("id") Long id, @Param("userId") Long userId,
                                @Param("statuses") List<TriggeredTradeStatus> statuses);

    List<TriggerTradeRequestEntity> findByStatus(TriggeredTradeStatus status);

    /** Remove completed-day entry requests only when no broker/run reconciliation needs them. */
    @Modifying
    @Transactional
    @Query("""
            delete from TriggerTradeRequestEntity r
            where (r.createdAt is null or r.createdAt < :cutoff)
              and (r.status is null or r.status not in :unresolvedStatuses)
              and (r.reason is null or (r.reason not like '%UNKNOWN%'
                   and r.reason not like '%UNCONFIRMED%' and r.reason not like '%RECONCILIATION_REQUIRED%'))
              and not exists (select s.id from StrategyRun s
                              where s.id = r.strategyRunId and s.status <> 'CLOSED')
              and not exists (select t.id from TriggeredTradeSetupEntity t
                              where t.triggerRequestId = r.id
                                and (t.status is null or t.status not in :flatStatuses
                                     or t.reason like '%UNKNOWN%' or t.reason like '%UNCONFIRMED%'
                                     or t.reason like '%RECONCILIATION_REQUIRED%'))
              and (r.status is null or r.status <> :executedStatus or exists
                   (select t.id from TriggeredTradeSetupEntity t where t.triggerRequestId = r.id))
            """)
    int deleteCompletedDayRequests(@Param("cutoff") LocalDateTime cutoff,
                                  @Param("unresolvedStatuses") List<TriggeredTradeStatus> unresolvedStatuses,
                                  @Param("flatStatuses") List<TriggeredTradeStatus> flatStatuses,
                                  @Param("executedStatus") TriggeredTradeStatus executedStatus);

    List<TriggerTradeRequestEntity> findByScripCodeAndStatus(Integer scripCode, TriggeredTradeStatus status);

    long countByExchangeAndScripCodeAndStatusIn(String exchange, Integer scripCode,
                                                List<TriggeredTradeStatus> statuses);
    
    List<TriggerTradeRequestEntity> findBySpotScripCodeAndStatus(Integer spotScripCode, TriggeredTradeStatus status);

    List<TriggerTradeRequestEntity>  findTop10ByOrderByIdDesc();

    // app-user-scoped recent requests
    List<TriggerTradeRequestEntity> findTop10ByAppUserIdOrderByIdDesc(Long appUserId);

    @Query(
            value = """
                    SELECT r.*
                    FROM trigger_trade_requests r
                    LEFT JOIN broker_credentials b ON b.id = r.broker_credentials_id
                    WHERE r.app_user_id = :appUserId
                       OR LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                    ORDER BY r.id DESC
                    LIMIT 10
                    """,
            nativeQuery = true
    )
    List<TriggerTradeRequestEntity> findTop10ByAppUserIdOrSimulatorOrderByIdDesc(
            @Param("appUserId") Long appUserId,
            @Param("simulatorBrokerName") String simulatorBrokerName);

    @Query(
            value = """
                    SELECT r.*
                    FROM trigger_trade_requests r
                    LEFT JOIN broker_credentials b ON b.id = r.broker_credentials_id
                    WHERE r.app_user_id = :appUserId
                      AND (b.broker_name IS NULL OR LOWER(b.broker_name) <> LOWER(:simulatorBrokerName))
                    ORDER BY r.id DESC
                    LIMIT 10
                    """,
            nativeQuery = true
    )
    List<TriggerTradeRequestEntity> findTop10ByAppUserIdExcludingSimulatorOrderByIdDesc(
            @Param("appUserId") Long appUserId,
            @Param("simulatorBrokerName") String simulatorBrokerName);

    @Query(
            value = """
                    SELECT r.*
                    FROM trigger_trade_requests r
                    LEFT JOIN broker_credentials b ON b.id = r.broker_credentials_id
                    WHERE LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                    ORDER BY r.id DESC
                    LIMIT 10
                    """,
            nativeQuery = true
    )
    List<TriggerTradeRequestEntity> findTop10BySimulatorOrderByIdDesc(
            @Param("simulatorBrokerName") String simulatorBrokerName);

    @Query(
            value = """
                    SELECT *
                    FROM trigger_trade_requests
                    ORDER BY CASE status
                        WHEN 'PLACED_ORDER_PENDING' THEN 0
                        WHEN 'PLACED_PENDING_CONFIRMATION' THEN 0
                        WHEN 'TRIGGERED' THEN 1
                        WHEN 'REJECTED' THEN 2
                        ELSE 3
                    END, id DESC
                    """,
            countQuery = "SELECT COUNT(*) FROM trigger_trade_requests",
            nativeQuery = true
    )
    Page<TriggerTradeRequestEntity> findRequestsOrderedForDashboard(Pageable pageable);

    @Query(
            value = """
                    SELECT *
                    FROM trigger_trade_requests
                    WHERE app_user_id = :appUserId
                    ORDER BY CASE status
                        WHEN 'PLACED_ORDER_PENDING' THEN 0
                        WHEN 'PLACED_PENDING_CONFIRMATION' THEN 0
                        WHEN 'TRIGGERED' THEN 1
                        WHEN 'REJECTED' THEN 2
                        ELSE 3
                    END, id DESC
                    """,
            countQuery = "SELECT COUNT(*) FROM trigger_trade_requests WHERE app_user_id = :appUserId",
            nativeQuery = true
    )
    Page<TriggerTradeRequestEntity> findRequestsOrderedForDashboardByAppUserId(@Param("appUserId") Long appUserId, Pageable pageable);

    @Query(
            value = """
                    SELECT r.*
                    FROM trigger_trade_requests r
                    LEFT JOIN broker_credentials b ON b.id = r.broker_credentials_id
                    WHERE r.app_user_id = :appUserId
                      AND (b.broker_name IS NULL OR LOWER(b.broker_name) <> LOWER(:simulatorBrokerName))
                    ORDER BY CASE r.status
                        WHEN 'PLACED_ORDER_PENDING' THEN 0
                        WHEN 'PLACED_PENDING_CONFIRMATION' THEN 0
                        WHEN 'TRIGGERED' THEN 1
                        WHEN 'REJECTED' THEN 2
                        ELSE 3
                    END, r.id DESC
                    """,
            countQuery = """
                    SELECT COUNT(*)
                    FROM trigger_trade_requests r
                    LEFT JOIN broker_credentials b ON b.id = r.broker_credentials_id
                    WHERE r.app_user_id = :appUserId
                      AND (b.broker_name IS NULL OR LOWER(b.broker_name) <> LOWER(:simulatorBrokerName))
                    """,
            nativeQuery = true
    )
    Page<TriggerTradeRequestEntity> findRequestsOrderedForDashboardByAppUserIdExcludingSimulator(
            @Param("appUserId") Long appUserId,
            @Param("simulatorBrokerName") String simulatorBrokerName,
            Pageable pageable);

    @Query(
            value = """
                    SELECT r.*
                    FROM trigger_trade_requests r
                    LEFT JOIN broker_credentials b ON b.id = r.broker_credentials_id
                    WHERE r.app_user_id = :appUserId
                       OR LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                    ORDER BY CASE r.status
                        WHEN 'PLACED_ORDER_PENDING' THEN 0
                        WHEN 'PLACED_PENDING_CONFIRMATION' THEN 0
                        WHEN 'TRIGGERED' THEN 1
                        WHEN 'REJECTED' THEN 2
                        ELSE 3
                    END, r.id DESC
                    """,
            countQuery = """
                    SELECT COUNT(*)
                    FROM trigger_trade_requests r
                    LEFT JOIN broker_credentials b ON b.id = r.broker_credentials_id
                    WHERE r.app_user_id = :appUserId
                       OR LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                    """,
            nativeQuery = true
    )
    Page<TriggerTradeRequestEntity> findRequestsOrderedForDashboardByAppUserIdOrSimulator(
            @Param("appUserId") Long appUserId,
            @Param("simulatorBrokerName") String simulatorBrokerName,
            Pageable pageable);

    @Query(
            value = """
                    SELECT r.*
                    FROM trigger_trade_requests r
                    LEFT JOIN broker_credentials b ON b.id = r.broker_credentials_id
                    WHERE LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                    ORDER BY CASE r.status
                        WHEN 'PLACED_ORDER_PENDING' THEN 0
                        WHEN 'PLACED_PENDING_CONFIRMATION' THEN 0
                        WHEN 'TRIGGERED' THEN 1
                        WHEN 'REJECTED' THEN 2
                        ELSE 3
                    END, r.id DESC
                    """,
            countQuery = """
                    SELECT COUNT(*)
                    FROM trigger_trade_requests r
                    LEFT JOIN broker_credentials b ON b.id = r.broker_credentials_id
                    WHERE LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                    """,
            nativeQuery = true
    )
    Page<TriggerTradeRequestEntity> findRequestsOrderedForDashboardBySimulator(
            @Param("simulatorBrokerName") String simulatorBrokerName,
            Pageable pageable);

    @Query("select distinct t.appUserId from TriggerTradeRequestEntity t where t.appUserId is not null")
    List<Long> findDistinctAppUserIds();

    List<TriggerTradeRequestEntity> findBySymbolAndAppUserIdAndStatus(String symbol, Long appUserId, TriggeredTradeStatus status);

    @Query("""
            SELECT count(r)
            FROM TriggerTradeRequestEntity r
            WHERE lower(r.source) = lower(:source)
              AND lower(r.symbol) = lower(:symbol)
              AND lower(coalesce(r.optionType, '')) = lower(:optionType)
              AND r.createdAt >= :dayStart
              AND r.createdAt < :nextDayStart
            """)
    long countBySourceSymbolAndOptionTypeCreatedBetween(@Param("source") String source,
                                                         @Param("symbol") String symbol,
                                                         @Param("optionType") String optionType,
                                                         @Param("dayStart") LocalDateTime dayStart,
                                                         @Param("nextDayStart") LocalDateTime nextDayStart);

    /**
     * A source may emit a repeated call after its prior entry has exited or
     * been rejected.  For daily-single-entry sources, those terminal rows must
     * still block another broker submission for the same Sharekhan master
     * scrip code on the same IST day.
     */
    @Query("""
            SELECT r
            FROM TriggerTradeRequestEntity r
            WHERE lower(r.source) = lower(:source)
              AND r.scripCode = :scripCode
              AND r.appUserId = :appUserId
              AND r.createdAt >= :dayStart
              AND r.createdAt < :nextDayStart
            ORDER BY r.createdAt DESC
            """)
    List<TriggerTradeRequestEntity> findDailySourceInstrumentRequests(
            @Param("source") String source,
            @Param("scripCode") Integer scripCode,
            @Param("appUserId") Long appUserId,
            @Param("dayStart") LocalDateTime dayStart,
            @Param("nextDayStart") LocalDateTime nextDayStart);

    @Query("select r from TriggerTradeRequestEntity r where lower(r.source)=lower(:source) and r.appUserId=:user and r.brokerCredentialsId=:broker and r.createdAt>=:start and r.createdAt<:end")
    List<TriggerTradeRequestEntity> findNaturalGasDailyRequests(@Param("source") String source, @Param("user") Long user,
            @Param("broker") Long broker, @Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    List<TriggerTradeRequestEntity> findBySymbolAndAppUserIdAndStatusIn(String symbol, Long appUserId, List<TriggeredTradeStatus> statuses);

    @Query("select r from TriggerTradeRequestEntity r where lower(r.symbol) = lower(:symbol) and r.status in :statuses")
    List<TriggerTradeRequestEntity> findBySymbolIgnoreCaseAndStatusIn(@Param("symbol") String symbol,
                                                                      @Param("statuses") List<TriggeredTradeStatus> statuses);

    @Query("select r from TriggerTradeRequestEntity r where lower(r.source) = lower(:source) and r.status in :statuses")
    List<TriggerTradeRequestEntity> findBySourceIgnoreCaseAndStatusIn(@Param("source") String source,
                                                                      @Param("statuses") List<TriggeredTradeStatus> statuses);

    // Added for duplicate check
    List<TriggerTradeRequestEntity> findBySymbolAndStrikePriceAndOptionTypeAndAppUserIdAndStatus(String symbol, Double strikePrice, String optionType, Long appUserId, TriggeredTradeStatus status);

    // Stricter claim: only update status when current status equals expectedStatus. Returns 1 when transition succeeded.
    @Modifying
    @Transactional
    @Query(value = "UPDATE trigger_trade_requests SET status = :newStatus WHERE id = :id AND status = :expectedStatus", nativeQuery = true)
    int claimIfStatusEquals(@Param("id") Long id,
                            @Param("expectedStatus") String expectedStatus,
                            @Param("newStatus") String newStatus);

    /**
     * Atomically records the terminal entry outcome with its diagnostic details.
     * Keeping this in the same update as the status transition avoids a second
     * worker replacing the reason for a request it no longer owns.
     */
    @Modifying
    @Transactional
    @Query(value = "UPDATE trigger_trade_requests SET status = :newStatus, reason = :reason, comment = :comment "
            + "WHERE id = :id AND status = :expectedStatus", nativeQuery = true)
    int claimIfStatusEqualsWithOutcome(@Param("id") Long id,
                                       @Param("expectedStatus") String expectedStatus,
                                       @Param("newStatus") String newStatus,
                                       @Param("reason") String reason,
                                       @Param("comment") String comment);

    @Modifying
    @Transactional
    @Query(value = """
            UPDATE trigger_trade_requests SET reason = :next
            WHERE id = :id AND source in ('app_ng','app_nifty','app_banknifty','app_sensex') AND status = 'ENTRY_SUBMITTING' AND reason = :expected
            """, nativeQuery = true)
    int claimAppNgSubmission(@Param("id") long id, @Param("expected") String expected, @Param("next") String next);

    /** Atomically permits exactly one gap-fill re-entry for the original trigger request. */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE trigger_trade_requests
            SET gap_reentry_count = 1,
                opening_rule_reset = true,
                status = 'PLACED_PENDING_CONFIRMATION'
            WHERE id = :id
              AND status = 'TRIGGERED'
              AND gap_protection_enabled = true
              AND (gap_reentry_count IS NULL OR gap_reentry_count = 0)
              AND (source IS NULL OR LOWER(source) <> 'atr-pdh-pdl-strategy')
            """, nativeQuery = true)
    int rearmGapFillOnce(@Param("id") Long id);
}
