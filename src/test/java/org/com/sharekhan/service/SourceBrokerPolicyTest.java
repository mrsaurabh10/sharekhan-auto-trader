package org.com.sharekhan.service;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SourceBrokerPolicyTest {
    @Test void brokerDenyIsUserSourceAndBrokerScopedAndCaseInsensitive() {
        var configs=mock(UserConfigService.class);
        when(configs.getConfig(anyLong(),anyString(),eq("true"))).thenAnswer(i->i.getArgument(2));
        when(configs.getConfig(1L,"source_broker.awr.mstock","true")).thenReturn("false");
        var policy=new SourceBrokerPolicy(configs);
        assertThat(policy.allows(1L," AWR ","MStock")).isFalse();
        assertThat(policy.allows(1L,"awr","Sharekhan")).isTrue();
        assertThat(policy.allows(2L,"awr","MStock")).isTrue();
        assertThat(policy.allows(1L,"strategy:THREE_CANDLE_ATM","MStock")).isTrue();
    }
    @Test void invalidOverrideAndUnavailableConfigurationDeny() {
        var configs=mock(UserConfigService.class);
        when(configs.getConfig(1L,"source_broker.awr.mstock","true")).thenReturn("unknown").thenThrow(new IllegalStateException());
        var policy=new SourceBrokerPolicy(configs);
        assertThat(policy.allows(1L,"awr","MStock")).isFalse();
        assertThat(policy.allows(1L,"awr","MStock")).isFalse();
    }
}
