package org.com.sharekhan.onboarding;

import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.com.sharekhan.dto.StrategyApplyRequest;
import org.com.sharekhan.strategy.Stock0925MoverAtrBreakoutStrategy;
import org.com.sharekhan.entity.StrategySubscriptionEntity;
import org.com.sharekhan.repository.AppUserRepository;
import org.com.sharekhan.repository.StrategySubscriptionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Serializes enrollment per account. Broker evaluation happens after this transaction commits. */
@Service
@RequiredArgsConstructor
public class StrategyEnrollmentService {
    private final StrategySubscriptionRepository subscriptions;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher events;
    private StrategySubscriptionEntity saveAndNotify(StrategySubscriptionEntity row) {
        var saved=subscriptions.save(row);
        if(events!=null&&org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.TEMPLATE.equalsIgnoreCase(saved.getTemplateId()))
            events.publishEvent(new org.com.sharekhan.strategy.StrategyFeedChanged(saved.getTemplateId()));
        return saved;
    }

    private final AppUserRepository users;

    @Transactional
    public StrategySubscriptionEntity enroll(StrategyApplyRequest request, String templateId,
                                              String symbol, String source) {
        boolean stockMover = Stock0925MoverAtrBreakoutStrategy.TEMPLATE_ID.equalsIgnoreCase(templateId);
        boolean niftyThree = org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.TEMPLATE.equalsIgnoreCase(templateId);
        boolean straddle = org.com.sharekhan.strategy.straddle.ExpiryStraddleRules.TEMPLATE_ID.equalsIgnoreCase(templateId);
        var profitTarget = straddle ? org.com.sharekhan.strategy.straddle.ExpiryStraddleRules.profitTarget(request.getProfitTargetPerLot()) : null;
        if (stockMover) Stock0925MoverAtrBreakoutStrategy.validateInvestment(request);
        var risk=org.com.sharekhan.strategy.run.StrategyRiskSettings.validate(request.getRiskSettings(),request.getLots());
        users.lockForEnrollment(request.getUserId())
                .orElseThrow(() -> new IllegalArgumentException("Account not found"));
        var matches = subscriptions.findByStatusInAndTemplateIdIgnoreCaseAndSymbolIgnoreCaseAndAppUserId(
                List.of("ACTIVE", "TRIGGERED", "PAUSED"), templateId, symbol, request.getUserId());
        var existing = matches.stream()
                .filter(s -> Objects.equals(s.getBrokerCredentialsId(), request.getBrokerCredentialsId()))
                .filter(s -> Objects.equals(s.getExchange(),request.getExchange()))
                .filter(s -> (s.getSource() == null || s.getSource().isBlank() ? "strategy:" + templateId : s.getSource().trim()).equalsIgnoreCase(source))
                .findFirst();
        if (existing.isPresent()) {
            var subscription = existing.get();
            if ("PAUSED".equals(subscription.getStatus()))
                throw new IllegalArgumentException("This strategy is paused. Resume the existing subscription to keep its settings and history.");
            if (org.com.sharekhan.strategy.adxdmi.AdxDmiRules.TEMPLATE.equalsIgnoreCase(templateId)
                    && !Objects.equals(Objects.requireNonNullElse(subscription.getLots(), 3), request.getLots())) {
                throw new IllegalArgumentException("Cancel the existing ADX subscription before changing its lot count.");
            }
            subscription.setRiskSettings(risk);
            if (niftyThree) subscription.setLots(request.getLots());
            if (straddle) {
                subscription.setProfitTargetPerLot(profitTarget);
                subscription.setLots(request.getLots());
            }
            if (stockMover) {
                subscription.setInvestmentPerStock(request.getInvestmentPerStock());
                subscription.setLots(null);
            }
            if (!"ACTIVE".equalsIgnoreCase(subscription.getStatus())) {
                subscription.setStatus("ACTIVE");
                subscription.setLastMessage("Strategy is active and will run daily until cancelled.");
                return saveAndNotify(subscription);
            }
            return saveAndNotify(subscription);
        }
        return saveAndNotify(StrategySubscriptionEntity.builder()
                .templateId(templateId).symbol(symbol).exchange(request.getExchange()).lots(stockMover ? null : request.getLots())
                .investmentPerStock(stockMover ? request.getInvestmentPerStock() : null)
                .profitTargetPerLot(profitTarget).riskSettings(risk)
                .intraday(request.getIntraday() == null || request.getIntraday())
                .appUserId(request.getUserId()).brokerCredentialsId(request.getBrokerCredentialsId())
                .source(source).status("ACTIVE").lastMessage("Strategy started and waiting for confirmation.").build());
    }
}
