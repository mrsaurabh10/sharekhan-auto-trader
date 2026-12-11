package org.com.sharekhan.appng;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

import static org.com.sharekhan.enums.TriggeredTradeStatus.EXECUTED;

@Component
@RequiredArgsConstructor
@Slf4j
class AppNgLimitMonitor {
    private final TriggeredTradeSetupRepository trades;
    private final AppNgTrading trading;
    private final AppNgMarket market;

    @Scheduled(fixedDelayString = "${app.app-ng.limit-monitor-ms:1500}")
    void poll() {
        var open = trades.findBySourceAndStatusIn(AppNgTrading.SOURCE, List.of(EXECUTED));
        open.stream().map(TriggeredTradeSetupEntity::getScripCode).filter(Objects::nonNull).distinct().forEach(market::watch);
        open.stream().filter(leg -> leg.getAppNgLimitPrice() != null)
                .map(TriggeredTradeSetupEntity::getSpotScripCode).filter(Objects::nonNull).distinct()
                .forEach(id -> {
                    try {
                        trading.checkLimits(id);
                    } catch (RuntimeException failure) {
                        log.warn("app_ng limit monitor could not process future {}: {}", id, failure.toString());
                    }
                });
    }
}
