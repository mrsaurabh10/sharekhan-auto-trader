package org.com.sharekhan.controller;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import org.com.sharekhan.dto.BrokerageSettings;
import org.com.sharekhan.entity.BrokerCredentialsEntity;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.com.sharekhan.service.CurrentUserService;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AdminBrokerageControllerTest {
    final BrokerCredentialsRepository brokers = mock(BrokerCredentialsRepository.class);
    final CurrentUserService current = mock(CurrentUserService.class);
    final AdminBrokerageController controller = new AdminBrokerageController(brokers, current);
    BrokerageSettings settings(String amount) { return new BrokerageSettings(new BigDecimal(amount), LocalDate.of(2026,12,2)); }

    @Test void normalUserCannotUseAdminSettings() {
        assertThatThrownBy(() -> controller.update(1L,5L,settings("5"))).isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(brokers);
    }
    @Test void selectedAccountMustBelongToSelectedUser() {
        when(current.isAdmin()).thenReturn(true);
        when(brokers.findById(5L)).thenReturn(Optional.of(BrokerCredentialsEntity.builder().appUserId(2L).build()));
        assertThatThrownBy(() -> controller.update(1L,5L,settings("5"))).isInstanceOf(AccessDeniedException.class);
        verify(brokers,never()).save(any());
    }
    @Test void onlyBrokerageFieldsChange() {
        when(current.isAdmin()).thenReturn(true);
        var broker=BrokerCredentialsEntity.builder().id(5L).appUserId(1L).active(true).tradingEnabled(false).apiKey("unchanged").build();
        when(brokers.findById(5L)).thenReturn(Optional.of(broker));
        controller.update(1L,5L,settings("5"));
        assertThat(broker.getOptionsBrokeragePerOrder()).isEqualByComparingTo("5");
        assertThat(broker.getOptionsBrokerageEffectiveFrom()).isEqualTo(LocalDate.of(2026,12,2));
        assertThat(broker.getApiKey()).isEqualTo("unchanged"); assertThat(broker.getActive()).isTrue(); assertThat(broker.getTradingEnabled()).isFalse();
        verify(brokers).save(broker);
    }
    @Test void invalidTariffIsRejectedBeforeSave() {
        when(current.isAdmin()).thenReturn(true);
        when(brokers.findById(5L)).thenReturn(Optional.of(BrokerCredentialsEntity.builder().appUserId(1L).build()));
        assertThatThrownBy(() -> controller.update(1L,5L,settings("-1"))).isInstanceOf(ResponseStatusException.class);
        verify(brokers,never()).save(any());
    }
}
