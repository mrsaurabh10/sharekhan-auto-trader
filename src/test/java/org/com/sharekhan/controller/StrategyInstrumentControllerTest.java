package org.com.sharekhan.controller;

import org.com.sharekhan.config.SecurityConfig;
import org.com.sharekhan.onboarding.*;
import org.com.sharekhan.repository.StrategySubscriptionRepository;
import org.com.sharekhan.service.*;
import org.com.sharekhan.strategy.batman.BatmanBooks;
import org.com.sharekhan.strategy.instrument.StrategyInstrumentResolver;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import java.util.List;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(StrategyInstrumentController.class)
@Import({SecurityConfig.class,PortalExceptionHandler.class})
class StrategyInstrumentControllerTest {
    @Autowired MockMvc mvc;
    @MockBean AdminUserDetailsService users;
    @MockBean StrategyInstrumentResolver instruments;
    @Test void symbolCatalogueRequiresLoginAndUsesTheSelectedExchange() throws Exception {
        mvc.perform(get("/api/strategies/instruments?exchange=MCX")).andExpect(status().isUnauthorized());
        when(instruments.symbols("MCX")).thenReturn(List.of("GOLD","NATURALGAS"));
        mvc.perform(get("/api/strategies/instruments?exchange=MCX").with(user("owner").roles("USER")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.exchange").value("MX"))
                .andExpect(jsonPath("$.symbols[1]").value("NATURALGAS"));
        verify(instruments).symbols("MCX");
    }
}
