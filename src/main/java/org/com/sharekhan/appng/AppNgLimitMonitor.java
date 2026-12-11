package org.com.sharekhan.appng;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import static org.com.sharekhan.enums.TriggeredTradeStatus.EXECUTED;

@Component
@RequiredArgsConstructor
@Slf4j
class AppNgLimitMonitor {
    private final TriggeredTradeSetupRepository trades;
    private final AppNgTrading trading;

    @Scheduled(fixedDelayString = "${app.app-ng.limit-monitor-ms:1500}")
    void poll() {
        trades.findBySourceAndStatusAndAppNgLimitPriceIsNotNull(AppNgTrading.SOURCE, EXECUTED).stream()
                .map(TriggeredTradeSetupEntity::getSpotScripCode).filter(java.util.Objects::nonNull).distinct()
                .forEach(id -> {
                    try {
                        trading.checkLimits(id);
                    } catch (RuntimeException failure) {
                        log.warn("app_ng limit monitor could not process future {}: {}", id, failure.toString());
                    }
                });
    }
}
