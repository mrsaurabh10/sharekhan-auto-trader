package org.com.sharekhan.appng;

import java.time.Instant;
import java.util.Optional;
import org.com.sharekhan.auth.AccessTokenPersistenceService;
import org.com.sharekhan.auth.AuthTokenResult;
import org.com.sharekhan.auth.SharekhanAuthProvider;
import org.com.sharekhan.auth.TokenStoreService;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.enums.Broker;
import org.com.sharekhan.onboarding.BrokerConnection;
import org.com.sharekhan.onboarding.BrokerConnectionRepository;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AppNgSharekhanSessionTest {
    private final BrokerCredentialsRepository credentials = mock(BrokerCredentialsRepository.class);
    private final BrokerConnectionRepository connections = mock(BrokerConnectionRepository.class);
    private final TokenStoreService tokens = mock(TokenStoreService.class);
    private final SharekhanAuthProvider auth = mock(SharekhanAuthProvider.class);
    private final AccessTokenPersistenceService persistence = mock(AccessTokenPersistenceService.class);
    private final AppNgSharekhanSession session = new AppNgSharekhanSession(credentials, connections, tokens, auth, persistence);
    private final BrokerCredentialsEntity account = BrokerCredentialsEntity.builder().id(5L).appUserId(2L)
            .brokerName("Sharekhan").customerId(23L).active(true).tradingEnabled(true).build();

    @AfterEach
    void shutdown() {
        session.shutdown();
    }

    @Test
    void expiredSessionReconnectsTheExactAccountAndReusesTheNewSession() {
        var connection = new BrokerConnection();
        connection.setVerifiedUntil(Instant.now().minusSeconds(10));
        when(credentials.findById(5L)).thenReturn(Optional.of(account));
        when(connections.findById(5L)).thenReturn(Optional.of(connection));
        when(auth.loginAndFetchToken(account)).thenReturn(new AuthTokenResult("renewed", 600));
        doAnswer(call -> {
            connection.setVerifiedUntil(call.getArgument(3));
            when(tokens.getSavedTokenInfoForBrokerCredentials(Broker.SHAREKHAN, 5L))
                    .thenReturn(new TokenStoreService.TokenInfo("renewed", "api", 23L, 2L, 5L));
            return null;
        }).when(persistence).replaceTokenForBrokerCredentials(eq("Sharekhan"), eq(5L), eq("renewed"), any());

        assertThat(session.ready(2L, 5L)).isTrue();
        assertThat(session.ready(2L, 5L)).isTrue();
        verify(auth).loginAndFetchToken(account);
    }

    @Test
    void neverReconnectsAnExplicitlyDisconnectedAccount() {
        var connection = new BrokerConnection();
        connection.setVerifiedUntil(Instant.EPOCH);
        when(credentials.findById(5L)).thenReturn(Optional.of(account));
        when(connections.findById(5L)).thenReturn(Optional.of(connection));

        assertThat(session.ready(2L, 5L)).isFalse();
        verifyNoInteractions(auth, persistence);
    }
}
