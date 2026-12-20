package org.com.sharekhan.controller;

import lombok.RequiredArgsConstructor;
import org.com.sharekhan.appng.AppNgTrading;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.server.ResponseStatusException;
import org.com.sharekhan.dto.TriggerRequest;
import org.com.sharekhan.entity.TriggerTradeRequestEntity;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.com.sharekhan.repository.TriggerTradeRequestRepository;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.com.sharekhan.service.TradeExecutionService;
import org.com.sharekhan.service.TradingMessageService;
import org.com.sharekhan.service.UserConfigService;
import org.com.sharekhan.enums.Broker;
import org.com.sharekhan.enums.TriggeredTradeStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.ResponseBody;
import org.com.sharekhan.entity.AdminUser;
import org.com.sharekhan.repository.AdminUserRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.core.Authentication;

import java.util.stream.Collectors;
import org.com.sharekhan.entity.AppUser;
import org.com.sharekhan.util.CryptoService;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.com.sharekhan.repository.AppUserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.web.csrf.CsrfToken;
import java.util.Map;
import java.util.HashMap;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Controller
@RequiredArgsConstructor
@RequestMapping("/admin")
public class AdminController {

    private final TriggerTradeRequestRepository requestRepository;
    private final TriggeredTradeSetupRepository setupRepository;
    private final TradeExecutionService tradeExecutionService;
    private final TriggerTradeRequestRepository triggerTradeRequestRepository;
    private final AdminUserRepository adminUserRepository;
    private final PasswordEncoder passwordEncoder;
    private final CryptoService cryptoService;
    private final BrokerCredentialsRepository brokerCredentialsRepository;
    private final AppUserRepository appUserRepository;
    private final PlatformTransactionManager transactionManager;
    private final TradingMessageService tradingMessageService;
    private final UserConfigService userConfigService;

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired(required = false)
    private AppNgTrading appNg;

    @GetMapping("/login")
    public String loginPage(Model model, HttpServletRequest request) {
        // expose CSRF token for the login form
        Object csrf = request.getAttribute("_csrf");
        if (csrf != null) model.addAttribute("_csrf", csrf);
        return "admin-login";
    }

    @GetMapping("/dashboard")
    public String dashboard(@RequestParam(name = "userId", required = false) Long userId, Model model, HttpServletRequest request) {
        // Redirect to the static client-side rendered admin dashboard so the browser performs a fresh GET
        // This avoids internal server forwarding which may stream content and risk truncated chunked responses.
        return "redirect:/admin-dashboard.html";
    }

    @GetMapping("/dashboard-ping")
    @ResponseBody
    public ResponseEntity<?> dashboardPing() {
        return ResponseEntity.ok(java.util.Map.of("status", "ok", "timestamp", java.time.Instant.now().toString()));
    }

    @PostMapping("/trigger/{id}")
    public ResponseEntity<?> triggerForUser(@PathVariable Long id,
                                            @RequestParam(name = "brokerCredentialsId", required = false) Long brokerCredentialsId) {
        var opt = requestRepository.findById(id);
        if (opt.isEmpty()) return ResponseEntity.notFound().build();
        TriggerTradeRequestEntity r = opt.get();

        // If broker credential is explicitly provided by UI, validate and attach it
        if (brokerCredentialsId != null) {
            var bcOpt = brokerCredentialsRepository.findById(brokerCredentialsId);
            if (bcOpt.isEmpty()) {
                return ResponseEntity.badRequest().body(java.util.Map.of(
                        "error", "invalid_broker_credentials_id",
                        "message", "Broker credentials not found: " + brokerCredentialsId
                ));
            }
            BrokerCredentialsEntity bc = bcOpt.get();
            // Optional guard: ensure the credential belongs to the same AppUser as the request (if set)
            if (r.getAppUserId() != null && bc.getAppUserId() != null && !r.getAppUserId().equals(bc.getAppUserId())) {
                return ResponseEntity.badRequest().body(java.util.Map.of(
                        "error", "broker_user_mismatch",
                        "message", "Broker credentials do not belong to this user"
                ));
            }
            try {
                r.setBrokerCredentialsId(brokerCredentialsId);
                requestRepository.save(r);
            } catch (Exception e) {
                // proceed without failing hard; service layer also has a fallback, but inform caller
                return ResponseEntity.status(500).body(java.util.Map.of(
                        "error", "failed_to_attach_broker",
                        "message", e.toString()
                ));
            }
        }

        var executed = tradeExecutionService.executeTradeFromEntity(r, true);
        // If the order was rejected (e.g., broker returned orderId=0), remove the request so it disappears from Trading Requests
        if (executed != null && executed.getStatus() == TriggeredTradeStatus.REJECTED) {
            try {
                requestRepository.delete(r);
            } catch (Exception ignore) {}
            return ResponseEntity.ok(java.util.Map.of(
                    "status", "rejected",
                    "message", "Request removed due to rejection",
                    "reason", executed.getExitReason() != null ? executed.getExitReason() : "Order was rejected"
            ));
        } else if (executed != null) {
             // NEW: If successfully executed (or pending confirmation), delete the request
             try {
                 requestRepository.delete(r);
             } catch (Exception ignore) {}
        }
        return ResponseEntity.ok("triggered");
    }

