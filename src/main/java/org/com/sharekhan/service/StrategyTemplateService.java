package org.com.sharekhan.service;

import org.com.sharekhan.dto.StrategyApplyRequest;
import org.com.sharekhan.dto.StrategyApplyResponse;
import org.com.sharekhan.dto.StrategyTemplateResponse;
import org.com.sharekhan.strategy.StrategyEvaluator;
import org.com.sharekhan.strategy.StrategyMetadata;
import org.com.sharekhan.strategy.Fno0925MoverAtrBreakoutStrategy;
import org.com.sharekhan.strategy.Stock0925MoverAtrBreakoutStrategy;
import org.com.sharekhan.strategy.MarketauxSentimentSwingAtrStrategy;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@lombok.extern.slf4j.Slf4j
@Service
public class StrategyTemplateService {

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private org.com.sharekhan.strategy.run.StrategyRunCoordinator runCoordinator;
    @org.springframework.beans.factory.annotation.Autowired
    private org.com.sharekhan.strategy.SharedMarketDecisions sharedDecisions;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private TradeAuditService tradeAudit;
    private final Map<String, StrategyEvaluator> evaluators;

    public StrategyTemplateService(List<StrategyEvaluator> evaluators) {
        this.evaluators = evaluators.stream()
                .collect(Collectors.toUnmodifiableMap(
                        evaluator -> normalizeTemplateId(evaluator.metadata().id()),
                        Function.identity()));
    }

    public boolean supports(String templateId) {
        return templateId != null && evaluators.containsKey(normalizeTemplateId(templateId));
    }

    public List<StrategyTemplateResponse> listTemplates() {
        return evaluators.values().stream()
                .map(StrategyEvaluator::metadata)
                .sorted(Comparator.comparing(StrategyMetadata::id))
                .map(metadata -> StrategyTemplateResponse.builder()
                        .id(metadata.id())
                        .name(metadata.name())
                        .description(metadata.description())
                        .build())
                .toList();
    }

    public StrategyApplyResponse apply(StrategyApplyRequest request) {
        validate(request);
        if (org.com.sharekhan.strategy.FnoBtstRules.TEMPLATE_ID.equalsIgnoreCase(request.getTemplateId().trim()))
            org.com.sharekhan.strategy.FnoBtstAtmCallStrategy.configure(request);
        if (isAutomaticUniverseTemplate(request.getTemplateId()) && !StringUtils.hasText(request.getSymbol())) {
            request.setSymbol("FNO_UNIVERSE");
        }
        if (Stock0925MoverAtrBreakoutStrategy.TEMPLATE_ID.equalsIgnoreCase(request.getTemplateId().trim())) {
            Stock0925MoverAtrBreakoutStrategy.validateInvestment(request);
        }
        StrategyEvaluator evaluator = evaluators.get(normalizeTemplateId(request.getTemplateId()));
        if (evaluator == null) {
            throw new IllegalArgumentException("Unknown strategy template: " + request.getTemplateId());
        }
        request.setRiskSettings(org.com.sharekhan.strategy.run.StrategyRiskSettings.validate(request.getRiskSettings(),request.getLots()));
        java.util.function.Supplier<StrategyApplyResponse> work = () -> request.isBatmanResumeNoOrder() && evaluator instanceof org.com.sharekhan.strategy.batman.BatmanStrategy batman
                ? batman.resumeMarket(request) : runCoordinator==null ? evaluator.apply(request) : runCoordinator.evaluate(request,()->evaluator.apply(request));
        var response = sharedDecisions == null ? work.get() : sharedDecisions.evaluate(work);
        if (response != null && response.getSharedSignalIds() != null && !response.getSharedSignalIds().isEmpty())
            log.info("STRATEGY_SHARED_SIGNALS | subscriptionId={} | userId={} | brokerCredentialsId={} | template={} | symbol={} | signalIds={}",
                    request.getSubscriptionId(), request.getUserId(), request.getBrokerCredentialsId(), request.getTemplateId(),
                    request.getSymbol(), response.getSharedSignalIds());
        if (tradeAudit != null && response != null && response.getTradeRequest() != null
                && response.getSharedSignalIds() != null && !response.getSharedSignalIds().isEmpty())
            tradeAudit.record(org.com.sharekhan.entity.TradeAuditEventEntity.builder()
                    .occurredAt(java.time.LocalDateTime.now(org.com.sharekhan.strategy.StrategySupport.MARKET_ZONE))
                    .appUserId(request.getUserId()).triggerRequestId(response.getTradeRequest().getId())
                    .strategyId(request.getTemplateId()).symbol(response.getSymbol()).source(response.getTradeRequest().getSource())
                    .strategyRunId(response.getTradeRequest().getStrategyRunId())
                    .eventType("SHARED_STRATEGY_DECISION").outcome(response.getStatus() == null ? "CREATED" : response.getStatus().toUpperCase(Locale.ROOT))
                    .reason("COMMON_MARKET_SIGNAL").details("sharedSignalIds=" + response.getSharedSignalIds()).build());
        if (tradeAudit != null && response != null && org.com.sharekhan.strategy.batman.BatmanRules.TEMPLATE.equalsIgnoreCase(request.getTemplateId())
                && response.getMessage()!=null && !response.getMessage().startsWith("Waiting for 09:20 IST")) {
            log.info("BATMAN_EVALUATION | subscription={} | status={} | reason={}", request.getSubscriptionId(), response.getStatus(), response.getMessage());
            tradeAudit.record(org.com.sharekhan.entity.TradeAuditEventEntity.builder()
                    .occurredAt(java.time.LocalDateTime.now(org.com.sharekhan.strategy.StrategySupport.MARKET_ZONE))
                    .appUserId(request.getUserId()).strategyId(request.getTemplateId()).symbol(request.getSymbol())
                    .eventType("BATMAN_EVALUATION").outcome(response.getStatus()).reason(response.getMessage()).build());
        }
        return response;
    }

