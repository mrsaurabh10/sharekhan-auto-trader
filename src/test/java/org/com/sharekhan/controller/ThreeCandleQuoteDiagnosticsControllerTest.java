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
    @MockBean org.com.sharekhan.strategy.instrument.ThreeCandleOptionFeeds optionFeeds;
    @MockBean org.com.sharekhan.repository.ScriptMasterRepository scripts;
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
    @Test void optionProbeIsAdminOnlyAndReadsInstrumentMaster() throws Exception {
        String path="/api/strategies/option-book?scripCode=586597&lots=1";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).with(user("user").roles("USER"))).andExpect(status().isForbidden());
        verifyNoInteractions(quotes,scripts,optionFeeds);
        var option=org.com.sharekhan.entity.ScriptMasterEntity.builder().scripCode(586597).build();
        when(scripts.findByScripCode(586597)).thenReturn(option);
        when(quotes.optionBook(option,1)).thenReturn(Map.of("accepted",true,"requiredBookQuantity",1,"positionUnits",1250));
        mvc.perform(get(path).with(user("admin").roles("ADMIN"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.requiredBookQuantity").value(1)).andExpect(jsonPath("$.positionUnits").value(1250));
        verifyNoInteractions(optionFeeds);
        mvc.perform(get(path+"&watch=true").with(user("admin").roles("ADMIN"))).andExpect(status().isOk());
        verify(optionFeeds).warm(eq("THREE_CANDLE_DIAGNOSTIC:586597"),same(option),any());
    }

}
