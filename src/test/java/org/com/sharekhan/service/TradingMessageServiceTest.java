package org.com.sharekhan.service;

import org.com.sharekhan.dto.TriggerRequest;
import org.com.sharekhan.dto.CloseTradesRequest;
import org.com.sharekhan.dto.CloseTradesResponse;
import org.com.sharekhan.repository.TriggerTradeRequestRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;

class TradingMessageServiceTest {

    @Test
    void sharekhanUpdateAlwaysScopesContractCloseToSharekhanSource() {
        TradingMessageService service = new TradingMessageService();
        TradeCloseService closeService = mock(TradeCloseService.class);
        ReflectionTestUtils.setField(service, "tradeCloseService", closeService);
        when(closeService.closeAllByContract(any()))
                .thenReturn(CloseTradesResponse.builder().build());

        service.handleRawMessage("Sharekhan UPDATE NIFTY CE 22600 06/10/2026",
                "telegram", "update-test");
        ArgumentCaptor<CloseTradesRequest> captor = ArgumentCaptor.forClass(CloseTradesRequest.class);
        verify(closeService).closeAllByContract(captor.capture());
        assertThat(captor.getValue().getSource()).isEqualTo("Sharekhan");
        assertThat(captor.getValue().getReason()).isEqualTo("Sharekhan UPDATE notification");
        assertThat(captor.getValue().getStrikePrice()).isEqualTo(22600.0);
    }

    @Test
    void appliesDuplicateProtectionToSharekhanAndStockBazaariSources() {
        assertTrue(TradingMessageService.isDuplicateProtectedSource("Sharekhan"));
        assertTrue(TradingMessageService.isDuplicateProtectedSource("stockbazaari"));
        assertFalse(TradingMessageService.isDuplicateProtectedSource("telegram"));
        assertFalse(TradingMessageService.isDuplicateProtectedSource("awr"));
        assertFalse(TradingMessageService.isDuplicateProtectedSource("app_ng"));
    }

    @Test
    void defaultsStockBazaariToThreeLotsAndHonorsPerSourceOverride() {
        TradingMessageService service = new TradingMessageService();
        UserConfigService configService = mock(UserConfigService.class);
        ReflectionTestUtils.setField(service, "userConfigService", configService);

        TriggerRequest defaultRequest = stockBazaariRequest();
        ReflectionTestUtils.invokeMethod(service, "applySourceDefaultLots", defaultRequest);
        assertThat(defaultRequest.getQuantity()).isEqualTo(3);
        assertThat(defaultRequest.getLots()).isEqualTo(3);

        when(configService.getConfig(7L, "source_default_lots.stockbazaari", null)).thenReturn("5");
        TriggerRequest configuredRequest = stockBazaariRequest();
        ReflectionTestUtils.invokeMethod(service, "applySourceDefaultLots", configuredRequest);
        assertThat(configuredRequest.getQuantity()).isEqualTo(5);
        assertThat(configuredRequest.getLots()).isEqualTo(5);
    }

    @Test
    void keepsExplicitLotsFromStockBazaariSignal() {
        TradingMessageService service = new TradingMessageService();
        TriggerRequest request = stockBazaariRequest();
        request.setQuantity(2);

        ReflectionTestUtils.invokeMethod(service, "applySourceDefaultLots", request);

        assertThat(request.getQuantity()).isEqualTo(2);
        assertThat(request.getLots()).isNull();
    }

    @Test
    void sizesEnabledStockBazaariEquityFromConfiguredAmount() {
        TradingMessageService service = new TradingMessageService();
        UserConfigService configService = mock(UserConfigService.class);
        ReflectionTestUtils.setField(service, "userConfigService", configService);
        when(configService.getConfig(7L, "stockbazaari.equity_enabled", "false")).thenReturn("true");
        when(configService.getConfig(7L, "stockbazaari.equity_amount", null)).thenReturn("25000");

        TriggerRequest request = stockBazaariEquityRequest();

        assertThat((Boolean) ReflectionTestUtils.invokeMethod(service,
                "applyStockBazaariEquityConfiguration", request)).isTrue();
        assertThat(request.getQuantity()).isEqualTo(17);
        assertThat(request.getExchange()).isEqualTo("NC");
        assertThat(request.getLots()).isNull();
        assertThat(request.getIntraday()).isFalse();
        assertThat(request.getTslEnabled()).isTrue();
    }

    @Test
    void skipsStockBazaariEquityUntilExplicitlyEnabled() {
        TradingMessageService service = new TradingMessageService();
        UserConfigService configService = mock(UserConfigService.class);
        ReflectionTestUtils.setField(service, "userConfigService", configService);
        when(configService.getConfig(7L, "stockbazaari.equity_enabled", "false")).thenReturn("false");
        when(configService.getConfig(7L, "stockbazaari.equity_amount", null)).thenReturn("25000");

        assertThat((Boolean) ReflectionTestUtils.invokeMethod(service,
                "applyStockBazaariEquityConfiguration", stockBazaariEquityRequest())).isFalse();
    }

    @Test
    void mapsStockBazaariEquityAsDeliveryWithTsl() {
        TradingMessageService service = new TradingMessageService();
        TriggerRequest request = ReflectionTestUtils.invokeMethod(service, "mapToTriggerRequest", Map.of(
                "symbol", "RELIANCE",
                "exchange", "NC",
                "entry", 1450.0,
                "intraday", false,
                "tslEnabled", true));

        assertThat(request.getIntraday()).isFalse();
        assertThat(request.getTslEnabled()).isTrue();
    }