    public void validateConfiguration(StrategyApplyRequest request) {
        var selected = evaluators.get(normalizeTemplateId(request.getTemplateId()));
        if (selected instanceof org.com.sharekhan.strategy.FnoBtstAtmCallStrategy btst) btst.validateAccount(request);
        if (org.com.sharekhan.strategy.batman.BatmanRules.TEMPLATE.equalsIgnoreCase(request.getTemplateId().trim())) {
            var evaluator=evaluators.get(org.com.sharekhan.strategy.batman.BatmanRules.TEMPLATE);
            if(evaluator instanceof org.com.sharekhan.strategy.batman.BatmanStrategy batman) batman.validateConfiguration(request);
        }
        if (org.com.sharekhan.strategy.adxdmi.AdxDmiRules.TEMPLATE.equalsIgnoreCase(request.getTemplateId().trim())) {
            var evaluator=evaluators.get(org.com.sharekhan.strategy.adxdmi.AdxDmiRules.TEMPLATE);
            if(evaluator instanceof org.com.sharekhan.strategy.adxdmi.AdxDmiStrategy adx) adx.validateConfiguration(request);
        }
        if (org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.TEMPLATE.equalsIgnoreCase(request.getTemplateId().trim())) {
            var evaluator=evaluators.get(org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.TEMPLATE);
            if(evaluator instanceof org.com.sharekhan.strategy.nifty.NiftyThreeCandleStrategy nifty) nifty.validateConfiguration(request);
        }
        if (org.com.sharekhan.strategy.mcx.NaturalGasAveragingStrategy.TEMPLATE.equalsIgnoreCase(request.getTemplateId().trim())) {
            var evaluator=evaluators.get(org.com.sharekhan.strategy.mcx.NaturalGasAveragingStrategy.TEMPLATE);
            if(evaluator instanceof org.com.sharekhan.strategy.mcx.NaturalGasAveragingStrategy averaging)averaging.validateConfiguration(request);
        }
        if (org.com.sharekhan.strategy.mcx.NaturalGasScalpingStrategy.TEMPLATE.equalsIgnoreCase(request.getTemplateId().trim())) {
            var evaluator=evaluators.get(org.com.sharekhan.strategy.mcx.NaturalGasScalpingStrategy.TEMPLATE);
            if (evaluator instanceof org.com.sharekhan.strategy.mcx.NaturalGasScalpingStrategy scalping) scalping.validateConfiguration(request);
        }
        if (org.com.sharekhan.strategy.mcx.NaturalGasSession.TEMPLATE.equalsIgnoreCase(request.getTemplateId().trim())) {
            var evaluator = evaluators.get(org.com.sharekhan.strategy.mcx.NaturalGasSession.TEMPLATE);
            if (evaluator instanceof org.com.sharekhan.strategy.mcx.NaturalGasAtmStrategy naturalGas)
                naturalGas.validateConfiguration(request);
        }
    }

    private void validate(StrategyApplyRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body is required");
        }
        if (!StringUtils.hasText(request.getTemplateId())) {
            throw new IllegalArgumentException("templateId is required");
        }
        if (org.com.sharekhan.strategy.batman.BatmanRules.TEMPLATE.equalsIgnoreCase(request.getTemplateId().trim())) validateConfiguration(request);
        if (org.com.sharekhan.strategy.mcx.NaturalGasSession.isTemplate(request.getTemplateId().trim()))
            validateConfiguration(request);
        if (org.com.sharekhan.strategy.nifty.NiftyThreeCandleRules.TEMPLATE.equalsIgnoreCase(request.getTemplateId().trim()))
            validateConfiguration(request);
        if (org.com.sharekhan.strategy.straddle.ExpiryStraddleRules.TEMPLATE_ID.equalsIgnoreCase(request.getTemplateId().trim())) {
            request.setSymbol(org.com.sharekhan.strategy.straddle.ExpiryStraddleRules.symbol(request.getSymbol()));
            request.setLots(org.com.sharekhan.strategy.straddle.ExpiryStraddleRules.lots(request.getLots()));
            request.setProfitTargetPerLot(org.com.sharekhan.strategy.straddle.ExpiryStraddleRules.profitTarget(request.getProfitTargetPerLot()));
            request.setIntraday(true);
        }
        if (org.com.sharekhan.strategy.adxdmi.AdxDmiRules.TEMPLATE.equalsIgnoreCase(request.getTemplateId().trim())) validateConfiguration(request);
        if (!isAutomaticUniverseTemplate(request.getTemplateId()) && !StringUtils.hasText(request.getSymbol())) {
            throw new IllegalArgumentException("symbol is required");
        }
    }

    private boolean isFnoMoverTemplate(String templateId) {
        return Fno0925MoverAtrBreakoutStrategy.TEMPLATE_ID.equalsIgnoreCase(normalizeTemplateId(templateId));
    }

    private boolean isAutomaticUniverseTemplate(String templateId) {
        return Stock0925MoverAtrBreakoutStrategy.TEMPLATE_ID.equalsIgnoreCase(templateId == null ? "" : templateId.trim())
                || isFnoMoverTemplate(templateId)
                || MarketauxSentimentSwingAtrStrategy.TEMPLATE_ID.equalsIgnoreCase(normalizeTemplateId(templateId))
                || org.com.sharekhan.strategy.FnoBtstRules.TEMPLATE_ID.equalsIgnoreCase(normalizeTemplateId(templateId));
    }

    private String normalizeTemplateId(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }
}
