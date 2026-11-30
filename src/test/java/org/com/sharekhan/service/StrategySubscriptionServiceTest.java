package org.com.sharekhan.service;

import org.com.sharekhan.dto.StrategyApplyRequest;
import org.com.sharekhan.dto.StrategyApplyResponse;
import org.com.sharekhan.entity.StrategySubscriptionEntity;
import org.com.sharekhan.entity.TriggerTradeRequestEntity;
import org.com.sharekhan.repository.StrategySubscriptionRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;

class StrategySubscriptionServiceTest {
    @org.junit.jupiter.api.Test void batmanKeepsRetryingAfter0920ButSkipsOpenAndTodaysAttempts(){
        var repo=mock(StrategySubscriptionRepository.class);var evaluator=mock(StrategyTemplateService.class);var calendar=mock(NseMarketCalendar.class);
        var service=new StrategySubscriptionService(repo,evaluator,calendar,enrollment(repo));var baskets=mock(org.com.sharekhan.repository.BatmanBasketRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"batmanBaskets",baskets);
        var dispatcher=mock(MoverStrategyEvaluationDispatcher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"moverDispatcher",dispatcher);
        doAnswer(i->{java.util.List<StrategySubscriptionEntity> batch=i.getArgument(0);java.util.function.Consumer<StrategySubscriptionEntity> action=i.getArgument(1);batch.forEach(action);return null;}).when(dispatcher).dispatchAll(anyList(),any());
        var day=java.time.LocalDate.of(2026,11,16);when(calendar.isTradingDay(day)).thenReturn(true);
        var sub=StrategySubscriptionEntity.builder().id(191L).templateId("BATMAN_MONTHLY").status("ACTIVE").symbol("NIFTY").appUserId(3L).brokerCredentialsId(4L).lots(1).build();
        when(repo.findByStatusInOrderByIdDesc(anyList())).thenReturn(List.of(sub));
        when(evaluator.apply(any())).thenReturn(StrategyApplyResponse.builder().status("waiting").message("Waiting for price").build());
        service.enterBatmanBaskets(day.atTime(10,30));service.enterBatmanBaskets(day.atTime(10,31));verify(evaluator,times(2)).apply(any());
        clearInvocations(evaluator);when(baskets.hasDailyEntryBlocker(3L,4L,"NIFTY",day.atStartOfDay())).thenReturn(true);
        service.enterBatmanBaskets(day.atTime(11,0));verifyNoInteractions(evaluator);
        clearInvocations(repo);service.enterBatmanBaskets(day.atTime(9,19,59));service.enterBatmanBaskets(day.atTime(15,0));
        when(calendar.isTradingDay(day)).thenReturn(false);service.enterBatmanBaskets(day.atTime(10,0));verifyNoInteractions(repo);
    }

    @org.junit.jupiter.api.Test void auditFailureDoesNotPreventNiftyEvaluation() {
        var repo=mock(StrategySubscriptionRepository.class);var evaluator=mock(StrategyTemplateService.class);
        var service=new StrategySubscriptionService(repo,evaluator,mock(NseMarketCalendar.class),enrollment(repo));
        var audit=mock(TradeAuditService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"tradeAudit",audit);
        doThrow(new IllegalStateException("audit unavailable")).when(audit).record(any());
        var sub=StrategySubscriptionEntity.builder().id(188L).templateId("NIFTY_THREE_CANDLE_ATM").status("ACTIVE")
                .symbol("NIFTY").appUserId(3L).brokerCredentialsId(4L).build();
        when(evaluator.apply(any())).thenReturn(StrategyApplyResponse.builder().status("waiting").message("Waiting for fresh Nifty spot quote").build());
        service.evaluate(sub);
        assertThat(sub.getLastEvaluationStatus()).isEqualTo("waiting");
        assertThat(sub.getLastMessage()).isEqualTo("Waiting for fresh Nifty spot quote");
        verify(repo).recordEvaluationIfActive(sub);
    }

