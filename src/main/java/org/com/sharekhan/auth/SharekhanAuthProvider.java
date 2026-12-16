package org.com.sharekhan.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.SharekhanTokenFetcher;
import org.com.sharekhan.config.SharekhanProperties;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.enums.Broker;
import org.com.sharekhan.util.CryptoService;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class SharekhanAuthProvider implements BrokerAuthProvider {

    private static final ObjectMapper JWT_PAYLOAD = new ObjectMapper();
    private static final long FALLBACK_SECONDS = Duration.ofHours(8).toSeconds();

    private final SharekhanProperties props;
    private final SharekhanTokenFetcher fetcher;
    private final CryptoService cryptoService;

    @Override
    public Broker getBroker() {
        return Broker.SHAREKHAN;
    }

    @Override
    public AuthTokenResult loginAndFetchToken() {
        try {
            String clientCode = props.getClientCode();
            String password = props.getPassword();
            String totpSecret = props.getTotpSecret();
            String apiKey = props.getApiKey();
            String secretKey = props.getSecretKey();

            if (clientCode == null || clientCode.isBlank()) {
                throw new IllegalStateException("Sharekhan client code (app.sharekhan.client-code) not configured");
            }
            if (password == null || password.isBlank()) {
                throw new IllegalStateException("Sharekhan password (app.sharekhan.password) not configured");
            }
            if (totpSecret == null || totpSecret.isBlank()) {
                throw new IllegalStateException("Sharekhan totp secret (app.sharekhan.totp-secret) not configured");
            }
            if (apiKey == null || apiKey.isBlank()) {
                throw new IllegalStateException("Sharekhan api key (app.sharekhan.api-key) not configured");
            }
            if (secretKey == null || secretKey.isBlank()) {
                throw new IllegalStateException("Sharekhan secret key (app.sharekhan.secret-key) not configured");
            }

            String token = fetcher.fetchAccessToken(clientCode, password, totpSecret, apiKey, secretKey);
            if (token == null || token.isBlank()) {
                throw new RuntimeException("Sharekhan token fetcher returned no token");
            }

            return new AuthTokenResult(token, lifetimeSeconds(token, Instant.now()));
        } catch (Exception e) {
            log.error("❌ Sharekhan login failed", e);
            throw new RuntimeException("Sharekhan login failed: " + e.getMessage(), e);
        }
    }

    @Override
    public AuthTokenResult loginAndFetchToken(BrokerCredentialsEntity creds) {
        if (creds == null) throw new IllegalArgumentException("Broker credentials required");
        String clientCode = decryptRequired(creds.getClientCode());
        String password = decryptRequired(creds.getBrokerPassword());
        String totpSecret = decryptRequired(creds.getTotpSecret());
        String apiKey = decryptRequired(creds.getApiKey());
        String secretKey = decryptRequired(creds.getSecretKey());

        try {
            if (clientCode == null || clientCode.isBlank()) {
                throw new IllegalStateException("Sharekhan client code (app.sharekhan.client-code) not configured");
            }
            if (password == null || password.isBlank()) {
                throw new IllegalStateException("Sharekhan password (app.sharekhan.password) not configured");
            }
            if (totpSecret == null || totpSecret.isBlank()) {
                throw new IllegalStateException("Sharekhan totp secret (app.sharekhan.totp-secret) not configured");
            }
            if (apiKey == null || apiKey.isBlank()) {
                throw new IllegalStateException("Sharekhan api key (app.sharekhan.api-key) not configured");
            }
            if (secretKey == null || secretKey.isBlank()) {
                throw new IllegalStateException("Sharekhan secret key (app.sharekhan.secret-key) not configured");
            }

            String token = fetcher.fetchAccessToken(clientCode, password, totpSecret, apiKey, secretKey);
            if (token == null || token.isBlank()) {
                throw new RuntimeException("Sharekhan token fetcher returned no token");
            }

            return new AuthTokenResult(token, lifetimeSeconds(token, Instant.now()));
        } catch (Exception e) {
            log.warn("Sharekhan authentication failed for broker credential {} ({})", creds.getId(), e.getClass().getSimpleName());
            // Browser automation exceptions can contain filled values. Do not retain their text or cause.
            throw new IllegalStateException("Sharekhan authentication failed");
        }
    }
    // Used for scheduling only. Sharekhan still validates the token at the broker.
    static long lifetimeSeconds(String token, Instant now) {
        String[] fragments = token.split("\\.", -1);
        if (fragments.length != 3) return FALLBACK_SECONDS;
        try {
            var expiry = JWT_PAYLOAD.readTree(Base64.getUrlDecoder().decode(fragments[1])).path("exp");
            if (!expiry.isIntegralNumber() || !expiry.canConvertToLong()) return FALLBACK_SECONDS;
            long remaining = expiry.longValue() - now.getEpochSecond();
            if (remaining <= 60) throw new IllegalStateException("Sharekhan returned an expired or expiring token");
            return Math.min(remaining, Duration.ofHours(24).toSeconds());
        } catch (IOException | IllegalArgumentException unreadable) {
            return FALLBACK_SECONDS;
        }
    }

    private String decryptRequired(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Complete all required broker credentials");
        return cryptoService.decrypt(value);
    }
}
