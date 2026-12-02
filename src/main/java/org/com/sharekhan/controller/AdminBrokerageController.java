package org.com.sharekhan.controller;

import lombok.RequiredArgsConstructor;
import org.com.sharekhan.dto.BrokerageSettings;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.com.sharekhan.service.CurrentUserService;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

/** Dedicated estimate settings endpoint: saving a tariff never edits credentials or trading permissions. */
@RestController
@RequiredArgsConstructor
public class AdminBrokerageController {
    private final BrokerCredentialsRepository brokers;
    private final CurrentUserService current;

    @PutMapping("/admin/app-users/{userId}/brokers/{id}/brokerage")
    @Transactional
    public Map<String, String> update(@PathVariable Long userId, @PathVariable Long id,
                                      @RequestBody BrokerageSettings settings) {
        if (!current.isAdmin()) throw new AccessDeniedException("Administrator required");
        var broker = brokers.findById(id).filter(b -> userId.equals(b.getAppUserId()))
                .orElseThrow(() -> new AccessDeniedException("Broker account does not belong to selected user"));
        settings.applyTo(broker);
        brokers.save(broker);
        return Map.of("message", "Option brokerage estimate settings saved");
    }
}
