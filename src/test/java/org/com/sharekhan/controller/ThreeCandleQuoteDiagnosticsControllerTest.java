package org.com.sharekhan.controller;

import org.com.sharekhan.config.SecurityConfig;
import org.com.sharekhan.onboarding.PortalExceptionHandler;
import org.com.sharekhan.service.AdminUserDetailsService;
import org.com.sharekhan.strategy.instrument.ThreeCandleQuotes;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import java.util.Map;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(ThreeCandleQuoteDiagnosticsController.class)
@Import({SecurityConfig.class,PortalExceptionHandler.class})
class ThreeCandleQuoteDiagnosticsControllerTest {
    @Autowired MockMvc mvc;
    @MockBean AdminUserDetailsService users;
    @MockBean ThreeCandleQuotes quotes;
    @Test void quoteProbeRequiresAdminAndNormalizesExchange() throws Exception {
        String path="/api/strategies/underlying-quote?scripCode=999901&exchange=BSE";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).with(user("user").roles("USER"))).andExpect(status().isForbidden());
        verifyNoInteractions(quotes);
        when(quotes.diagnostics(999901,"BC")).thenReturn(Map.of("accepted",true,"exchange","BC"));
        mvc.perform(get(path).with(user("admin").roles("ADMIN"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true)).andExpect(jsonPath("$.exchange").value("BC"));
        verify(quotes).diagnostics(999901,"BC");
    }
}
