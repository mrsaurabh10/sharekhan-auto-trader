package org.com.sharekhan.auth;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SharekhanSessionExpiryTest {
    private static final Instant ISSUED = Instant.parse("2026-12-16T03:00:18Z");

    @Test
    void usesBrokerExpiryInsteadOfEightHourDefault() {
        var expiry = Instant.parse("2026-12-16T18:29:59Z");
        assertThat(SharekhanAuthProvider.lifetimeSeconds(jwt(expiry), ISSUED)).isEqualTo(55_781);
    }

    @Test
    void rejectsExpiredTokensAndKeepsFallbackForOpaqueTokens() {
        assertThatThrownBy(() -> SharekhanAuthProvider.lifetimeSeconds(jwt(ISSUED.minusSeconds(1)), ISSUED))
                .isInstanceOf(IllegalStateException.class);
        assertThat(SharekhanAuthProvider.lifetimeSeconds("opaque-token", ISSUED)).isEqualTo(28_800);
    }

    private static String jwt(Instant expiry) {
        var payload = "{\"exp\":" + expiry.getEpochSecond() + "}";
        return "header." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".signature";
    }
}
