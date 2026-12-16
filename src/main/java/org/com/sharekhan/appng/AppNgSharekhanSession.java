package org.com.sharekhan.appng;

import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.auth.AccessTokenPersistenceService;
import org.com.sharekhan.auth.SharekhanAuthProvider;
import org.com.sharekhan.auth.TokenStoreService;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.enums.Broker;
import org.com.sharekhan.onboarding.BrokerCatalog;
import org.com.sharekhan.onboarding.BrokerConnectionRepository;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
class AppNgSharekhanSession {
    private final BrokerCredentialsRepository credentials;
    private final BrokerConnectionRepository connections;
    private final TokenStoreService tokens;
    private final SharekhanAuthProvider auth;
    private final AccessTokenPersistenceService persistence;
    private final Set<Long> reconnecting = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor reconnectWorkers = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), work -> {
                var thread = new Thread(work, "app-ng-sharekhan-reconnect");
                thread.setDaemon(true);
                return thread;
            });

    boolean ready(Long userId, Long accountId) {
        if (userId == null || accountId == null) return false;
        var account = credentials.findById(accountId).orElse(null);
        if (account == null || !userId.equals(account.getAppUserId())) return false;
        if (!Broker.SHAREKHAN.getDisplayName().equalsIgnoreCase(account.getBrokerName())) return true;
        if (Boolean.FALSE.equals(account.getActive()) || Boolean.FALSE.equals(account.getTradingEnabled())) return false;
        if (hasSession(account)) return true;
        if (!canReconnect(account) || !reconnecting.add(accountId)) return false;
        try {
            return reconnectWorkers.submit(() -> reconnect(account)).get(10, TimeUnit.SECONDS);
        } catch (RejectedExecutionException busy) {
            reconnecting.remove(accountId);
            return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (TimeoutException | ExecutionException unavailable) {
            return false;
        }
    }

    @PreDestroy
    void shutdown() {
        reconnectWorkers.shutdownNow();
    }

    private boolean reconnect(BrokerCredentialsEntity account) {
        Long accountId = account.getId();
        Long userId = account.getAppUserId();
        try {
            if (hasSession(account)) return true;
            var refreshed = auth.loginAndFetchToken(account);
            if (refreshed == null || refreshed.token() == null || refreshed.token().isBlank() || refreshed.expiresIn() <= 60)
                return false;
            var current = credentials.findById(accountId).orElse(null);
            if (current == null || !userId.equals(current.getAppUserId())
                    || !Objects.equals(account.getCustomerId(), current.getCustomerId())
                    || !Broker.SHAREKHAN.getDisplayName().equalsIgnoreCase(current.getBrokerName())
                    || !canReconnect(current)) return false;
            persistence.replaceTokenForBrokerCredentials(Broker.SHAREKHAN.getDisplayName(), accountId, refreshed.token(),
                    Instant.now().plusSeconds(refreshed.expiresIn() - 60));
            return hasSession(current);
        } catch (RuntimeException failed) {
            log.warn("App NG Sharekhan reconnect failed for account {} ({})", accountId, failed.getClass().getSimpleName());
            return false;
        } finally {
            reconnecting.remove(accountId);
        }
    }

    private boolean canReconnect(BrokerCredentialsEntity account) {
        return BrokerCatalog.hasTradingIdentity(account) && Boolean.TRUE.equals(account.getActive())
                && Boolean.TRUE.equals(account.getTradingEnabled()) && verifiedUntil(account).orElse(Instant.EPOCH).isAfter(Instant.EPOCH);
    }

    private boolean hasSession(BrokerCredentialsEntity account) {
        if (!verifiedUntil(account).orElse(Instant.MAX).isAfter(Instant.now())) return false;
        var saved = tokens.getSavedTokenInfoForBrokerCredentials(Broker.SHAREKHAN, account.getId());
        return saved != null && Objects.equals(account.getAppUserId(), saved.getAppUserId())
                && Objects.equals(account.getCustomerId(), saved.getCustomerId())
                && Objects.equals(account.getId(), saved.getBrokerCredentialsId());
    }

    private Optional<Instant> verifiedUntil(BrokerCredentialsEntity account) {
        return connections.findById(account.getId())
                .map(connection -> Objects.requireNonNullElse(connection.getVerifiedUntil(), Instant.EPOCH));
    }
}
