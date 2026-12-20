package org.com.sharekhan.appng;

import org.com.sharekhan.config.SecurityConfig;
import org.com.sharekhan.controller.AdminController;
import org.com.sharekhan.controller.TradeExecutionController;
import org.com.sharekhan.repository.AdminUserRepository;
import org.com.sharekhan.repository.AppUserRepository;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.com.sharekhan.repository.TriggerTradeRequestRepository;
import org.com.sharekhan.repository.TriggeredTradeSetupRepository;
import org.com.sharekhan.service.*;
import org.com.sharekhan.util.CryptoService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest({AppNgController.class, AdminController.class, TradeExecutionController.class})
@Import(SecurityConfig.class)
@TestPropertySource(properties = "app.app-ng.remember-key=local-test-signing-key")
class AppNgSecurityTest {
    private static final String ID = "ad21a9d4-e1a9-4b59-91a3-475a94405b03";
    private static final String TRIGGER = "/admin/trigger-all?actionId=" + ID + "&optionId=2";
    private static final String CLOSE = "/api/trades/square-off/8?actionId=" + ID;
    private static final String BUY = """
            {"source":"app_ng","spotScripCode":1,"optionType":"CE","quantity":1}
            """;

    @Autowired MockMvc mvc;
    @Autowired PasswordEncoder encoder;
    @MockBean AppNgMarket market;
    @MockBean AppNgTrading trading;
    @MockBean AdminUserDetailsService users;
    @MockBean TriggerTradeRequestRepository requests;
    @MockBean TriggeredTradeSetupRepository trades;
    @MockBean AdminUserRepository adminUsers;
    @MockBean AppUserRepository appUsers;
    @MockBean BrokerCredentialsRepository credentials;
    @MockBean TradeExecutionService execution;
    @MockBean TradingMessageService messages;
    @MockBean UserConfigService configs;
    @MockBean CurrentUserService currentUser;
    @MockBean PriceTriggerService priceTriggers;
    @MockBean AtrPreviousDayTradeLevelService atr;
    @MockBean PlatformTransactionManager transactions;
    @MockBean jakarta.persistence.EntityManagerFactory entityManagers;
    @MockBean CryptoService crypto;

    @Test
    void instrumentListAndOrdersRequireMatchingAdminSource() throws Exception {
        mvc.perform(get("/api/trades/app-ng/instruments")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/trades/app-ng/instruments").with(user("reader").roles("USER")))
                .andExpect(status().isForbidden());
        mvc.perform(post(TRIGGER).with(user("operator").roles("ADMIN")).with(csrf())
                .contentType("application/json").content(BUY.replace("app_ng","app_sensex")))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(trading, messages);
    }

    @Test
    void onlyAdminCanUseThePilotAndMutationsNeedCsrf() throws Exception {
        mvc.perform(get("/api/trades/app-ng/screen/1")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/trades/app-ng/screen/1").with(user("follower").roles("USER")))
                .andExpect(status().isForbidden());
        mvc.perform(post(TRIGGER).with(user("operator").roles("ADMIN")).contentType("application/json").content(BUY))
                .andExpect(status().isForbidden());
        mvc.perform(post(CLOSE).with(user("operator").roles("ADMIN"))).andExpect(status().isForbidden());
        mvc.perform(post(CLOSE).with(user("follower").roles("USER")).with(csrf()))
                .andExpect(status().isForbidden());
        verifyNoInteractions(trading);
    }

    @Test
    void appRememberCookieRestoresAnAdminSessionAndPasswordChangeInvalidatesIt() throws Exception {
        String hash = encoder.encode("fixture");
        when(users.loadUserByUsername("operator")).thenAnswer(call -> User.withUsername("operator")
                .password(hash).roles("ADMIN").build());
        var login = mvc.perform(post("/login").secure(true).with(csrf())
                        .param("username", "operator").param("password", "fixture").param("app-ng-remember", "true"))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/admin/dashboard"))
                .andExpect(cookie().secure("app-ng-remember", true))
                .andExpect(cookie().httpOnly("app-ng-remember", true)).andReturn();
        var token = login.getResponse().getCookie("app-ng-remember");
        mvc.perform(get("/api/trades/app-ng/screen/1").secure(true).cookie(token)).andExpect(status().isOk());
        when(users.loadUserByUsername("operator")).thenReturn(User.withUsername("operator")
                .password(encoder.encode("changed")).roles("ADMIN").build());
        mvc.perform(get("/api/trades/app-ng/screen/1").secure(true).cookie(token)).andExpect(status().isUnauthorized());
    }

    @Test
    void quickAtmUsesExplicitSubscriberRoute() throws Exception {
        when(trading.buyForSubscribers(any())).thenReturn(new AppNgTrading.Result("ATM buy filled in 2 Simulator accounts"));
        mvc.perform(post(TRIGGER + "&allSubscribers=true&currentAtm=true").with(user("operator").roles("ADMIN")).with(csrf())
                        .contentType("application/json").content(BUY))
                .andExpect(status().isOk()).andExpect(jsonPath("$.message").value("ATM buy filled in 2 Simulator accounts"));
        mvc.perform(post(TRIGGER + "&allSubscribers=true&currentAtm=true&brokerAccountId=42")
                        .with(user("operator").roles("ADMIN")).with(csrf()).contentType("application/json").content(BUY))
                .andExpect(status().isBadRequest());
        verify(trading).buyForSubscribers(new AppNgTrading.Buy(UUID.fromString(ID), 1, 2, "CE", 1, false, 0));
    }

    @Test
    void existingSignedInTriggerAndSquareOffDispatchAppNgAndPreserveSharekhanRouting() throws Exception {
        when(trading.buy(any())).thenThrow(new ResponseStatusException(CONFLICT, "ATM moved. Review the updated strike."));
        mvc.perform(post(TRIGGER).with(user("operator").roles("ADMIN")).with(csrf())
                        .contentType("application/json").content(BUY))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("ATM moved. Review the updated strike."));
        verify(trading).buy(new AppNgTrading.Buy(UUID.fromString(ID), 1, 2, "CE", 1, false, 0));

        when(currentUser.isAdmin()).thenReturn(true);
        when(trading.squareOff(8, UUID.fromString(ID), 15.50, null, false))
                .thenReturn(new AppNgTrading.Result("Sell limit working"));
        mvc.perform(post(CLOSE + "&price=15.50").with(user("operator").roles("ADMIN")).with(csrf()))
                .andExpect(status().isOk()).andExpect(content().string("Sell limit working"));
        mvc.perform(post("/admin/trigger-all").with(user("operator").roles("ADMIN")).with(csrf())
                        .contentType("application/json").content("{\"source\":\"Sharekhan\"}"))
                .andExpect(status().isOk());
        verify(messages).placeForAllSharekhanCustomers(argThat(request -> "Sharekhan".equals(request.getSource())));
    }
}
