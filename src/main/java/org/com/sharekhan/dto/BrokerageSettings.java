package org.com.sharekhan.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.service.BrokerTradeCostService;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public record BrokerageSettings(BigDecimal perOrder, LocalDate effectiveFrom) {
    public void applyTo(BrokerCredentialsEntity broker) {
        if (perOrder == null || perOrder.signum() < 0 || perOrder.compareTo(new BigDecimal("10000")) > 0
                || perOrder.stripTrailingZeros().scale() > 2 || effectiveFrom == null
                || effectiveFrom.isBefore(BrokerTradeCostService.OBSERVED_MSTOCK_PLAN_DATE)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Enter brokerage from Rs 0 to Rs 10,000 (up to 2 decimals) and a date on or after 2 December 2026");
        }
        broker.setOptionsBrokeragePerOrder(perOrder);
        broker.setOptionsBrokerageEffectiveFrom(effectiveFrom);
    }
}