    @Test
    void mapsAwrSourceSoItsPerUserConfigurationIsUsed() {
        TradingMessageService service = new TradingMessageService();

        TriggerRequest request = ReflectionTestUtils.invokeMethod(service, "mapToTriggerRequest", Map.of(
                "symbol", "ASIANPAINT",
                "source", "awr",
                "entry", 56.0));

        assertThat(request.getSource()).isEqualTo("awr");
    }

    @Test
    void repairsOptionPremiumTargetAtOrBelowEntryDuringTelegramParsing() {
        TradingMessageService service = new TradingMessageService();

        TriggerRequest request = ReflectionTestUtils.invokeMethod(service, "mapToTriggerRequest", Map.of(
                "symbol", "M&M",
                "optionType", "PE",
                "entry", 74.0,
                "stopLoss", 66.0,
                "target1", 72.0,
                "target2", 82.0,
                "target3", 86.0));

        assertThat(request.getTarget1()).isEqualTo(81.40);
        assertThat(request.getTarget2()).isEqualTo(82.0);
        assertThat(request.getTarget3()).isEqualTo(86.0);
    }

    @Test
    void retainsLowerSpotTargetForPutDuringTelegramParsing() {
        TradingMessageService service = new TradingMessageService();

        TriggerRequest request = ReflectionTestUtils.invokeMethod(service, "mapToTriggerRequest", Map.of(
                "symbol", "M&M",
                "optionType", "PE",
                "entry", 3150.0,
                "target1", 3120.0,
                "useSpotForTarget", true));

        assertThat(request.getTarget1()).isEqualTo(3120.0);
    }

    @Test
    void canonicalizesLowercaseStockBazaariApiSource() {
        TradingMessageService service = new TradingMessageService();
        TriggerRequest request = stockBazaariEquityRequest();
        request.setSource("stockbazaari");

        ReflectionTestUtils.invokeMethod(service, "canonicalizeKnownSource", request);

        assertThat(request.getSource()).isEqualTo("StockBazaari");
    }

    @Test
    void blocksSameDayStockBazaariSignalForAllUsersBeforeFanOut() {
        TradingMessageService service = new TradingMessageService();
        TriggerTradeRequestRepository requests = mock(TriggerTradeRequestRepository.class);
        ReflectionTestUtils.setField(service, "triggerTradeRequestRepository", requests);
        when(requests.countBySourceSymbolAndOptionTypeCreatedBetween(
                org.mockito.ArgumentMatchers.eq("StockBazaari"),
                org.mockito.ArgumentMatchers.eq("PNBHOUSING"),
                org.mockito.ArgumentMatchers.eq("CE"),
                org.mockito.ArgumentMatchers.any(LocalDateTime.class),
                org.mockito.ArgumentMatchers.any(LocalDateTime.class))).thenReturn(1L);

        Boolean duplicate = ReflectionTestUtils.invokeMethod(service,
                "isSameDayStockBazaariDuplicate", stockBazaariOptionRequest());

        assertThat(duplicate).isTrue();
    }

    @Test
    void reservesNewSameDayStockBazaariSignalSoConcurrentDeliveryCannotFanOutTwice() {
        TradingMessageService service = new TradingMessageService();
        TriggerTradeRequestRepository requests = mock(TriggerTradeRequestRepository.class);
        ReflectionTestUtils.setField(service, "triggerTradeRequestRepository", requests);

        assertThat((Boolean) ReflectionTestUtils.invokeMethod(service,
                "isSameDayStockBazaariDuplicate", stockBazaariOptionRequest())).isFalse();
        assertThat((Boolean) ReflectionTestUtils.invokeMethod(service,
                "isSameDayStockBazaariDuplicate", stockBazaariOptionRequest())).isTrue();
    }

    @Test
    void resolvesSourceConfigurationUsingNormalizedKey() {
        TradingMessageService service = new TradingMessageService();
        UserConfigService configService = mock(UserConfigService.class);
        ReflectionTestUtils.setField(service, "userConfigService", configService);
        when(configService.getConfig(7L, "stockbazaari", "false")).thenReturn("true");

        boolean enabled = ReflectionTestUtils.invokeMethod(service,
                "isSourceEnabledForUser", 7L, "StockBazaari");

        assertThat(enabled).isTrue();
        verify(configService).getConfig(7L, "stockbazaari", "false");
    }

    private TriggerRequest stockBazaariRequest() {
        TriggerRequest request = new TriggerRequest();
        request.setUserId(7L);
        request.setSource("StockBazaari");
        return request;
    }

    private TriggerRequest stockBazaariEquityRequest() {
        TriggerRequest request = stockBazaariRequest();
        request.setExchange("NSE");
        request.setEntryPrice(1450.0);
        request.setIntraday(true);
        return request;
    }

    private TriggerRequest stockBazaariOptionRequest() {
        TriggerRequest request = stockBazaariRequest();
        request.setInstrument("PNBHOUSING");
        request.setOptionType("CE");
        request.setStrikePrice(1140d);
        request.setExpiry("25/08/2026");
        return request;
    }
}
