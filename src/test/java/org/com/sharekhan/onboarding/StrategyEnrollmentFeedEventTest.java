package org.com.sharekhan.onboarding;

import org.com.sharekhan.entity.*;
import org.com.sharekhan.repository.*;
import org.com.sharekhan.dto.StrategyApplyRequest;
import org.com.sharekhan.strategy.StrategyFeedChanged;
import org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.mockito.Mockito.*;

class StrategyEnrollmentFeedEventTest {
    @Test void reconfiguringNiftyPersistsLotsOnTheExistingBrokerSubscription(){
        var subscriptions=mock(StrategySubscriptionRepository.class);var users=mock(AppUserRepository.class);
        var enrollment=new StrategyEnrollmentService(subscriptions,users);
        when(users.lockForEnrollment(3L)).thenReturn(Optional.of(new AppUser()));
        var existing=StrategySubscriptionEntity.builder().id(188L).appUserId(3L).brokerCredentialsId(4L)
                .templateId(NiftyThreeCandleRules.TEMPLATE).symbol("NIFTY").source(NiftyThreeCandleRules.SOURCE).lots(1).status("ACTIVE").build();
        when(subscriptions.findByStatusInAndTemplateIdIgnoreCaseAndSymbolIgnoreCaseAndAppUserId(anyList(),anyString(),anyString(),anyLong())).thenReturn(List.of(existing));
        when(subscriptions.save(any())).thenAnswer(c->c.getArgument(0));
        var request=new StrategyApplyRequest();request.setUserId(3L);request.setBrokerCredentialsId(4L);request.setLots(3);
        org.com.sharekhan.strategy.nifty.NiftyThreeCandleStrategy.validate(request);
        var saved=enrollment.enroll(request,NiftyThreeCandleRules.TEMPLATE,"NIFTY",NiftyThreeCandleRules.SOURCE);
        org.junit.jupiter.api.Assertions.assertSame(existing,saved);
        org.junit.jupiter.api.Assertions.assertEquals(3,saved.getLots());
        org.junit.jupiter.api.Assertions.assertEquals(9000,saved.getRiskSettings().scale(saved.getRiskSettings().getMaxLoss(),saved.getLots()).intValue());
    }

    @Test void enrollingNiftyPublishesFeedDemandAfterSavingItsSubscription(){
        var subscriptions=mock(StrategySubscriptionRepository.class);var users=mock(AppUserRepository.class);
        var events=mock(ApplicationEventPublisher.class);var enrollment=new StrategyEnrollmentService(subscriptions,users);
        ReflectionTestUtils.setField(enrollment,"events",events);
        when(users.lockForEnrollment(3L)).thenReturn(Optional.of(new AppUser()));
        when(subscriptions.findByStatusInAndTemplateIdIgnoreCaseAndSymbolIgnoreCaseAndAppUserId(anyList(),anyString(),anyString(),anyLong())).thenReturn(List.of());
        when(subscriptions.save(any())).thenAnswer(c->{StrategySubscriptionEntity row=c.getArgument(0);row.setId(188L);return row;});
        var request=new StrategyApplyRequest();request.setUserId(3L);request.setBrokerCredentialsId(4L);request.setLots(1);
        enrollment.enroll(request,NiftyThreeCandleRules.TEMPLATE,"NIFTY",NiftyThreeCandleRules.SOURCE);
        var order=inOrder(subscriptions,events);order.verify(subscriptions).findByStatusInAndTemplateIdIgnoreCaseAndSymbolIgnoreCaseAndAppUserId(anyList(),anyString(),anyString(),anyLong());
        order.verify(subscriptions).save(any());order.verify(events).publishEvent(new StrategyFeedChanged(NiftyThreeCandleRules.TEMPLATE));
    }

    @Test void exchangeIsSavedAndSameSymbolOnAnotherExchangeDoesNotReuseTheSubscription() {
        var subscriptions=mock(StrategySubscriptionRepository.class);var users=mock(AppUserRepository.class);
        var enrollment=new StrategyEnrollmentService(subscriptions,users);
        when(users.lockForEnrollment(3L)).thenReturn(Optional.of(new AppUser()));
        var existing=StrategySubscriptionEntity.builder().id(10L).templateId(NiftyThreeCandleRules.TEMPLATE).symbol("SHARED")
                .exchange("NC").appUserId(3L).brokerCredentialsId(4L).source(NiftyThreeCandleRules.GENERIC_SOURCE).status("ACTIVE").build();
        when(subscriptions.findByStatusInAndTemplateIdIgnoreCaseAndSymbolIgnoreCaseAndAppUserId(anyList(),anyString(),anyString(),anyLong())).thenReturn(List.of(existing));
        when(subscriptions.save(any())).thenAnswer(c->c.getArgument(0));
        var request=new StrategyApplyRequest();request.setUserId(3L);request.setBrokerCredentialsId(4L);request.setSymbol("SHARED");request.setExchange("BC");
        org.com.sharekhan.strategy.nifty.NiftyThreeCandleStrategy.validate(request);
        var saved=enrollment.enroll(request,NiftyThreeCandleRules.TEMPLATE,"SHARED",NiftyThreeCandleRules.GENERIC_SOURCE);
        org.junit.jupiter.api.Assertions.assertNotSame(existing,saved);
        org.junit.jupiter.api.Assertions.assertEquals("BC",saved.getExchange());
        org.junit.jupiter.api.Assertions.assertEquals("NC",existing.getExchange());
    }

}