    @org.junit.jupiter.api.Test void niftyBlockersRetainTransitionsAndFiveMinuteSnapshotsOnly() {
        var repo=mock(StrategySubscriptionRepository.class);
        var service=new StrategySubscriptionService(repo,mock(StrategyTemplateService.class),mock(NseMarketCalendar.class),enrollment(repo));
        var audit=mock(TradeAuditService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"tradeAudit",audit);
        var sub=StrategySubscriptionEntity.builder().id(188L).templateId("NIFTY_THREE_CANDLE_ATM")
                .symbol("NIFTY").appUserId(3L).brokerCredentialsId(4L).build();
        var at=java.time.LocalDateTime.of(2026,11,13,10,1);
        service.auditNiftyEvaluation(sub,"waiting","Waiting for fresh Nifty spot quote",at);
        sub.setLastEvaluatedAt(at);sub.setLastEvaluationStatus("waiting");sub.setLastMessage("Waiting for fresh Nifty spot quote");
        service.auditNiftyEvaluation(sub,"waiting",sub.getLastMessage(),at.plusSeconds(2));
        verify(audit,times(1)).record(any());
        service.auditNiftyEvaluation(sub,"waiting","Paper entry requires one lot displayed at the ask",at.plusSeconds(4));
        service.auditNiftyEvaluation(sub,"waiting",sub.getLastMessage(),at.withMinute(5));
        verify(audit,times(3)).record(any());
        var events=org.mockito.ArgumentCaptor.forClass(org.com.sharekhan.entity.TradeAuditEventEntity.class);
        verify(audit,times(3)).record(events.capture());
        assertThat(events.getAllValues().get(1).getReason()).contains("one lot displayed");
        assertThat(events.getValue().getDetails()).contains("subscription=188", "broker=4");
        sub.setTemplateId("ADX_DMI_FIXED_PARTIALS");
        service.auditNiftyEvaluation(sub,"waiting","other strategy",at.plusMinutes(10));
        verifyNoMoreInteractions(audit);
    }

    @org.junit.jupiter.api.Test void expiryIsWaitingButFeedFailureRemainsAnError() {
        var repo=mock(StrategySubscriptionRepository.class); var evaluator=mock(StrategyTemplateService.class);
        var service=new StrategySubscriptionService(repo,evaluator,mock(NseMarketCalendar.class),enrollment(repo));
        var subscription=StrategySubscriptionEntity.builder().id(134L).templateId("FNO_0925_MOVER_ATR_BREAKOUT")
                .symbol("FNO_UNIVERSE").appUserId(3L).brokerCredentialsId(4L).status("ACTIVE").build();
        when(evaluator.apply(any())).thenThrow(new org.com.sharekhan.strategy.SharedMarketDecisions.ExpiredDecisionException())
                .thenThrow(new IllegalStateException("feed unavailable"));
        service.evaluate(subscription);
        assertThat(subscription.getLastEvaluationStatus()).isEqualTo("waiting");
        assertThat(subscription.getStatus()).isEqualTo("ACTIVE");
        assertThat(subscription.getGeneratedTradeRequestId()).isNull();
        service.evaluate(subscription);
        assertThat(subscription.getLastEvaluationStatus()).isEqualTo("error");
        assertThat(subscription.getLastMessage()).isEqualTo("feed unavailable");
        verify(repo,times(2)).recordEvaluationIfActive(subscription);
    }

    @org.junit.jupiter.api.Test void candleClosePassOnlyDispatchesMoversWithinTradingWindow() {
        var repo=mock(StrategySubscriptionRepository.class); var evaluator=mock(StrategyTemplateService.class);
        var calendar=mock(NseMarketCalendar.class);
        var service=new StrategySubscriptionService(repo,evaluator,calendar,enrollment(repo));
        var dispatcher=mock(MoverStrategyEvaluationDispatcher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"moverDispatcher",dispatcher);
        var at=java.time.LocalDateTime.of(2026,10,23,10,0,5);
        when(calendar.isTradingDay(at.toLocalDate())).thenReturn(true);
        var fno=StrategySubscriptionEntity.builder().templateId("FNO_0925_MOVER_ATR_BREAKOUT").build();
        var cash=StrategySubscriptionEntity.builder().templateId("STOCK_0925_MOVER_ATR_BREAKOUT").build();
        var straddle=StrategySubscriptionEntity.builder().templateId("EXPIRY_LONG_STRADDLE").build();
        when(repo.findByStatusInOrderByIdDesc(anyList())).thenReturn(List.of(fno,cash,straddle));
        service.evaluateMoversAfterCandleClose(at);
        verify(dispatcher).dispatchAll(eq(List.of(fno,cash)),any());
        clearInvocations(repo,dispatcher);
        service.evaluateMoversAfterCandleClose(at.withHour(9).withMinute(20));
        service.evaluateMoversAfterCandleClose(at.withHour(15).withMinute(25));
        when(calendar.isTradingDay(at.toLocalDate())).thenReturn(false);
        service.evaluateMoversAfterCandleClose(at);
        verifyNoInteractions(repo,dispatcher);
    }

