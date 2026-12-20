package org.com.sharekhan.repository;

import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.time.LocalDateTime;

@Repository
public interface TriggeredTradeSetupRepository extends JpaRepository<TriggeredTradeSetupEntity, Long> {
    java.util.List<TriggeredTradeSetupEntity> findTop50BySourceAndStatusAndReasonOrderByIdAsc(
            String source, TriggeredTradeStatus status, String reason);

    @Query("""
            select t from TriggeredTradeSetupEntity t
            where t.source in ('app_ng','app_nifty','app_banknifty','app_sensex') and t.appNgLimitId = :limitId and t.appUserId = :userId
              and t.brokerCredentialsId = :accountId and t.scripCode = :contract and t.exitReason = 'APP_NG_SHAREKHAN_LIMIT_MEMBER'
            order by t.id
            """)
    List<TriggeredTradeSetupEntity> findAppNgLimitMembers(@Param("limitId") java.util.UUID limitId,
            @Param("userId") Long userId, @Param("accountId") Long accountId, @Param("contract") Integer contract);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select t from TriggeredTradeSetupEntity t
            where t.source in ('app_ng','app_nifty','app_banknifty','app_sensex') and t.appNgLimitId = :limitId and t.appUserId = :userId
              and t.brokerCredentialsId = :accountId and t.scripCode = :contract
              and (t.id = :anchorId or t.exitReason = 'APP_NG_SHAREKHAN_LIMIT_MEMBER')
            order by t.id
            """)
    List<TriggeredTradeSetupEntity> lockAppNgLimitGroup(@Param("limitId") java.util.UUID limitId,
            @Param("userId") Long userId, @Param("accountId") Long accountId, @Param("contract") Integer contract,
            @Param("anchorId") Long anchorId);

    /** Include closed and partially filled/reconciled entries; an unfilled rejection consumes no setup. */
    @Query("""
        select t from TriggeredTradeSetupEntity t where t.appUserId=:user and t.brokerCredentialsId=:broker
        and upper(t.symbol)=:symbol and lower(t.source) in :sources
        and ((t.entryAt>=:start and t.entryAt<:end)
          or (t.entryAt is null and t.actualEntryPrice>0 and t.triggeredAt>=:start and t.triggeredAt<:end))
        """)
    List<TriggeredTradeSetupEntity> findAdxDailyFilledLegs(@Param("user") Long user,@Param("broker") Long broker,
            @Param("symbol") String symbol,@Param("sources") List<String> sources,
            @Param("start") LocalDateTime start,@Param("end") LocalDateTime end);

    List<TriggeredTradeSetupEntity> findByExecutionSettings_TimeExitGroupIdAndAppUserIdAndBrokerCredentialsId(String groupId,Long user,Long broker);
    List<TriggeredTradeSetupEntity> findByExecutionSettings_TimeExitMinutesIsNotNullAndStatusIn(List<TriggeredTradeStatus> statuses);

    @Query("select count(t) from TriggeredTradeSetupEntity t where lower(t.source)=lower(:source) and t.appUserId=:user and t.brokerCredentialsId=:broker and t.entryAt>=:start and t.entryAt<:end and t.orderId is not null")
    long countNaturalGasDailyEntries(@Param("source") String source, @Param("user") Long user,
            @Param("broker") Long broker, @Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Modifying @Transactional
    @Query(value="UPDATE triggered_trade_setups SET reason='EXIT_RECONCILIATION_REQUIRED',comment=LEFT(CONCAT(COALESCE(comment,''),' | ',:detail),2000) WHERE id=:id AND status IN ('EXECUTED','EXIT_ORDER_PLACED','EXIT_TRIGGERED','TARGET_ORDER_PLACED','EXIT_FAILED')",nativeQuery=true)
    int markExitAttention(@Param("id") Long id,@Param("detail") String detail);
    @Modifying @Transactional
    @Query(value="UPDATE triggered_trade_setups SET reason=NULL WHERE id=:id AND reason IN ('EXIT_RECONCILIATION_REQUIRED','EXIT_BROKER_ORDER_INACTIVE')",nativeQuery=true)
    int clearExitAttention(@Param("id") Long id);

    @Query("""
        select count(t) from TriggeredTradeSetupEntity t where t.brokerCredentialsId=:credential
        and upper(t.exchange)=upper(:exchange) and upper(t.symbol)=upper(:symbol)
        and (t.expiry=:expiry or (t.expiry is null and :expiry is null))
        and (upper(t.optionType)=upper(:option) or (t.optionType is null and :option is null))
        and (t.strikePrice=:strike or (t.strikePrice is null and :strike is null)) and t.status in :statuses
        """)
    long countOpenContract(@Param("credential") Long credential,@Param("exchange") String exchange,
        @Param("symbol") String symbol,@Param("expiry") String expiry,@Param("option") String option,
        @Param("strike") Double strike,@Param("statuses") java.util.Set<TriggeredTradeStatus> statuses);
    /** Latch closure before any quote lookup or broker call; a target worker loses its old-status claim. */
    @Modifying(clearAutomatically=true,flushAutomatically=true) @Transactional
    @Query(value="UPDATE triggered_trade_setups SET exit_reason='MCX_SESSION_CLOSE',status=CASE WHEN status='EXIT_ORDER_PLACED' AND exit_order_id IS NOT NULL AND TRIM(exit_order_id)<>'' THEN status ELSE 'EXIT_TRIGGERED' END,exit_claimed_at=COALESCE(exit_claimed_at,:now) " +
            "WHERE id=:id AND source='strategy:MCX_NATURALGAS_SCALPING' AND status IN ('EXECUTED','TARGET_ORDER_PLACED','EXIT_TRIGGERED','EXIT_ORDER_PLACED','EXIT_FAILED') " +
            "AND (exit_reason IS NULL OR exit_reason<>'MCX_SESSION_CLOSE' OR status IN ('EXECUTED','TARGET_ORDER_PLACED','EXIT_FAILED') OR (status='EXIT_ORDER_PLACED' AND (exit_order_id IS NULL OR TRIM(exit_order_id)='')))",nativeQuery=true)
    int latchNaturalGasSessionClose(@Param("id") Long id,@Param("now") LocalDateTime now);

    List<TriggeredTradeSetupEntity> findByStrategyRunId(String runId);

    List<TriggeredTradeSetupEntity> findBySource(String source);

    /** Permanent covered-call fills survive cleanup of their temporary trigger requests. */
    List<TriggeredTradeSetupEntity> findBySourceAndAppUserIdAndBrokerCredentialsId(
            String source, Long appUserId, Long brokerCredentialsId);

    boolean existsByBrokerCredentialsIdAndStatusIn(Long brokerCredentialsId, java.util.List<TriggeredTradeStatus> statuses);


    List<TriggeredTradeSetupEntity> findByBrokerProductTypeIgnoreCaseAndTriggeredAtBetween(
            String product, LocalDateTime from, LocalDateTime to);

    List<TriggeredTradeSetupEntity> findByStatus(TriggeredTradeStatus status);

    List<TriggeredTradeSetupEntity> findBySourceAndStatusIn(String source,List<TriggeredTradeStatus> statuses);

    List<TriggeredTradeSetupEntity> findByStatusIn(List<TriggeredTradeStatus> statuses);

    List<TriggeredTradeSetupEntity> findByStatusAndExitedAtBetweenOrderByExitedAtAsc(
            TriggeredTradeStatus status, LocalDateTime from, LocalDateTime to);

    List<TriggeredTradeSetupEntity> findByScripCodeAndStatus(Integer scripCode, TriggeredTradeStatus status);

    List<TriggeredTradeSetupEntity> findByScripCodeAndStatusIn(Integer scripCode, List<TriggeredTradeStatus> statuses);

    long countByExchangeAndScripCodeAndStatusIn(String exchange, Integer scripCode,
                                                 List<TriggeredTradeStatus> statuses);

    List<TriggeredTradeSetupEntity> findBySpotScripCodeAndStatus(Integer spotScripCode, TriggeredTradeStatus status);

    List<TriggeredTradeSetupEntity> findBySpotScripCodeAndStatusIn(Integer spotScripCode, List<TriggeredTradeStatus> statuses);

    Optional<TriggeredTradeSetupEntity> findByOrderId(String orderId);

    Optional<TriggeredTradeSetupEntity> findByExitOrderId(String exitOrderId);

    List<TriggeredTradeSetupEntity> findByTriggerRequestId(Long triggerRequestId);

    @Query("""
            SELECT count(t)
            FROM TriggeredTradeSetupEntity t
            WHERE lower(t.source) = lower(:source)
              AND lower(t.symbol) = lower(:symbol)
              AND t.appUserId = :appUserId
              AND t.triggeredAt >= :dayStart
              AND t.triggeredAt < :nextDayStart
            """)
    long countTriggeredForSymbolOnDay(@Param("source") String source,
                                      @Param("symbol") String symbol,
                                      @Param("appUserId") Long appUserId,
                                      @Param("dayStart") LocalDateTime dayStart,
                                      @Param("nextDayStart") LocalDateTime nextDayStart);

    @Query("""
            SELECT t
            FROM TriggeredTradeSetupEntity t
            WHERE lower(t.source) = lower(:source)
              AND lower(t.symbol) = lower(:symbol)
              AND upper(t.optionType) = upper(:optionType)
              AND t.appUserId = :appUserId
              AND t.triggeredAt >= :dayStart
              AND t.triggeredAt < :nextDayStart
            ORDER BY t.triggeredAt DESC
            """)
    List<TriggeredTradeSetupEntity> findTriggeredForSymbolOptionTypeOnDay(
            @Param("source") String source,
            @Param("symbol") String symbol,
            @Param("optionType") String optionType,
            @Param("appUserId") Long appUserId,
            @Param("dayStart") LocalDateTime dayStart,
            @Param("nextDayStart") LocalDateTime nextDayStart);

    List<TriggeredTradeSetupEntity> findByTargetOrderGroupIdAndStatusIn(
            Long targetOrderGroupId, List<TriggeredTradeStatus> statuses);

    List<TriggeredTradeSetupEntity> findByIntradayTrueAndStatus(TriggeredTradeStatus status);

    @Query("""
            SELECT t
            FROM TriggeredTradeSetupEntity t
            WHERE (t.intraday = false OR t.intraday IS NULL)
              AND t.status IN :statuses
            """)
    List<TriggeredTradeSetupEntity> findNonIntradayExitStateTrades(
            @Param("statuses") List<TriggeredTradeStatus> statuses);

    List<TriggeredTradeSetupEntity> findTop10ByOrderByIdDesc();

    // app-user-scoped recent executions
    List<TriggeredTradeSetupEntity> findTop10ByAppUserIdOrderByIdDesc(Long appUserId);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE t.app_user_id = :appUserId
                       OR LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                    ORDER BY t.id DESC
                    LIMIT 10
                    """,
            nativeQuery = true
    )
    List<TriggeredTradeSetupEntity> findTop10ByAppUserIdOrSimulatorOrderByIdDesc(
            @Param("appUserId") Long appUserId,
            @Param("simulatorBrokerName") String simulatorBrokerName);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE t.app_user_id = :appUserId
                      AND (b.broker_name IS NULL OR LOWER(b.broker_name) <> LOWER(:simulatorBrokerName))
                    ORDER BY t.id DESC
                    LIMIT 10
                    """,
            nativeQuery = true
    )
    List<TriggeredTradeSetupEntity> findTop10ByAppUserIdExcludingSimulatorOrderByIdDesc(
            @Param("appUserId") Long appUserId,
            @Param("simulatorBrokerName") String simulatorBrokerName);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                    ORDER BY t.id DESC
                    LIMIT 10
                    """,
            nativeQuery = true
    )
    List<TriggeredTradeSetupEntity> findTop10BySimulatorOrderByIdDesc(
            @Param("simulatorBrokerName") String simulatorBrokerName);

    // Pagination support
    Page<TriggeredTradeSetupEntity> findByAppUserId(Long appUserId, Pageable pageable);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE t.app_user_id = :appUserId
                       OR LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                    ORDER BY CASE WHEN t.entry_at IS NULL THEN 1 ELSE 0 END, t.entry_at DESC, t.id DESC
                    """,
            countQuery = """
                    SELECT COUNT(*)
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE t.app_user_id = :appUserId
                       OR LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                    """,
            nativeQuery = true
    )
    Page<TriggeredTradeSetupEntity> findByAppUserIdOrSimulator(
            @Param("appUserId") Long appUserId,
            @Param("simulatorBrokerName") String simulatorBrokerName,
            Pageable pageable);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE t.app_user_id = :appUserId
                      AND (b.broker_name IS NULL OR LOWER(b.broker_name) <> LOWER(:simulatorBrokerName))
                    ORDER BY CASE WHEN t.entry_at IS NULL THEN 1 ELSE 0 END, t.entry_at DESC, t.id DESC
                    """,
            countQuery = """
                    SELECT COUNT(*)
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE t.app_user_id = :appUserId
                      AND (b.broker_name IS NULL OR LOWER(b.broker_name) <> LOWER(:simulatorBrokerName))
                    """,
            nativeQuery = true
    )
    Page<TriggeredTradeSetupEntity> findByAppUserIdExcludingSimulator(
            @Param("appUserId") Long appUserId,
            @Param("simulatorBrokerName") String simulatorBrokerName,
            Pageable pageable);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                    ORDER BY CASE WHEN t.entry_at IS NULL THEN 1 ELSE 0 END, t.entry_at DESC, t.id DESC
                    """,
            countQuery = """
                    SELECT COUNT(*)
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                    """,
            nativeQuery = true
    )
    Page<TriggeredTradeSetupEntity> findBySimulator(
            @Param("simulatorBrokerName") String simulatorBrokerName,
            Pageable pageable);

    // Pagination support with status filter
    Page<TriggeredTradeSetupEntity> findByStatusIn(List<TriggeredTradeStatus> statuses, Pageable pageable);
    Page<TriggeredTradeSetupEntity> findByAppUserIdAndStatusIn(Long appUserId, List<TriggeredTradeStatus> statuses, Pageable pageable);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE LOWER(TRIM(COALESCE(t.source, ''))) = LOWER(TRIM(:source))
                      AND t.status IN (:statuses)
                      AND (:filterExit = false OR (t.exited_at >= :exitStart AND t.exited_at < :exitEnd))
                      AND (
                            (:scope = 'app-ng-subscribers' AND LOWER(TRIM(t.source)) in ('app_ng','app_nifty','app_banknifty','app_sensex'))
                         OR (:scope = 'simulator' AND LOWER(b.broker_name) = LOWER(:simulatorBrokerName))
                         OR (:scope = 'user' AND t.app_user_id = :appUserId)
                         OR (:scope = 'all' AND (t.app_user_id = :appUserId OR LOWER(b.broker_name) = LOWER(:simulatorBrokerName)))
                         OR (:scope = 'own' AND t.app_user_id = :appUserId
                             AND (b.broker_name IS NULL OR LOWER(b.broker_name) <> LOWER(:simulatorBrokerName)))
                      )
                    ORDER BY CASE WHEN :filterExit THEN t.exited_at END DESC,
                             CASE WHEN t.entry_at IS NULL THEN 1 ELSE 0 END, t.entry_at DESC, t.id DESC
                    """,
            countQuery = """
                    SELECT COUNT(*)
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE LOWER(TRIM(COALESCE(t.source, ''))) = LOWER(TRIM(:source))
                      AND t.status IN (:statuses)
                      AND (:filterExit = false OR (t.exited_at >= :exitStart AND t.exited_at < :exitEnd))
                      AND (
                            (:scope = 'app-ng-subscribers' AND LOWER(TRIM(t.source)) in ('app_ng','app_nifty','app_banknifty','app_sensex'))
                         OR (:scope = 'simulator' AND LOWER(b.broker_name) = LOWER(:simulatorBrokerName))
                         OR (:scope = 'user' AND t.app_user_id = :appUserId)
                         OR (:scope = 'all' AND (t.app_user_id = :appUserId OR LOWER(b.broker_name) = LOWER(:simulatorBrokerName)))
                         OR (:scope = 'own' AND t.app_user_id = :appUserId
                             AND (b.broker_name IS NULL OR LOWER(b.broker_name) <> LOWER(:simulatorBrokerName)))
                      )
                    """,
            nativeQuery = true)
    Page<TriggeredTradeSetupEntity> findBySourceForDashboard(
            @Param("appUserId") Long appUserId,
            @Param("simulatorBrokerName") String simulatorBrokerName,
            @Param("scope") String scope,
            @Param("source") String source,
            @Param("statuses") List<String> statuses,
            @Param("filterExit") boolean filterExit,
            @Param("exitStart") LocalDateTime exitStart,
            @Param("exitEnd") LocalDateTime exitEnd,
            Pageable pageable);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE (t.app_user_id = :appUserId OR LOWER(b.broker_name) = LOWER(:simulatorBrokerName))
                      AND t.status IN (:statuses)
                    ORDER BY CASE WHEN t.entry_at IS NULL THEN 1 ELSE 0 END, t.entry_at DESC, t.id DESC
                    """,
            countQuery = """
                    SELECT COUNT(*)
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE (t.app_user_id = :appUserId OR LOWER(b.broker_name) = LOWER(:simulatorBrokerName))
                      AND t.status IN (:statuses)
                    """,
            nativeQuery = true
    )
    Page<TriggeredTradeSetupEntity> findByAppUserIdOrSimulatorAndStatusIn(
            @Param("appUserId") Long appUserId,
            @Param("simulatorBrokerName") String simulatorBrokerName,
            @Param("statuses") List<String> statuses,
            Pageable pageable);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE t.app_user_id = :appUserId
                      AND (b.broker_name IS NULL OR LOWER(b.broker_name) <> LOWER(:simulatorBrokerName))
                      AND t.status IN (:statuses)
                    ORDER BY CASE WHEN t.entry_at IS NULL THEN 1 ELSE 0 END, t.entry_at DESC, t.id DESC
                    """,
            countQuery = """
                    SELECT COUNT(*)
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE t.app_user_id = :appUserId
                      AND (b.broker_name IS NULL OR LOWER(b.broker_name) <> LOWER(:simulatorBrokerName))
                      AND t.status IN (:statuses)
                    """,
            nativeQuery = true
    )
    Page<TriggeredTradeSetupEntity> findByAppUserIdExcludingSimulatorAndStatusIn(
            @Param("appUserId") Long appUserId,
            @Param("simulatorBrokerName") String simulatorBrokerName,
            @Param("statuses") List<String> statuses,
            Pageable pageable);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                      AND t.status IN (:statuses)
                    ORDER BY CASE WHEN t.entry_at IS NULL THEN 1 ELSE 0 END, t.entry_at DESC, t.id DESC
                    """,
            countQuery = """
                    SELECT COUNT(*)
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                      AND t.status IN (:statuses)
                    """,
            nativeQuery = true
    )
    Page<TriggeredTradeSetupEntity> findBySimulatorAndStatusIn(
            @Param("simulatorBrokerName") String simulatorBrokerName,
            @Param("statuses") List<String> statuses,
            Pageable pageable);


    // Atomically claim the exit flow by setting status and exit_reason only if current status is not already in an exiting/terminal state.
    // Using native SQL to avoid JPQL symbol resolution issues; pass status names (String) for newStatus and forbids.
    @Modifying
    @Transactional
    @Query(value = "UPDATE triggered_trade_setups SET status = :newStatus, exit_reason = :exitReason WHERE id = :id AND status NOT IN (:forbid1, :forbid2, :forbid3)", nativeQuery = true)
    int claimExitIfNotAlready(@Param("id") Long id,
                               @Param("newStatus") String newStatus,
                               @Param("exitReason") String exitReason,
                               @Param("forbid1") String forbid1,
                               @Param("forbid2") String forbid2,
                               @Param("forbid3") String forbid3);

    @Modifying
    @Transactional
    @Query(value = """
            UPDATE triggered_trade_setups SET reason = :next
            WHERE id = :id AND source in ('app_ng','app_nifty','app_banknifty','app_sensex') AND status = 'EXIT_TRIGGERED' AND reason = :expected
              AND exit_order_id IS NULL
            """, nativeQuery = true)
    int claimAppNgExit(@Param("id") long id, @Param("expected") String expected, @Param("next") String next);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(value = """
            UPDATE triggered_trade_setups SET reason = 'APP_NG_LIMIT_CANCEL_QUEUED'
            WHERE id = :id AND source in ('app_ng','app_nifty','app_banknifty','app_sensex') AND status = 'EXIT_ORDER_PLACED'
              AND exit_reason = 'APP_NG_SHAREKHAN_LIMIT' AND exit_order_id = :orderId AND app_ng_limit_id = :limitId
              AND (reason IS NULL OR reason NOT IN ('APP_NG_LIMIT_CANCEL_QUEUED', 'APP_NG_LIMIT_CANCEL_SUBMITTED'))
            """, nativeQuery = true)
    int queueAppNgLimitCancel(@Param("id") long id, @Param("orderId") String orderId, @Param("limitId") java.util.UUID limitId);

    @Modifying
    @Transactional
    @Query(value = """
            UPDATE triggered_trade_setups SET reason = :next
            WHERE id = :id AND source in ('app_ng','app_nifty','app_banknifty','app_sensex') AND status = 'EXIT_ORDER_PLACED'
              AND exit_reason = 'APP_NG_SHAREKHAN_LIMIT' AND exit_order_id = :orderId AND reason = :expected
            """, nativeQuery = true)
    int updateAppNgLimitCancel(@Param("id") long id, @Param("orderId") String orderId,
                             @Param("expected") String expected, @Param("next") String next);

    @Modifying
    @Transactional
    @Query(value = """
            UPDATE triggered_trade_setups SET status = 'EXECUTED', reason = NULL, exit_reason = NULL,
              exit_order_id = NULL, exit_order_placed_at = NULL, exit_claimed_at = NULL,
              app_ng_limit_price = NULL, app_ng_limit_id = NULL
            WHERE id = :id AND source in ('app_ng','app_nifty','app_banknifty','app_sensex') AND status = 'EXIT_ORDER_PLACED'
              AND exit_reason = 'APP_NG_SHAREKHAN_LIMIT' AND exit_order_id = :orderId
            """, nativeQuery = true)
    int releaseInactiveAppNgLimit(@Param("id") long id, @Param("orderId") String orderId);

    // Stricter claim: only update status when current status equals expectedStatus. Returns 1 when transition succeeded.
    @Modifying
    @Transactional
    @Query(value = "UPDATE triggered_trade_setups " +
            "SET status = :newStatus, exit_reason = :exitReason, " +
            "exit_claimed_at = CASE WHEN :newStatus = 'EXIT_TRIGGERED' THEN CURRENT_TIMESTAMP ELSE exit_claimed_at END " +
            "WHERE id = :id AND status = :expectedStatus", nativeQuery = true)
    int claimIfStatusEquals(@Param("id") Long id,
                            @Param("expectedStatus") String expectedStatus,
                            @Param("newStatus") String newStatus,
                            @Param("exitReason") String exitReason);

    @Modifying
    @Transactional
    @Query(value = """
            UPDATE triggered_trade_setups SET status = :status
            WHERE id = :id AND exit_order_id = :orderId
              AND status = 'EXIT_TRIGGERED' AND exit_reason = 'TARGET_HIT'
              AND exited_at IS NULL
            """, nativeQuery = true)
    int transitionClaimedTargetOrder(@Param("id") Long id, @Param("orderId") String orderId,
                                     @Param("status") String status);

    @Modifying
    @Transactional
    @Query(value = "UPDATE triggered_trade_setups SET exit_order_id = :exitOrderId, exit_order_placed_at = :placedAt WHERE id = :id", nativeQuery = true)
    int setExitOrderId(@Param("id") Long id,
                       @Param("exitOrderId") String exitOrderId,
                       @Param("placedAt") java.time.LocalDateTime placedAt);

    /**
     * Releases an inactive exit-order state so that the still-open delivery
     * position resumes normal monitoring on the next market session.
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE triggered_trade_setups
               SET status = 'EXECUTED',
                   exit_order_id = NULL,
                   exit_order_placed_at = NULL,
                   exit_claimed_at = NULL,
                   exit_reason = NULL
             WHERE id = :id
               AND (intraday = false OR intraday IS NULL)
               AND status IN (:statuses)
            """, nativeQuery = true)
    int resetInactiveNonIntradayExitState(@Param("id") Long id,
                                           @Param("statuses") List<String> statuses);

    // Atomically mark trade as exited with exitPrice, exitedAt and pnl to avoid lost-update concurrency
    @Modifying
    @Transactional
    @Query("UPDATE TriggeredTradeSetupEntity t SET t.status = :status, t.exitPrice = :exitPrice, t.exitedAt = :exitedAt  WHERE t.id = :id")
    int markExited(@Param("id") Long id,
                   @Param("status") org.com.sharekhan.enums.TriggeredTradeStatus status,
                   @Param("exitPrice") Double exitPrice,
                   @Param("exitedAt") java.time.LocalDateTime exitedAt);

    // Atomically mark trade as exited with exitPrice, exitedAt and pnl to avoid lost-update concurrency
    @Modifying
    @Transactional
    @Query("UPDATE TriggeredTradeSetupEntity t SET t.status = :status, t.exitPrice = :exitPrice, " +
            "t.exitedAt = :exitedAt, t.pnl = :pnl, t.tradeCost = :tradeCost, " +
            "t.effectivePnl = :effectivePnl WHERE t.id = :id")
    int markExitedWithPNL(@Param("id") Long id,
                          @Param("status") org.com.sharekhan.enums.TriggeredTradeStatus status,
                          @Param("exitPrice") Double exitPrice,
                          @Param("exitedAt") java.time.LocalDateTime exitedAt,
                          @Param("pnl") Double pnl,
                          @Param("tradeCost") Double tradeCost,
                          @Param("effectivePnl") Double effectivePnl);

    @Modifying
    @Transactional
    @Query(value = """
            UPDATE triggered_trade_setups
            SET status = 'EXITED_SUCCESS', exit_price = :price, exited_at = :filledAt,
                pnl = :pnl, trade_cost = :tradeCost, effective_pnl = :effectivePnl
            WHERE id = :id AND broker_credentials_id IS NOT DISTINCT FROM :credentialId AND exit_order_id = :orderId
              AND status IN ('TARGET_ORDER_PLACED', 'EXIT_TRIGGERED', 'EXIT_ORDER_PLACED', 'EXIT_FAILED')
              AND exited_at IS NULL
            """, nativeQuery = true)
    int markSharekhanTargetExited(@Param("id") Long id, @Param("credentialId") Long credentialId,
                                 @Param("orderId") String orderId, @Param("price") Double price,
                                 @Param("filledAt") LocalDateTime filledAt, @Param("pnl") Double pnl,
                                 @Param("tradeCost") Double tradeCost, @Param("effectivePnl") Double effectivePnl);

    @Modifying
    @Transactional
    @Query(value = """
            UPDATE triggered_trade_setups SET stop_loss = :stopLoss, use_spot_for_sl = false
            WHERE id = :id AND target_order_group_id = :groupId
              AND status IN ('EXECUTED', 'TARGET_ORDER_PLACED') AND exited_at IS NULL
            """, nativeQuery = true)
    int updateOpenStagedStop(@Param("id") Long id, @Param("groupId") Long groupId,
                             @Param("stopLoss") Double stopLoss);

    List<TriggeredTradeSetupEntity> findBySymbolAndAppUserIdAndStatus(String symbol, Long appUserId, TriggeredTradeStatus status);

    List<TriggeredTradeSetupEntity> findBySymbolAndAppUserIdAndStatusIn(String symbol, Long appUserId, List<TriggeredTradeStatus> statuses);

    @Query("select t from TriggeredTradeSetupEntity t where lower(t.symbol) = lower(:symbol) and t.status in :statuses")
    List<TriggeredTradeSetupEntity> findBySymbolIgnoreCaseAndStatusIn(@Param("symbol") String symbol,
                                                                      @Param("statuses") List<TriggeredTradeStatus> statuses);

    // Added for duplicate check
    List<TriggeredTradeSetupEntity> findBySymbolAndStrikePriceAndOptionTypeAndAppUserIdAndStatus(String symbol, Double strikePrice, String optionType, Long appUserId, TriggeredTradeStatus status);

    @Query("""
            SELECT t
            FROM TriggeredTradeSetupEntity t
            WHERE LOWER(TRIM(t.source)) = LOWER(:source)
              AND (
                    (t.entryAt IS NOT NULL AND t.entryAt BETWEEN :start AND :end)
                 OR (t.entryAt IS NULL AND t.triggeredAt BETWEEN :start AND :end)
              )
            ORDER BY t.id
            """)
    List<TriggeredTradeSetupEntity> findBySourceForBacktestDate(@Param("source") String source,
                                                                @Param("start") java.time.LocalDateTime start,
                                                                @Param("end") java.time.LocalDateTime end);

    @Query("""
            SELECT t
            FROM TriggeredTradeSetupEntity t
            WHERE LOWER(TRIM(t.source)) = LOWER(:source)
              AND (
                    (t.entryAt IS NOT NULL AND t.entryAt BETWEEN :start AND :end)
                 OR (t.entryAt IS NULL AND t.triggeredAt BETWEEN :start AND :end)
              )
            ORDER BY COALESCE(t.entryAt, t.triggeredAt), t.id
            """)
    List<TriggeredTradeSetupEntity> findBySourceForBacktestRange(@Param("source") String source,
                                                                 @Param("start") java.time.LocalDateTime start,
                                                                 @Param("end") java.time.LocalDateTime end);

    @Query("""
            SELECT t
            FROM TriggeredTradeSetupEntity t
            WHERE (
                    (t.entryAt IS NOT NULL AND t.entryAt BETWEEN :start AND :end)
                 OR (t.entryAt IS NULL AND t.triggeredAt BETWEEN :start AND :end)
              )
            ORDER BY COALESCE(t.entryAt, t.triggeredAt), t.id
            """)
    List<TriggeredTradeSetupEntity> findForBacktestRange(@Param("start") java.time.LocalDateTime start,
                                                         @Param("end") java.time.LocalDateTime end);

    @Query("""
            SELECT t
            FROM TriggeredTradeSetupEntity t
            WHERE (:userId IS NULL OR t.appUserId = :userId)
              AND (:symbol IS NULL OR LOWER(t.symbol) LIKE LOWER(CONCAT('%', :symbol, '%')))
              AND (:source IS NULL OR LOWER(t.source) LIKE LOWER(CONCAT('%', :source, '%')))
              AND (:brokerCredentialsId IS NULL OR t.brokerCredentialsId = :brokerCredentialsId)
              AND (:intraday IS NULL OR t.intraday = :intraday)
            """)
    List<TriggeredTradeSetupEntity> findForAnalytics(@Param("userId") Long userId,
                                                     @Param("symbol") String symbol,
                                                     @Param("source") String source,
                                                     @Param("brokerCredentialsId") Long brokerCredentialsId,
                                                     @Param("intraday") Boolean intraday);

    @Query("""
            SELECT DISTINCT TRIM(t.source)
            FROM TriggeredTradeSetupEntity t
            WHERE (:userId IS NULL OR t.appUserId = :userId)
              AND t.source IS NOT NULL
              AND TRIM(t.source) <> ''
            ORDER BY TRIM(t.source)
            """)
    List<String> findAnalyticsSources(@Param("userId") Long userId);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE (t.app_user_id = :userId OR LOWER(b.broker_name) = LOWER(:simulatorBrokerName))
                      AND (:symbol IS NULL OR LOWER(t.symbol) LIKE LOWER(CONCAT('%', :symbol, '%')))
                      AND (:source IS NULL OR LOWER(t.source) LIKE LOWER(CONCAT('%', :source, '%')))
                      AND (:brokerCredentialsId IS NULL OR t.broker_credentials_id = :brokerCredentialsId)
                      AND (:intraday IS NULL OR t.intraday = :intraday)
                    """,
            nativeQuery = true
    )
    List<TriggeredTradeSetupEntity> findForAnalyticsByUserOrSimulator(@Param("userId") Long userId,
                                                                      @Param("simulatorBrokerName") String simulatorBrokerName,
                                                                      @Param("symbol") String symbol,
                                                                      @Param("source") String source,
                                                                      @Param("brokerCredentialsId") Long brokerCredentialsId,
                                                                      @Param("intraday") Boolean intraday);

    @Query(
            value = """
                    SELECT DISTINCT TRIM(t.source) AS source
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE (t.app_user_id = :userId OR LOWER(b.broker_name) = LOWER(:simulatorBrokerName))
                      AND t.source IS NOT NULL
                      AND TRIM(t.source) <> ''
                    ORDER BY source
                    """,
            nativeQuery = true
    )
    List<String> findAnalyticsSourcesByUserOrSimulator(@Param("userId") Long userId,
                                                       @Param("simulatorBrokerName") String simulatorBrokerName);

    @Query("""
            SELECT DISTINCT TRIM(t.source)
            FROM TriggeredTradeSetupEntity t
            WHERE t.appUserId = :userId
              AND t.source IS NOT NULL
              AND TRIM(t.source) <> ''
            ORDER BY TRIM(t.source)
            """)
    List<String> findAnalyticsSourcesByAppUserId(@Param("userId") Long userId);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE t.app_user_id = :userId
                      AND (b.broker_name IS NULL OR LOWER(b.broker_name) <> LOWER(:simulatorBrokerName))
                      AND (:symbol IS NULL OR LOWER(t.symbol) LIKE LOWER(CONCAT('%', :symbol, '%')))
                      AND (:source IS NULL OR LOWER(t.source) LIKE LOWER(CONCAT('%', :source, '%')))
                      AND (:brokerCredentialsId IS NULL OR t.broker_credentials_id = :brokerCredentialsId)
                      AND (:intraday IS NULL OR t.intraday = :intraday)
                    """,
            nativeQuery = true
    )
    List<TriggeredTradeSetupEntity> findForAnalyticsByUserExcludingSimulator(@Param("userId") Long userId,
                                                                             @Param("simulatorBrokerName") String simulatorBrokerName,
                                                                             @Param("symbol") String symbol,
                                                                             @Param("source") String source,
                                                                             @Param("brokerCredentialsId") Long brokerCredentialsId,
                                                                             @Param("intraday") Boolean intraday);

    @Query(
            value = """
                    SELECT DISTINCT TRIM(t.source) AS source
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE t.app_user_id = :userId
                      AND (b.broker_name IS NULL OR LOWER(b.broker_name) <> LOWER(:simulatorBrokerName))
                      AND t.source IS NOT NULL
                      AND TRIM(t.source) <> ''
                    ORDER BY source
                    """,
            nativeQuery = true
    )
    List<String> findAnalyticsSourcesByUserExcludingSimulator(@Param("userId") Long userId,
                                                              @Param("simulatorBrokerName") String simulatorBrokerName);

    @Query(
            value = """
                    SELECT t.*
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                      AND (:symbol IS NULL OR LOWER(t.symbol) LIKE LOWER(CONCAT('%', :symbol, '%')))
                      AND (:source IS NULL OR LOWER(t.source) LIKE LOWER(CONCAT('%', :source, '%')))
                      AND (:brokerCredentialsId IS NULL OR t.broker_credentials_id = :brokerCredentialsId)
                      AND (:intraday IS NULL OR t.intraday = :intraday)
                    """,
            nativeQuery = true
    )
    List<TriggeredTradeSetupEntity> findForAnalyticsBySimulator(@Param("simulatorBrokerName") String simulatorBrokerName,
                                                                @Param("symbol") String symbol,
                                                                @Param("source") String source,
                                                                @Param("brokerCredentialsId") Long brokerCredentialsId,
                                                                @Param("intraday") Boolean intraday);

    @Query(
            value = """
                    SELECT DISTINCT TRIM(t.source) AS source
                    FROM triggered_trade_setups t
                    LEFT JOIN broker_credentials b ON b.id = t.broker_credentials_id
                    WHERE LOWER(b.broker_name) = LOWER(:simulatorBrokerName)
                      AND t.source IS NOT NULL
                      AND TRIM(t.source) <> ''
                    ORDER BY source
                    """,
            nativeQuery = true
    )
    List<String> findAnalyticsSourcesBySimulator(@Param("simulatorBrokerName") String simulatorBrokerName);
}