    @PostMapping("/trigger-all")
    @ResponseBody
    public ResponseEntity<?> triggerForAllUsers(@RequestBody TriggerRequest request,
                                                @RequestParam(required = false) UUID actionId,
                                                @RequestParam(required = false) Integer optionId,
                                                @RequestParam(defaultValue = "0") long revision,
                                                @RequestParam(defaultValue = "false") boolean currentAtm,
                                                @RequestParam(required = false) Long brokerAccountId,
                                                @RequestParam(defaultValue = "false") boolean allSubscribers,
                                                @RequestParam(defaultValue = "false") boolean brokerRouting) {
        if (AppNgTrading.owns(request.getSource())) {
            if (appNg == null || actionId == null || optionId == null || request.getSpotScripCode() == null
                    || request.getQuantity() == null) {
                return ResponseEntity.badRequest().body(Map.of("message", "The app_ng order is missing its exact contract or action ID."));
            }
            try {
                if (!org.com.sharekhan.appng.AppInstrument.of(request.getSpotScripCode()).source.equalsIgnoreCase(request.getSource()))
                    return ResponseEntity.badRequest().body(Map.of("message", "Source does not match the selected instrument."));
                var order = new AppNgTrading.Buy(actionId, request.getSpotScripCode(),
                        optionId, request.getOptionType(), request.getQuantity(), revision > 0, revision,
                        request.getExpiry(), request.getStrikePrice());
                if (allSubscribers) {
                    if (!currentAtm || brokerAccountId != null)
                        return ResponseEntity.badRequest().body(Map.of("message", "Subscriber buys require an ATM ticket without an account override."));
                    return ResponseEntity.ok(brokerRouting ? appNg.buyForSubscribers(order, true) : appNg.buyForSubscribers(order));
                }
                if (brokerRouting) {
                    if (brokerAccountId == null)
                        return ResponseEntity.badRequest().body(Map.of("message", "An explicit broker account is required."));
                    return ResponseEntity.ok(appNg.buyForAccount(order, currentAtm, brokerAccountId, true));
                }
                if (brokerAccountId != null) return ResponseEntity.ok(appNg.buy(order, currentAtm, brokerAccountId));
                return ResponseEntity.ok(currentAtm ? appNg.buy(order, true) : appNg.buy(order));
            } catch (ResponseStatusException rejected) {
                return ResponseEntity.status(rejected.getStatusCode()).body(Map.of("message", rejected.getReason()));
            }
        }
        try {
            tradingMessageService.placeForAllSharekhanCustomers(request);
            return ResponseEntity.ok(java.util.Map.of("status", "triggered", "message", "Request submitted for all active users."));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(java.util.Map.of("error", e.getMessage()));
        }
    }