    @org.junit.jupiter.api.Test void pausedSubscriptionIsNotEvaluatedOrDuplicatedByStart() {
        var repo=mock(StrategySubscriptionRepository.class); var evaluator=mock(StrategyTemplateService.class);
        var service=new StrategySubscriptionService(repo,evaluator,mock(NseMarketCalendar.class),enrollment(repo));
        var subscription=StrategySubscriptionEntity.builder().id(9L).templateId("ST_RSI_EMA_ADX_CE").symbol("NIFTY")
            .appUserId(1L).brokerCredentialsId(2L).source("strategy:ST_RSI_EMA_ADX_CE").status("PAUSED").build();
        service.evaluate(subscription); verifyNoInteractions(evaluator);
        when(evaluator.supports(anyString())).thenReturn(true);
        when(repo.findByStatusInAndTemplateIdIgnoreCaseAndSymbolIgnoreCaseAndAppUserId(anyList(),anyString(),anyString(),anyLong())).thenReturn(List.of(subscription));
        var request=new StrategyApplyRequest(); request.setTemplateId(subscription.getTemplateId());request.setSymbol("NIFTY");request.setUserId(1L);request.setBrokerCredentialsId(2L);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->service.start(request)).hasMessageContaining("Resume the existing subscription");
        verify(repo,never()).save(any());
    }

    @org.junit.jupiter.api.Test void straddleDefaultsNiftyAndContinuesAfterMorningEntry() {
        var repo=mock(StrategySubscriptionRepository.class);var evaluator=mock(StrategyTemplateService.class);
        when(evaluator.supports(anyString())).thenReturn(true);when(repo.save(any())).thenAnswer(c->c.getArgument(0));
        var service=new StrategySubscriptionService(repo,evaluator,mock(NseMarketCalendar.class),enrollment(repo));
        var request=new StrategyApplyRequest();request.setTemplateId("EXPIRY_LONG_STRADDLE");request.setUserId(1L);request.setBrokerCredentialsId(2L);
        var subscription=service.start(request);
        assertThat(subscription.getSymbol()).isEqualTo("NIFTY");assertThat(subscription.getLots()).isOne();assertThat(subscription.getIntraday()).isTrue();
        when(evaluator.apply(any())).thenReturn(StrategyApplyResponse.builder().status("triggered").message("pair submitted").build());
        subscription.setCompletedAt(java.time.LocalDateTime.now());
        service.evaluate(subscription);service.evaluate(subscription);
        verify(evaluator,times(2)).apply(any());assertThat(subscription.getCompletedAt()).isNull();
    }
    @org.junit.jupiter.api.Test void straddleTargetSavesReplaysAndUpdatesForFutureSessions() {
        var repo=mock(StrategySubscriptionRepository.class);var evaluator=mock(StrategyTemplateService.class);
        when(evaluator.supports(anyString())).thenReturn(true);when(repo.save(any())).thenAnswer(c->c.getArgument(0));
        var service=new StrategySubscriptionService(repo,evaluator,mock(NseMarketCalendar.class),enrollment(repo));
        var request=new StrategyApplyRequest();request.setTemplateId("EXPIRY_LONG_STRADDLE");request.setUserId(1L);request.setBrokerCredentialsId(2L);
        request.setProfitTargetPerLot(new java.math.BigDecimal("2000"));request.setLots(2);
        var subscription=service.start(request);assertThat(subscription.getProfitTargetPerLot()).isEqualByComparingTo("2000");
        when(evaluator.apply(any())).thenReturn(StrategyApplyResponse.builder().status("waiting").message("waiting").build());
        service.evaluate(subscription);
        verify(evaluator).apply(argThat(r->r.getProfitTargetPerLot().compareTo(new java.math.BigDecimal("2000"))==0 && r.getLots()==2));
        when(repo.findByStatusInAndTemplateIdIgnoreCaseAndSymbolIgnoreCaseAndAppUserId(anyList(),anyString(),anyString(),anyLong())).thenReturn(List.of(subscription));
        request.setProfitTargetPerLot(new java.math.BigDecimal("2500"));request.setLots(3);
        assertThat(service.start(request)).isSameAs(subscription);assertThat(subscription.getProfitTargetPerLot()).isEqualByComparingTo("2500");assertThat(subscription.getLots()).isEqualTo(3);
        request.setProfitTargetPerLot(java.math.BigDecimal.ZERO);service.start(request);assertThat(subscription.getProfitTargetPerLot()).isNull();
        request.setProfitTargetPerLot(new java.math.BigDecimal("-2"));
        org.assertj.core.api.Assertions.assertThatThrownBy(()->service.start(request)).isInstanceOf(IllegalArgumentException.class);
    }
    @ParameterizedTest
    @ValueSource(strings={"SPOT_ATR_PDH_BIGTRADEPLUS", "SPOT_ATR_PDL_BIGTRADEPLUS"})
    void preparesBothBtpDirectionsImmediatelyAndReevaluatesExistingUnevaluatedRuns(String template) {
        var repo=mock(StrategySubscriptionRepository.class);
        var evaluator=mock(StrategyTemplateService.class);
        when(evaluator.supports(anyString())).thenReturn(true);
        var calendar=mock(NseMarketCalendar.class);
        var service=new StrategySubscriptionService(repo,evaluator,calendar,enrollment(repo));
        when(repo.save(any())).thenAnswer(call -> call.getArgument(0));
        var pending=new TriggerTradeRequestEntity(); pending.setId(123L);
        when(evaluator.apply(any())).thenReturn(StrategyApplyResponse.builder().status("triggered")
                .message("Pending brackets created").tradeRequest(pending).build());
        var request=new StrategyApplyRequest(); request.setTemplateId(template); request.setSymbol("ASTRAL");
        request.setLots(9); request.setUserId(1L); request.setBrokerCredentialsId(2L);
        var created=service.start(request);
        assertThat(created.getGeneratedTradeRequestId()).isEqualTo(123L);
        assertThat(created.getLastEvaluatedAt()).isNotNull();
        verify(evaluator).apply(argThat(r -> template.equals(r.getTemplateId()) && r.getLots()==9));
        var existing=StrategySubscriptionEntity.builder().id(120L).templateId(template).symbol("ASTRAL")
                .lots(9).appUserId(1L).brokerCredentialsId(2L).status("ACTIVE").build();
        when(repo.findByStatusInAndTemplateIdIgnoreCaseAndSymbolIgnoreCaseAndAppUserId(
                anyList(),eq(template),eq("ASTRAL"),eq(1L))).thenReturn(List.of(existing));
        assertThat(service.start(request)).isSameAs(existing);
        assertThat(existing.getGeneratedTradeRequestId()).isEqualTo(123L);
        verify(evaluator,times(2)).apply(any());
        verifyNoInteractions(calendar);
    }
    @org.junit.jupiter.api.Test
    void unrelatedDuplicatesDoNotCompleteTheDayButMatchingCurrentDayRequestDoes() {
        var repo=mock(StrategySubscriptionRepository.class);
        var evaluator=mock(StrategyTemplateService.class);
        when(evaluator.supports(anyString())).thenReturn(true);
        var service=new StrategySubscriptionService(repo,evaluator,mock(NseMarketCalendar.class),enrollment(repo));
        var subscription=StrategySubscriptionEntity.builder().templateId("ST_RSI_EMA_ADX_CE").symbol("NIFTY")
                .appUserId(1L).brokerCredentialsId(2L).status("ACTIVE").build();
        var duplicate=TriggerTradeRequestEntity.builder().id(123L).symbol("NIFTY").appUserId(1L)
                .brokerCredentialsId(3L).source("strategy:ST_RSI_EMA_ADX_CE").optionType("CE")
                .status(org.com.sharekhan.enums.TriggeredTradeStatus.TRIGGERED)
                .createdAt(java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata"))).build();
        when(evaluator.apply(any())).thenReturn(StrategyApplyResponse.builder().status("duplicate").message("existing").tradeRequest(duplicate).build());
        service.evaluate(subscription);
        assertThat(subscription.getCompletedAt()).isNull();
        assertThat(subscription.getGeneratedTradeRequestId()).isNull();
        duplicate.setBrokerCredentialsId(2L); duplicate.setSource("strategy:ORB_915_930_CE");
        service.evaluate(subscription); assertThat(subscription.getCompletedAt()).isNull();
        duplicate.setSource("strategy:ST_RSI_EMA_ADX_CE"); duplicate.setOptionType("PE");
        service.evaluate(subscription); assertThat(subscription.getCompletedAt()).isNull();
        duplicate.setOptionType("CE"); duplicate.setCreatedAt(duplicate.getCreatedAt().minusDays(1));
        service.evaluate(subscription); assertThat(subscription.getCompletedAt()).isNull();
        duplicate.setCreatedAt(duplicate.getCreatedAt().plusDays(1));
        service.evaluate(subscription); assertThat(subscription.getCompletedAt()).isNotNull();
        assertThat(subscription.getGeneratedTradeRequestId()).isEqualTo(123L);
        service.evaluate(subscription);
        verify(evaluator,times(5)).apply(any());
    }

    @org.junit.jupiter.api.Test
    void startingTheSameTemplateForAnotherBrokerCreatesAnotherSubscription() {
        var repo=mock(StrategySubscriptionRepository.class);
        var evaluator=mock(StrategyTemplateService.class);
        when(evaluator.supports(anyString())).thenReturn(true);
        var service=new StrategySubscriptionService(repo,evaluator,mock(NseMarketCalendar.class),enrollment(repo));
        var existing=StrategySubscriptionEntity.builder().templateId("ST_RSI_EMA_ADX_CE").symbol("NIFTY")
                .appUserId(1L).brokerCredentialsId(2L).status("ACTIVE").build();
        when(repo.findByStatusInAndTemplateIdIgnoreCaseAndSymbolIgnoreCaseAndAppUserId(anyList(),anyString(),anyString(),anyLong()))
                .thenReturn(List.of(existing));
        when(repo.save(any())).thenAnswer(call->call.getArgument(0));
        var request=new StrategyApplyRequest(); request.setTemplateId("ST_RSI_EMA_ADX_CE"); request.setSymbol("NIFTY");
        request.setUserId(1L); request.setBrokerCredentialsId(3L);
        var created=service.start(request);
        assertThat(created).isNotSameAs(existing);
        assertThat(created.getBrokerCredentialsId()).isEqualTo(3L);
    }

    @org.junit.jupiter.api.Test
    void schedulerDispatchesEveryStrategyWithoutSynchronousAccountExecution() {
        var repo=mock(StrategySubscriptionRepository.class);
        var evaluator=mock(StrategyTemplateService.class);
        var dispatcher=mock(MoverStrategyEvaluationDispatcher.class);
        var service=new StrategySubscriptionService(repo,evaluator,mock(NseMarketCalendar.class),enrollment(repo));
        org.springframework.test.util.ReflectionTestUtils.setField(service,"moverDispatcher",dispatcher);
        var mover=StrategySubscriptionEntity.builder().id(1L).templateId("STOCK_0925_MOVER_ATR_BREAKOUT")
                .appUserId(1L).brokerCredentialsId(2L).status("ACTIVE").build();
        var other=StrategySubscriptionEntity.builder().id(2L).templateId("ST_RSI_EMA_ADX_CE")
                .appUserId(3L).brokerCredentialsId(4L).status("ACTIVE").build();
        when(evaluator.apply(any())).thenReturn(StrategyApplyResponse.builder().status("waiting").message("wait").build());
        var batch=List.of(other,mover);
        service.evaluateBatch(batch);
        verify(dispatcher).dispatchAll(eq(batch),any());
        verify(evaluator,never()).apply(any());
    }

    private org.com.sharekhan.onboarding.StrategyEnrollmentService enrollment(StrategySubscriptionRepository repo) {
        var users=mock(org.com.sharekhan.repository.AppUserRepository.class);
        when(users.lockForEnrollment(anyLong())).thenReturn(java.util.Optional.of(new org.com.sharekhan.entity.AppUser()));
        return new org.com.sharekhan.onboarding.StrategyEnrollmentService(repo,users);
    }
    @org.junit.jupiter.api.Test
    void stockBudgetIsSavedReplayedAndUpdatedWithoutStoppingAfterFirstStock() {
        var repo = mock(StrategySubscriptionRepository.class);
        var evaluator = mock(StrategyTemplateService.class);
        when(evaluator.supports(anyString())).thenReturn(true);
        var service = new StrategySubscriptionService(repo, evaluator, mock(NseMarketCalendar.class), enrollment(repo));
        when(repo.save(any())).thenAnswer(c -> c.getArgument(0));
        var request = new StrategyApplyRequest(); request.setTemplateId("STOCK_0925_MOVER_ATR_BREAKOUT");
        request.setUserId(1L); request.setLots(99); request.setInvestmentPerStock(new java.math.BigDecimal("10000.50"));
        var saved = service.start(request);
        assertThat(saved.getSymbol()).isEqualTo("FNO_UNIVERSE");
        assertThat(saved.getInvestmentPerStock()).isEqualByComparingTo("10000.50");
        assertThat(saved.getLots()).isNull();
        when(evaluator.apply(any())).thenReturn(StrategyApplyResponse.builder().status("triggered")
                .message("One stock entered").tradeRequest(TriggerTradeRequestEntity.builder().id(99L).build()).build());
        service.evaluate(saved); service.evaluate(saved);
        verify(evaluator, times(2)).apply(argThat(r -> r.getInvestmentPerStock().compareTo(new java.math.BigDecimal("10000.50")) == 0));
        assertThat(saved.getStatus()).isEqualTo("ACTIVE"); assertThat(saved.getCompletedAt()).isNull();
        when(repo.findByStatusInAndTemplateIdIgnoreCaseAndSymbolIgnoreCaseAndAppUserId(anyList(),anyString(),anyString(),anyLong()))
                .thenReturn(List.of(saved));
        request.setInvestmentPerStock(new java.math.BigDecimal("20000"));
        assertThat(service.start(request).getInvestmentPerStock()).isEqualByComparingTo("20000");
        request.setInvestmentPerStock(java.math.BigDecimal.ZERO);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.start(request)).isInstanceOf(IllegalArgumentException.class);
    }


    @org.junit.jupiter.api.Test void scheduledThreeCandleEvaluationKeepsTheSavedExchangeAndSymbol() {
        var repo=mock(StrategySubscriptionRepository.class);var evaluator=mock(StrategyTemplateService.class);
        var service=new StrategySubscriptionService(repo,evaluator,mock(NseMarketCalendar.class),enrollment(repo));
        var sub=StrategySubscriptionEntity.builder().id(200L).templateId("NIFTY_THREE_CANDLE_ATM").status("ACTIVE")
                .symbol("NATURALGAS").exchange("MX").appUserId(3L).brokerCredentialsId(4L).lots(1).build();
        when(evaluator.apply(any())).thenReturn(StrategyApplyResponse.builder().status("waiting").message("Waiting for signal").build());
        service.evaluate(sub);
        var captured=org.mockito.ArgumentCaptor.forClass(StrategyApplyRequest.class);verify(evaluator).apply(captured.capture());
        assertThat(captured.getValue().getExchange()).isEqualTo("MX");assertThat(captured.getValue().getSymbol()).isEqualTo("NATURALGAS");
    }

}
