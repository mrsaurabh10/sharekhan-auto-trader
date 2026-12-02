package org.com.sharekhan.service;

import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Optional user-owned broker overrides narrow the existing source permission. */
@Service
@RequiredArgsConstructor
public class SourceBrokerPolicy {
    private final UserConfigService configs;

    public boolean allows(Long appUserId, String source, String brokerName) {
        if (source == null || source.isBlank()) return true;
        if (appUserId == null || brokerName == null || brokerName.isBlank()) return false;
        String key = "source_broker." + source.trim().toLowerCase(Locale.ROOT)
                + "." + brokerName.trim().toLowerCase(Locale.ROOT);
        try {
            String value = configs.getConfig(appUserId, key, "true");
            return value != null && switch (value.trim().toLowerCase(Locale.ROOT)) {
                case "true", "1", "yes", "on" -> true;
                default -> false;
            };
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
}
