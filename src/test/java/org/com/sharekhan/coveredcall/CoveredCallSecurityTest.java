package org.com.sharekhan.coveredcall;

import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.com.sharekhan.config.SecurityConfig;
import org.com.sharekhan.service.AdminUserDetailsService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(CoveredCallController.class)
@Import(SecurityConfig.class)
class CoveredCallSecurityTest {
  @Autowired MockMvc mvc;
  @MockBean CoveredCallService service;
  @MockBean CoveredCallQuotes quotes;
  @MockBean CoveredCallCloseService closeService;
  @MockBean AdminUserDetailsService users;

  @Test
  void pageRendersForBothRoles() throws Exception {
    for (var role : new String[] {"USER", "ADMIN"})
      mvc.perform(get("/covered-call").with(user("viewer").roles(role)))
          .andExpect(status().isOk())
          .andExpect(view().name("covered-call"))
          .andExpect(content().string(org.hamcrest.Matchers.containsString("Buy missing shares")));
    verifyNoInteractions(service);
  }

  @Test
  void anonymousAndOtherRolesCannotReadAccounts() throws Exception {
    mvc.perform(get("/api/covered-calls/accounts")).andExpect(status().isUnauthorized());
    mvc.perform(get("/api/covered-calls/accounts").with(user("other").roles("OTHER")))
        .andExpect(status().isForbidden());
    verifyNoInteractions(service);
  }

  @Test
  void mutationsRequireCsrf() throws Exception {
    mvc.perform(
            post("/api/covered-calls/sell")
                .with(user("viewer").roles("USER"))
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/covered-calls/buy-stock")
                .with(user("viewer").roles("USER"))
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
    verifyNoInteractions(service);
  }

  @Test
  void brokerReportRequiresAuthenticationAndIsNotCached() throws Exception {
    mvc.perform(get("/api/covered-calls/broker-report").param("brokerId", "2").param("stockCode", "11"))
        .andExpect(status().isUnauthorized());
    mvc.perform(get("/api/covered-calls/broker-report").param("brokerId", "2").param("stockCode", "11")
            .with(user("viewer").roles("USER")))
        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
    verify(service).brokerReport(2L, 11);
  }

  @Test
  void authenticatedQuotesAreReadOnlyAndNotCached() throws Exception {
    when(quotes.read(11, null, 1))
        .thenReturn(
            new CoveredCallQuotes.Market(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                java.time.Instant.now(),
                false,
                false));
    mvc.perform(
            get("/api/covered-calls/quotes")
                .param("stockCode", "11")
                .with(user("viewer").roles("USER")))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"));
    mvc.perform(get("/api/covered-calls/quotes").param("stockCode", "11"))
        .andExpect(status().isUnauthorized());
    verify(quotes).read(11, null, 1);
    verifyNoInteractions(service);
  }

  @Test
  void combinedExitRequiresAuthenticationCsrfAndOwnedAccount() throws Exception {
    mvc.perform(get("/api/covered-calls/x/close-review")).andExpect(status().isUnauthorized());
    mvc.perform(
            post("/api/covered-calls/x/close-both")
                .with(user("viewer").roles("USER"))
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
    when(closeService.review(eq("other"), isNull()))
        .thenThrow(new org.springframework.security.access.AccessDeniedException("other account"));
    mvc.perform(get("/api/covered-calls/other/close-review").with(user("viewer").roles("USER")))
        .andExpect(status().isForbidden());
    verify(closeService).review("other", null);
    verifyNoMoreInteractions(closeService);
  }
}