    @PostMapping("/add-executed-trade")
    @ResponseBody
    public ResponseEntity<?> addExecutedTrade(@RequestBody TriggerRequest request) {
        try {
            TriggeredTradeSetupEntity trade = tradeExecutionService.createExecutedTrade(request);
            return ResponseEntity.ok(trade);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(java.util.Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/update-request/{id}")
    public ResponseEntity<?> adminUpdateRequest(@PathVariable Long id, @RequestBody org.com.sharekhan.dto.UpdateTargetsRequest update) {
        var opt = requestRepository.findById(id);
        if (opt.isEmpty()) return ResponseEntity.notFound().build();
        TriggerTradeRequestEntity r = opt.get();
        boolean changed = false;
        if (update.getStopLoss() != null) { r.setStopLoss(update.getStopLoss()); changed = true; }
        if (update.getTarget1() != null) { r.setTarget1(update.getTarget1()); changed = true; }
        if (update.getTarget2() != null) { r.setTarget2(update.getTarget2()); changed = true; }
        if (update.getTarget3() != null) { r.setTarget3(update.getTarget3()); changed = true; }
        if (update.getQuantity() != null) { r.setQuantity(update.getQuantity()); changed = true; }
        if (update.getIntraday() != null) { r.setIntraday(update.getIntraday()); changed = true; }

        if (update.getUseSpotForEntry() != null) { r.setUseSpotForEntry(update.getUseSpotForEntry()); changed = true; }
        if (update.getUseSpotForSl() != null) { r.setUseSpotForSl(update.getUseSpotForSl()); changed = true; }
        if (update.getUseSpotForTarget() != null) { r.setUseSpotForTarget(update.getUseSpotForTarget()); changed = true; }
        if (update.getUseSpotPrice() != null) { r.setUseSpotPrice(update.getUseSpotPrice()); changed = true; }
        if (update.getSpotScripCode() != null) { r.setSpotScripCode(update.getSpotScripCode()); changed = true; }

        if (changed) {
            requestRepository.save(r);
            return ResponseEntity.ok(r);
        }
        return ResponseEntity.badRequest().body("no changes");
    }

    @PostMapping("/update-execution/{id}")
    public ResponseEntity<?> adminUpdateExecution(@PathVariable Long id, @RequestBody org.com.sharekhan.dto.UpdateTargetsRequest update) {
        var opt = setupRepository.findById(id);
        if (opt.isEmpty()) return ResponseEntity.notFound().build();
        TriggeredTradeSetupEntity t = opt.get();
        boolean changed = false;
        if (update.getStopLoss() != null) { t.setStopLoss(update.getStopLoss()); changed = true; }
        if (update.getTarget1() != null) { t.setTarget1(update.getTarget1()); changed = true; }
        if (update.getTarget2() != null) { t.setTarget2(update.getTarget2()); changed = true; }
        if (update.getTarget3() != null) { t.setTarget3(update.getTarget3()); changed = true; }
        if (update.getIntraday() != null) { t.setIntraday(update.getIntraday()); changed = true; }
        
        if (update.getUseSpotForEntry() != null) { t.setUseSpotForEntry(update.getUseSpotForEntry()); changed = true; }
        if (update.getUseSpotForSl() != null) { t.setUseSpotForSl(update.getUseSpotForSl()); changed = true; }
        if (update.getUseSpotForTarget() != null) { t.setUseSpotForTarget(update.getUseSpotForTarget()); changed = true; }
        if (update.getUseSpotPrice() != null) { t.setUseSpotPrice(update.getUseSpotPrice()); changed = true; }
        if (update.getSpotScripCode() != null) { t.setSpotScripCode(update.getSpotScripCode()); changed = true; }

        if (changed) {
            setupRepository.save(t);
            return ResponseEntity.ok(t);
        }
        return ResponseEntity.badRequest().body("no changes");
    }

    @GetMapping("/users")
    @ResponseBody
    public ResponseEntity<?> getConfiguredUsers() {
        try {
            var list = appUserRepository.findAll().stream().map(u -> {
                Map<String, Object> map = new HashMap<>();
                map.put("id", u.getId());
                map.put("username", u.getUsername());
                map.put("customerId", u.getCustomerId());
                return map;
            }).collect(Collectors.toList());
            return ResponseEntity.ok(list);
        } catch (Exception e) {
            return ResponseEntity.status(500).body(java.util.Map.of("error", "failed to load users", "message", e.toString()));
        }
    }

    // Admin user management endpoints
    @GetMapping("/admin-users")
    @ResponseBody
    public Object listAdminUsers() {
        return adminUserRepository.findAll().stream()
                .map(u -> java.util.Map.of("id", u.getId(), "username", u.getUsername(), "roles", u.getRoles()))
                .collect(Collectors.toList());
    }

    @PostMapping("/admin-users")
    @ResponseBody
    public Object createAdminUser(@RequestBody java.util.Map<String, String> body) {
        String username = body.get("username");
        String password = body.get("password");
        String roles = body.getOrDefault("roles", "ROLE_ADMIN");
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            return ResponseEntity.badRequest().body("username and password required");
        }
        if (adminUserRepository.findByUsername(username).isPresent()) {
            return ResponseEntity.status(409).body("user exists");
        }
        AdminUser u = new AdminUser();
        u.setUsername(username);
        u.setPassword(passwordEncoder.encode(password));
        u.setRoles(roles);
        adminUserRepository.save(u);
        return ResponseEntity.ok(java.util.Map.of("id", u.getId(), "username", u.getUsername()));
    }

    @DeleteMapping("/admin-users/{id}")
    @ResponseBody
    public ResponseEntity<?> deleteAdminUser(@PathVariable Long id) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String current = auth != null ? auth.getName() : null;
        AdminUser u = adminUserRepository.findById(id).orElse(null);
        if (u == null) return ResponseEntity.notFound().build();
        if (u.getUsername().equals(current)) {
            return ResponseEntity.status(403).body("Cannot delete currently logged-in admin");
        }
        adminUserRepository.deleteById(id);
        return ResponseEntity.ok("deleted");
    }

    @PostMapping("/admin-users/{id}/password")
    @ResponseBody
    public ResponseEntity<?> changeAdminPassword(@PathVariable Long id, @RequestBody java.util.Map<String, String> body) {
        String newPw = body.get("password");
        if (newPw == null || newPw.isBlank()) return ResponseEntity.badRequest().body("password required");
        AdminUser u = adminUserRepository.findById(id).orElse(null);
        if (u == null) return ResponseEntity.notFound().build();
        u.setPassword(passwordEncoder.encode(newPw));
        adminUserRepository.save(u);
        return ResponseEntity.ok("updated");
    }

    // Regular app user management using Repository to avoid transaction issues
    @GetMapping("/app-users")
    @ResponseBody
    public ResponseEntity<?> listAppUsers() {
        try {
            var list = appUserRepository.findAll().stream().map(u -> {
                Map<String, Object> map = new HashMap<>();
                map.put("id", u.getId());
                map.put("username", u.getUsername());
                map.put("customerId", u.getCustomerId());
                map.put("notes", u.getNotes());
                map.put("hasPassword", u.getPassword() != null && !u.getPassword().isBlank());
                return map;
            }).collect(Collectors.toList());
            return ResponseEntity.ok(list);
        } catch (Exception e) {
            return ResponseEntity.status(500).body(java.util.Map.of("error", "failed to load app users", "message", e.toString()));
        }
    }

    @PostMapping("/app-users")
    @ResponseBody
    public ResponseEntity<?> createAppUser(@RequestBody java.util.Map<String,Object> body) {
        String username = (String) body.get("username");
        String password = (String) body.get("password");
        Long customerId = body.get("customerId") == null ? null : Long.valueOf(body.get("customerId").toString());
        String notes = (String) body.getOrDefault("notes","");
        if (username==null || username.isBlank()) return ResponseEntity.badRequest().body("username required");
        if (password==null || password.isBlank()) return ResponseEntity.badRequest().body("password required");
        
        AppUser u = new AppUser();
        u.setUsername(username);
        u.setPassword(passwordEncoder.encode(password));
        u.setCustomerId(customerId);
        u.setNotes(notes);

        try {
            if (appUserRepository.findByUsername(username).isPresent()) {
                return ResponseEntity.status(409).body("user exists");
            }
            appUserRepository.save(u);
            return ResponseEntity.ok(java.util.Map.of("id", u.getId(), "username", u.getUsername(), "Id", u.getId()));
        } catch (DataIntegrityViolationException dve) {
            // Try to recover from H2 sequence mismatch
            try {
                new TransactionTemplate(transactionManager).execute(status -> {
                    entityManager.createNativeQuery("ALTER TABLE APP_USER ALTER COLUMN ID RESTART WITH (SELECT coalesce(MAX(ID), 0) + 1 FROM APP_USER)").executeUpdate();
                    return null;
                });
                // Retry save
                appUserRepository.save(u);
                return ResponseEntity.ok(java.util.Map.of("id", u.getId(), "username", u.getUsername(), "Id", u.getId()));
            } catch (Exception retryEx) {
                 return ResponseEntity.status(409).body(java.util.Map.of("error", "User creation failed", "message", "Constraint violation: " + dve.getMessage()));
            }
        } catch (Exception e) {
            return ResponseEntity.status(500).body(java.util.Map.of("error", "failed to create user", "message", e.toString()));
        }
    }

    @PutMapping("/app-users/{id}")
    @ResponseBody
    @Transactional
    public ResponseEntity<?> updateAppUser(@PathVariable Long id, @RequestBody java.util.Map<String,Object> body) {
        AppUser u = entityManager.find(AppUser.class, id);
        if (u == null) return ResponseEntity.notFound().build();
        if (body.containsKey("notes")) u.setNotes((String)body.get("notes"));
        if (body.containsKey("password")) {
            String password = (String) body.get("password");
            if (password != null && !password.isBlank()) {
                u.setPassword(passwordEncoder.encode(password));
            }
        }
        entityManager.merge(u);
        return ResponseEntity.ok("updated");
    }

    @PostMapping("/app-users/{id}/password")
    @ResponseBody
    public ResponseEntity<?> changeAppUserPassword(@PathVariable Long id, @RequestBody java.util.Map<String, String> body) {
        String newPw = body.get("password");
        if (newPw == null || newPw.isBlank()) return ResponseEntity.badRequest().body("password required");
        AppUser u = appUserRepository.findById(id).orElse(null);
        if (u == null) return ResponseEntity.notFound().build();
        u.setPassword(passwordEncoder.encode(newPw));
        appUserRepository.save(u);
        return ResponseEntity.ok("updated");
    }

    @GetMapping("/app-users/{id}/configs")
    @ResponseBody
    public ResponseEntity<?> listAppUserConfigs(@PathVariable Long id) {
        if (!appUserRepository.existsById(id)) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(userConfigService.getConfigs(id));
    }

    @PostMapping("/app-users/{id}/configs")
    @ResponseBody
    public ResponseEntity<?> createAppUserConfig(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        if (!appUserRepository.existsById(id)) return ResponseEntity.notFound().build();
        try {
            return ResponseEntity.ok(userConfigService.createConfig(
                    id,
                    body.get("keyName") == null ? null : String.valueOf(body.get("keyName")),
                    body.get("value") == null ? null : String.valueOf(body.get("value")),
                    !body.containsKey("enabled") || Boolean.parseBoolean(String.valueOf(body.get("enabled")))
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/app-users/{userId}/configs/{configId}")
    @ResponseBody
    public ResponseEntity<?> updateAppUserConfig(@PathVariable Long userId,
                                                  @PathVariable Long configId,
                                                  @RequestBody Map<String, Object> body) {
        if (!appUserRepository.existsById(userId)) return ResponseEntity.notFound().build();
        try {
            return ResponseEntity.ok(userConfigService.updateConfig(
                    userId,
                    configId,
                    body.get("keyName") == null ? null : String.valueOf(body.get("keyName")),
                    body.get("value") == null ? null : String.valueOf(body.get("value")),
                    !body.containsKey("enabled") || Boolean.parseBoolean(String.valueOf(body.get("enabled")))
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/app-users/{id}")
    @ResponseBody
    @Transactional
    public ResponseEntity<?> deleteAppUser(@PathVariable Long id) {
        AppUser u = entityManager.find(AppUser.class, id);
        if (u == null) return ResponseEntity.notFound().build();
        entityManager.remove(u);
        return ResponseEntity.ok("deleted");
    }

    // Broker credentials management for app users
    @GetMapping("/app-users/{userId}/brokers")
    @ResponseBody
    public ResponseEntity<?> listBrokers(@PathVariable Long userId) {
        try {
            // resolve AppUser -> customerId (UI passes AppUser.id)
            AppUser app = entityManager.find(AppUser.class, userId);
            var list = brokerCredentialsRepository.findByAppUserId(userId).stream()
                    .map(b -> {
                        Map<String, Object> row = new java.util.HashMap<>();
                        row.put("id", b.getId());
                        row.put("brokerName", b.getBrokerName());
                        row.put("optionsBrokeragePerOrder", org.com.sharekhan.service.BrokerTradeCostService.perOrder(b));
                        row.put("optionsBrokerageEffectiveFrom", org.com.sharekhan.service.BrokerTradeCostService.effectiveFrom(b));
                        row.put("customerId", b.getCustomerId());
                        row.put("appUserId", b.getAppUserId());
                        row.put("clientCode", b.getClientCode());
                        row.put("hasApiKey", b.getApiKey() != null && !b.getApiKey().isBlank());
                        row.put("active", b.getActive() != null ? b.getActive() : Boolean.FALSE);
                        row.put("tradingEnabled", effectiveTradingEnabled(b));
                        row.put("defaultForOrders", Boolean.TRUE.equals(b.getDefaultForOrders()));
                        return row;
                    }).collect(Collectors.toList());
            return ResponseEntity.ok(list);
        } catch (Exception e) {
            return ResponseEntity.status(500).body(java.util.Map.of("error", "failed to list brokers", "message", e.toString()));
        }
    }

    @PostMapping("/app-users/{userId}/brokers")
    @ResponseBody
    @Transactional
    public ResponseEntity<?> createBrokerForUser(@PathVariable Long userId, @RequestBody java.util.Map<String,Object> body) {
        String brokerName = (String) body.get("brokerName");
        String apiKey = (String) body.get("apiKey");
        String brokerUser = (String) body.get("brokerUsername");
        String brokerPw = (String) body.get("brokerPassword");
        String clientCode = (String) body.get("clientCode");
        String totp = (String) body.get("totpSecret");
        String secret = (String) body.get("secretKey");
        Boolean active = body.containsKey("active") ? Boolean.valueOf(String.valueOf(body.get("active"))) : Boolean.TRUE;
        Boolean tradingEnabled = body.containsKey("tradingEnabled") ? Boolean.valueOf(String.valueOf(body.get("tradingEnabled"))) : null;
        Boolean defaultForOrders = body.containsKey("defaultForOrders") ? Boolean.valueOf(String.valueOf(body.get("defaultForOrders"))) : Boolean.FALSE;
        Long customerId = body.containsKey("customerId") && body.get("customerId") != null ? Long.valueOf(String.valueOf(body.get("customerId"))) : null;
        if (brokerName == null || brokerName.isBlank()) return ResponseEntity.badRequest().body("brokerName required");
        // resolve AppUser id to customerId
        AppUser app = entityManager.find(AppUser.class, userId);
        BrokerCredentialsEntity b = new BrokerCredentialsEntity();
        b.setBrokerName(brokerName);
        b.setAppUserId(userId);
        // set explicit customerId if provided in payload
        if (customerId != null) b.setCustomerId(customerId);
        b.setApiKey(apiKey != null ? cryptoService.encrypt(apiKey) : null);
        b.setBrokerUsername(brokerUser != null ? cryptoService.encrypt(brokerUser) : null);
        b.setBrokerPassword(brokerPw != null ? cryptoService.encrypt(brokerPw) : null);
        b.setClientCode(clientCode != null ? cryptoService.encrypt(clientCode) : null);
        b.setTotpSecret(totp != null ? cryptoService.encrypt(totp) : null);
        b.setSecretKey(secret != null ? cryptoService.encrypt(secret) : null);
        b.setActive(active != null ? active : Boolean.TRUE);
        if (Boolean.TRUE.equals(defaultForOrders) && tradingEnabled == null) {
            tradingEnabled = Boolean.TRUE;
        }
        b.setTradingEnabled(tradingEnabled);
        b.setDefaultForOrders(defaultForOrders);
        if (app != null) b.setAppUserId(app.getId());
        if (Boolean.TRUE.equals(b.getDefaultForOrders())) {
            clearDefaultOrderBrokerForUser(userId, null);
        }
        // if this new broker is marked active, deactivate other brokers for same user+brokerName
        if (b.getActive()) {
            var others = brokerCredentialsRepository.findByAppUserId(userId);
            for (var o : others) {
                if (o.getBrokerName() != null && o.getBrokerName().equalsIgnoreCase(brokerName) && !o.getId().equals(b.getId())) {
                    o.setActive(false);
                    brokerCredentialsRepository.save(o);
                }
            }
        }
        brokerCredentialsRepository.save(b);
        return ResponseEntity.ok(java.util.Map.of("id", b.getId(), "brokerName", b.getBrokerName(), "appUserId", b.getAppUserId()));
    }

    // Note: class-level mapping already has "/admin" prefix.
    // Use relative path here to avoid double "/admin/admin" which caused 404.
    @GetMapping("/brokers/{id}")
    @ResponseBody
    @Transactional(readOnly = true)
    public ResponseEntity<?> getBroker(@PathVariable Long id) {
        var opt = brokerCredentialsRepository.findById(id);
        if (opt.isEmpty()) return ResponseEntity.notFound().build();
        BrokerCredentialsEntity b = opt.get();
        try {
            Map<String, Object> resp = new java.util.HashMap<>();
            resp.put("id", b.getId());
            resp.put("brokerName", b.getBrokerName());
            resp.put("customerId", b.getCustomerId());
            resp.put("appUserId", b.getAppUserId());
            resp.put("active", b.getActive() != null ? b.getActive() : Boolean.FALSE);
            // Decrypt sensitive fields for admin edit prefill (admin area is protected by ROLE_ADMIN)
            resp.put("apiKey", b.getApiKey() != null ? cryptoService.decrypt(b.getApiKey()) : null);
            resp.put("brokerUsername", b.getBrokerUsername() != null ? cryptoService.decrypt(b.getBrokerUsername()) : null);
            resp.put("brokerPassword", b.getBrokerPassword() != null ? cryptoService.decrypt(b.getBrokerPassword()) : null);
            resp.put("clientCode", b.getClientCode() != null ? cryptoService.decrypt(b.getClientCode()) : null);
            resp.put("totpSecret", b.getTotpSecret() != null ? cryptoService.decrypt(b.getTotpSecret()) : null);
            resp.put("secretKey", b.getSecretKey() != null ? cryptoService.decrypt(b.getSecretKey()) : null);
            resp.put("tradingEnabled", effectiveTradingEnabled(b));
            resp.put("defaultForOrders", Boolean.TRUE.equals(b.getDefaultForOrders()));
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            return ResponseEntity.status(500).body(java.util.Map.of("error", "failed to decrypt broker", "message", e.toString()));
        }
    }

    @PutMapping("/brokers/{id}")
    @ResponseBody
    @Transactional
    public ResponseEntity<?> updateBroker(@PathVariable Long id, @RequestBody java.util.Map<String,Object> body) {
        var opt = brokerCredentialsRepository.findById(id);
        if (opt.isEmpty()) return ResponseEntity.notFound().build();
        BrokerCredentialsEntity b = opt.get();
        if (body.containsKey("appUserId")) b.setAppUserId(body.get("appUserId") == null ? null : Long.valueOf(String.valueOf(body.get("appUserId"))));
        if (body.containsKey("brokerName")) b.setBrokerName((String)body.get("brokerName"));
        if (body.containsKey("apiKey")) b.setApiKey(body.get("apiKey") == null ? null : cryptoService.encrypt((String)body.get("apiKey")));
        if (body.containsKey("brokerUsername")) b.setBrokerUsername(body.get("brokerUsername") == null ? null : cryptoService.encrypt((String)body.get("brokerUsername")));
        if (body.containsKey("brokerPassword")) b.setBrokerPassword(body.get("brokerPassword") == null ? null : cryptoService.encrypt((String)body.get("brokerPassword")));
        if (body.containsKey("clientCode")) b.setClientCode(body.get("clientCode") == null ? null : cryptoService.encrypt((String)body.get("clientCode")));
        if (body.containsKey("totpSecret")) b.setTotpSecret(body.get("totpSecret") == null ? null : cryptoService.encrypt((String)body.get("totpSecret")));
        if (body.containsKey("secretKey")) b.setSecretKey(body.get("secretKey") == null ? null : cryptoService.encrypt((String)body.get("secretKey")));
        if (body.containsKey("tradingEnabled")) b.setTradingEnabled(body.get("tradingEnabled") == null ? null : Boolean.valueOf(String.valueOf(body.get("tradingEnabled"))));
        if (body.containsKey("defaultForOrders")) {
            Boolean newDefault = body.get("defaultForOrders") == null ? null : Boolean.valueOf(String.valueOf(body.get("defaultForOrders")));
            if (Boolean.TRUE.equals(newDefault)) {
                clearDefaultOrderBrokerForUser(b.getAppUserId(), b.getId());
                if (b.getTradingEnabled() == null || !b.getTradingEnabled()) {
                    b.setTradingEnabled(true);
                }
            }
            b.setDefaultForOrders(newDefault);
        }
        if (body.containsKey("customerId")) { b.setCustomerId(body.get("customerId") == null ? null : Long.valueOf(String.valueOf(body.get("customerId")))); }
        if (body.containsKey("active")) {
            Boolean newActive = body.get("active") == null ? null : Boolean.valueOf(String.valueOf(body.get("active")));
            if (newActive != null && newActive) {
                // deactivate other brokers for same user and brokerName
                var others = brokerCredentialsRepository.findByAppUserId(b.getAppUserId());
                for (var o : others) {
                    if (o.getBrokerName() != null && o.getBrokerName().equalsIgnoreCase(b.getBrokerName()) && !o.getId().equals(b.getId())) {
                        if (o.getActive() != null && o.getActive()) {
                            o.setActive(false);
                            brokerCredentialsRepository.save(o);
                        }
                    }
                }
            }
            b.setActive(newActive);
        }
        brokerCredentialsRepository.save(b);
        return ResponseEntity.ok("updated");
    }

    private boolean effectiveTradingEnabled(BrokerCredentialsEntity brokerCredentials) {
        if (brokerCredentials == null || Boolean.FALSE.equals(brokerCredentials.getActive())) {
            return false;
        }
        if (brokerCredentials.getTradingEnabled() != null) {
            return brokerCredentials.getTradingEnabled();
        }
        try {
            Broker broker = Broker.fromDisplayName(brokerCredentials.getBrokerName());
            return broker == Broker.SHAREKHAN || broker == Broker.SIMULATOR;
        } catch (Exception e) {
            return false;
        }
    }

    private void clearDefaultOrderBrokerForUser(Long appUserId, Long exceptBrokerCredentialsId) {
        if (appUserId == null) {
            return;
        }
        var others = brokerCredentialsRepository.findByAppUserId(appUserId);
        for (var other : others) {
            if (other == null || !Boolean.TRUE.equals(other.getDefaultForOrders())) {
                continue;
            }
            if (exceptBrokerCredentialsId != null && exceptBrokerCredentialsId.equals(other.getId())) {
                continue;
            }
            other.setDefaultForOrders(false);
            brokerCredentialsRepository.save(other);
        }
    }

    // Same fix as above: keep path relative to class-level "/admin"
    @DeleteMapping("/brokers/{id}")
    @ResponseBody
    @Transactional
    public ResponseEntity<?> deleteBroker(@PathVariable Long id) {
        if (!brokerCredentialsRepository.existsById(id)) return ResponseEntity.notFound().build();
        brokerCredentialsRepository.deleteById(id);
        return ResponseEntity.ok("deleted");
    }

    @GetMapping("/logout")
    public String logoutGet(HttpServletRequest request) {
        try {
            var session = request.getSession(false);
            if (session != null) session.invalidate();
        } catch (Exception ignored) {}
        SecurityContextHolder.clearContext();
        return "redirect:/admin/login?logout";
    }

    @GetMapping("/csrf-token")
    @ResponseBody
    public Map<String, String> csrfToken(HttpServletRequest request) {
        CsrfToken token = (CsrfToken) request.getAttribute("_csrf");
        if (token == null) return Map.of();
        return Map.of("header", token.getHeaderName(), "parameter", token.getParameterName(), "token", token.getToken());
    }

}
