package org.com.sharekhan.service.broker;

import org.com.sharekhan.dto.BrokerContext;
import org.com.sharekhan.entity.TriggeredTradeSetupEntity;
import org.json.JSONObject;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class SharekhanBrokerServiceTest {

    @Test void fundsUseOnlySavedScopedSessionAndValidateReturnedCustomer() throws Exception {
        var tokens=org.mockito.Mockito.mock(org.com.sharekhan.auth.TokenStoreService.class);
        var sdk=org.mockito.Mockito.mock(com.sharekhan.SharekhanConnect.class);
        var service=org.mockito.Mockito.spy(new SharekhanBrokerService(tokens,null));
        var context=new BrokerContext(123L,"test-key","CLIENT","Sharekhan",55L);
        var trade=TriggeredTradeSetupEntity.builder().appUserId(9L).brokerCredentialsId(55L).exchange("NF").build();
        org.mockito.Mockito.when(tokens.getSavedTokenInfoForBrokerCredentials(org.com.sharekhan.enums.Broker.SHAREKHAN,55L))
                .thenReturn(new org.com.sharekhan.auth.TokenStoreService.TokenInfo("saved-test-token","test-key",123L,9L,55L));
        org.mockito.Mockito.doReturn(sdk).when(service).createClient("test-key","saved-test-token");
        var body=new JSONObject().put("status",200).put("data",new org.json.JSONArray().put(new JSONObject()
            .put("customerId",123L).put("currentCashBalance","135398.97").put("pendingWithdrawalRequest",0)
            .put("cashBpl",0).put("fnoBpl",0).put("cashPreviousSettlementExposure",0)
            .put("intradayMarginCash",0).put("fnoPremium",0).put("intradayMarginFno","-147005.25").put("holdFunds",0)
            .put("limitAgainstShares","275047.47").put("limitAgainstSharesGrpI","275047.47")));
        org.mockito.Mockito.when(sdk.getFunds("NF",123L)).thenReturn(body);
        assertThat(service.availableOptionBuyingFunds(trade,context).orElseThrow()).isCloseTo(-11606.28, within(0.000001));
        trade.setSource("awr");
        assertThat(service.availableOptionBuyingFunds(trade,context).orElseThrow()).isCloseTo(263441.19, within(0.000001));
        org.mockito.Mockito.when(tokens.getSavedTokenInfoForBrokerCredentials(org.com.sharekhan.enums.Broker.SHAREKHAN,55L)).thenReturn(null);
        assertThat(service.availableOptionBuyingFunds(trade,context)).isEmpty();
        org.mockito.Mockito.verify(sdk,org.mockito.Mockito.times(2)).getFunds("NF",123L);
        org.mockito.Mockito.verify(tokens,org.mockito.Mockito.never()).getAccessToken(org.mockito.ArgumentMatchers.any(org.com.sharekhan.enums.Broker.class));
        org.mockito.Mockito.verify(tokens,org.mockito.Mockito.never()).getTokenInfoForBrokerCredentials(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any());
    }

    @Test void cashShortSellsThenBuysBackAndModifiesCoverAsBuy() throws Throwable {
        var repository = org.mockito.Mockito.mock(org.com.sharekhan.repository.ScriptMasterRepository.class);
        var tokens = org.mockito.Mockito.mock(org.com.sharekhan.auth.TokenStoreService.class);
        var sdk = org.mockito.Mockito.mock(com.sharekhan.SharekhanConnect.class);
        var service = org.mockito.Mockito.spy(new SharekhanBrokerService(tokens, repository));
        org.mockito.Mockito.doReturn(sdk).when(service).createClient("key", null);
        org.mockito.Mockito.when(sdk.placeOrder(org.mockito.ArgumentMatchers.any())).thenReturn(new JSONObject().put("data",new JSONObject().put("orderId","ORDER-1")));
        org.mockito.Mockito.when(sdk.modifyorder(org.mockito.ArgumentMatchers.any())).thenReturn(new JSONObject().put("data",new JSONObject().put("orderId","ORDER-1")));
        var context = new BrokerContext(1L,"key","CLIENT","Sharekhan",2L);
        org.mockito.Mockito.when(repository.findById(123)).thenReturn(java.util.Optional.of(org.com.sharekhan.entity.ScriptMasterEntity.builder().exchange("NC").tickSize(0.05).build()));
        var trade = TriggeredTradeSetupEntity.builder().id(101L).symbol("TEST").scripCode(123).exchange("NC").entryAction("SELL").quantity(10L).entryPrice(100d).intraday(true).build();
        assertThat(service.placeOrder(trade,context,100d).isSuccess()).isTrue();
        assertThat(service.placeExitOrder(trade,context,95d).isSuccess()).isTrue();
        var captor = org.mockito.ArgumentCaptor.forClass(com.sharekhan.model.OrderParams.class);
        org.mockito.Mockito.verify(sdk,org.mockito.Mockito.times(2)).placeOrder(captor.capture());
        assertThat(captor.getAllValues()).extracting(o->o.transactionType).containsExactly("S","B");
        assertThat(captor.getAllValues()).allSatisfy(o->assertThat(o.productType).isEqualTo("BIGTRADE"));
        trade.setStatus(org.com.sharekhan.enums.TriggeredTradeStatus.EXIT_ORDER_PLACED);
        service.modifyEntryOrder(trade,context,"ORDER-1",95d);
        org.mockito.Mockito.verify(sdk).modifyorder(captor.capture());
        assertThat(captor.getValue().transactionType).isEqualTo("B");
        assertThat(captor.getValue().productType).isEqualTo("BIGTRADE");
    }

    @Test void bracketLogsPreserveRejectionAndRedactNestedCredentials() {
        var raw = new JSONObject().put("status", 400).put("message", "Invalid stop for sensitive-token")
                .put("orderId", "C1").put("childSlPrice", "1200.70")
                .put("data", new org.json.JSONArray().put(new JSONObject()
                        .put("access-token", "sensitive-token").put("api_key", "private-key")
                        .put("customerId", 73196).put("channelUser", "PRIVATECLIENT")));
        String safe = SharekhanBrokerService.safeBracketLog(raw.toString(), "sensitive-token");
        assertThat(safe).contains("400", "Invalid stop", "C1", "1200.70", "[REDACTED]")
                .doesNotContain("sensitive-token", "private-key", "73196", "PRIVATECLIENT");
        assertThat(raw.toString()).contains("sensitive-token");
    }

    @Test void bracketLogsOmitNonJsonAndBoundLargeResponses() {
        assertThat(SharekhanBrokerService.safeBracketLog("<html>private-key</html>"))
                .contains("non-JSON response omitted").doesNotContain("private-key");
        assertThat(SharekhanBrokerService.safeBracketLog(new JSONObject().put("message", "x".repeat(5000)).toString()))
                .hasSize(4011).endsWith("[truncated]");
    }

    @Test void bracketLogsRedactEscapedSecretsAndKeepNewlinesEscaped() {
        String secret = "private\"key\\value";
        String safe = SharekhanBrokerService.safeBracketLog(new JSONObject()
                .put("message", "rejected " + secret + "\nnext line").toString(), secret);
        assertThat(safe).contains("[REDACTED]", "\\n").doesNotContain("private", "\n");
    }

    @Test void createsCashSellBracketBelowEntry() {
        var trade = TriggeredTradeSetupEntity.builder().source("spot-atr-pdl-bigtradeplus")
                .symbol("SBIN").scripCode(3045).exchange("NC").quantity(9L).intraday(true)
                .entryPrice(100d).stopLoss(102d).target1(97d).build();
        var payload = SharekhanBrokerService.bigTradePlusPayload(trade,
                new BrokerContext(73196L,"key","CLIENT","Sharekhan",2L),100d,99.95, new BigDecimal("0.05"));
        assertThat(payload.getString("transactionType")).isEqualTo("S");
        assertThat(payload.getString("price")).isEqualTo("99.95");
        assertThat(payload.getString("bookProfitPrice")).isEqualTo("97.00");
        assertThat(payload.getString("childSlPrice")).isEqualTo("102.00");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"B", "S"})
    void modifiesTheParentWithOriginalDirectionAndParentPrices(String side) {
        var context = new BrokerContext(73196L, "key", "CLIENT", "Sharekhan", 2L);
        var parent = new JSONObject().put("orderId","P1").put("customerId",73196).put("scripCode",15332)
                .put("tradingSymbol","NMDC").put("orderPrice","84.85").put("bookProfitPrice", "S".equals(side) ? "83.55" : "85.55")
                .put("buySell", side);
        var child = new JSONObject().put("orderId","C1").put("mpCoverOrderId","P1").put("childOrder",true)
                .put("customerId",73196).put("orderQty",3).put("rmsCode","SKNSE6");
        var payload = SharekhanBrokerService.bracketStopPayload(context,parent,child,84.85, new BigDecimal("0.01"));
        assertThat(payload.getString("orderId")).isEqualTo("P1").isNotEqualTo(child.getString("orderId"));
        assertThat(payload.getString("transactionType")).isEqualTo(side);
        assertThat(payload.getString("requestType")).isEqualTo("MODIFY");
        assertThat(payload.getString("orderType")).isEqualTo("BKT");
        assertThat(payload.getString("price")).isEqualTo("84.85");
        assertThat(payload.getLong("quantity")).isEqualTo(3);
        assertThat(payload.getString("productType")).isEqualTo("BIGTRADEPLUS");
        assertThat(payload.getString("childSlPrice")).isEqualTo("84.85");
        assertThat(payload.getString("bookProfitPrice")).isEqualTo(parent.getString("bookProfitPrice"));
        assertThat(payload.getString("rmsCode")).isEqualTo("SKNSE6");
        assertThat(payload.getInt("triggerPrice")).isZero();
        assertThat(child.getString("orderId")).isEqualTo("C1");
        child.put("mpCoverOrderId", "UNRELATED-PARENT");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> SharekhanBrokerService.bracketStopPayload(
                context, parent, child, 84.85, new BigDecimal("0.01")))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid BTP child mapping");
    }

    @Test
    void createsTheDocumentedBigTradePlusBracketPayload() {
        TriggeredTradeSetupEntity trade = new TriggeredTradeSetupEntity();
        trade.setScripCode(3045);
        trade.setSymbol("SBIN");
        trade.setExchange("NC");
        trade.setQuantity(10L);
        trade.setEntryPrice(1024d);
        trade.setTarget1(1025d);
        trade.setStopLoss(1010d);

        JSONObject payload = SharekhanBrokerService.bigTradePlusPayload(trade,
                new BrokerContext(12345678L, "test-api-key", "CLIENT", "Sharekhan", 1L), new BigDecimal("0.10"));

        assertThat(payload.getString("orderType")).isEqualTo("BKT");
        assertThat(payload.getString("productType")).isEqualTo("BIGTRADEPLUS");
        assertThat(payload.getString("transactionType")).isEqualTo("B");
        assertThat(payload.getInt("triggerPrice")).isZero();
        assertThat(payload.getString("price")).isEqualTo("1024.00");
        assertThat(payload.getString("bookProfitPrice")).isEqualTo("1025.00");
        assertThat(payload.getString("childSlPrice")).isEqualTo("1010.00");
    }

    @Test
    void normalisesEveryBigTradePlusPriceToTheNseCashTick() {
        TriggeredTradeSetupEntity trade = new TriggeredTradeSetupEntity();
        trade.setScripCode(3518);
        trade.setSymbol("TORNTPHARM");
        trade.setExchange("NC");
        trade.setQuantity(3L);
        trade.setEntryPrice(4911.50d);
        trade.setStopLoss(4884.64d);
        trade.setTarget1(4931.19d);

        JSONObject payload = SharekhanBrokerService.bigTradePlusPayload(trade,
                new BrokerContext(12345678L, "test-api-key", "CLIENT", "Sharekhan", 1L), new BigDecimal("0.10"));

        assertThat(payload.getString("price")).isEqualTo("4911.50");
        assertThat(payload.getString("childSlPrice")).isEqualTo("4884.60");
        assertThat(payload.getString("bookProfitPrice")).isEqualTo("4931.20");
    }

    @Test
    void createsAStopLimitBigTradePlusParentInsideThePrearmWindow() {
        TriggeredTradeSetupEntity trade = new TriggeredTradeSetupEntity();
        trade.setScripCode(3045);
        trade.setSymbol("SBIN");
        trade.setExchange("NC");
        trade.setQuantity(10L);
        trade.setEntryPrice(1024d);
        trade.setTarget1(1025d);
        trade.setStopLoss(1010d);

        JSONObject payload = SharekhanBrokerService.bigTradePlusPayload(trade,
                new BrokerContext(12345678L, "test-api-key", "CLIENT", "Sharekhan", 1L),
                1024d, 1024.05d, new BigDecimal("0.10"));

        assertThat(payload.getString("orderType")).isEqualTo("BKT");
        assertThat(payload.getDouble("triggerPrice")).isEqualTo(1024d);
        assertThat(payload.getString("price")).isEqualTo("1024.10");
        assertThat(payload.getString("bookProfitPrice")).isEqualTo("1025.00");
        assertThat(payload.getString("childSlPrice")).isEqualTo("1010.00");
    }
    @Test
    void maxhealthUsesTenPaiseTicksAndKeepsLimitBeyondTrigger() {
        var trade = TriggeredTradeSetupEntity.builder().symbol("MAXHEALTH").scripCode(22377)
                .exchange("NC").quantity(4L).entryPrice(1038.74).stopLoss(1028.73).target1(1053.26).build();
        var payload = SharekhanBrokerService.bigTradePlusPayload(trade,
                new BrokerContext(1L, "key", "CLIENT", "Sharekhan", 2L),
                1038.74, 1038.80, new BigDecimal("0.10"));
        assertThat(payload.getDouble("triggerPrice")).isEqualTo(1038.80);
        assertThat(payload.getString("price")).isEqualTo("1038.90");
        assertThat(payload.getString("childSlPrice")).isEqualTo("1028.70");
        assertThat(payload.getString("bookProfitPrice")).isEqualTo("1053.30");
    }

    @Test
    void cashShortRoundsTriggerDownAndKeepsLimitOneInstrumentTickBelow() {
        var trade = TriggeredTradeSetupEntity.builder().symbol("MAXHEALTH").scripCode(22377)
                .source("spot-atr-pdl-bigtradeplus").exchange("NC").quantity(4L)
                .entryPrice(1038.74).stopLoss(1053.26).target1(1028.73).build();
        var payload = SharekhanBrokerService.bigTradePlusPayload(trade,
                new BrokerContext(1L, "key", "CLIENT", "Sharekhan", 2L),
                1038.74, 1038.70, new BigDecimal("0.10"));
        assertThat(payload.getDouble("triggerPrice")).isEqualTo(1038.70);
        assertThat(payload.getString("price")).isEqualTo("1038.60");
    }

    @Test
    void refusesAnUnknownInstrumentTickBeforeCallingBroker() {
        var repository = org.mockito.Mockito.mock(org.com.sharekhan.repository.ScriptMasterRepository.class);
        var tokens = org.mockito.Mockito.mock(org.com.sharekhan.auth.TokenStoreService.class);
        var service = new SharekhanBrokerService(tokens, repository);
        var trade = TriggeredTradeSetupEntity.builder().symbol("MAXHEALTH").scripCode(22377).exchange("NC").brokerProductType("BIGTRADEPLUS")
                .entryPrice(1038.74).build();
        var result = service.placeTriggerPriceEntryOrder(trade,
                new BrokerContext(1L, "key", "CLIENT", "Sharekhan", 2L), 1038.74, 1038.80);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getRejectionReason()).contains("BTP_INVALID_TICK_SIZE");
        org.mockito.Mockito.verifyNoInteractions(tokens);
    }
    @Test
    void resolvesMaxhealthTickFromInstrumentMasterAndStoresAlignedPrices() {
        var repository = org.mockito.Mockito.mock(org.com.sharekhan.repository.ScriptMasterRepository.class);
        var tokens = org.mockito.Mockito.mock(org.com.sharekhan.auth.TokenStoreService.class);
        org.mockito.Mockito.when(repository.findById(22377))
                .thenReturn(java.util.Optional.of(org.com.sharekhan.entity.ScriptMasterEntity.builder().exchange("NC").tickSize(0.10).build()));
        var service = new SharekhanBrokerService(tokens, repository);
        var trade = TriggeredTradeSetupEntity.builder().symbol("MAXHEALTH").scripCode(22377).exchange("NC")
                .quantity(4L).brokerProductType("BIGTRADEPLUS")
                .entryPrice(1038.74).stopLoss(1028.73).target1(1053.26).build();
        var result = service.placeTriggerPriceEntryOrder(trade,
                new BrokerContext(1L, "key", "CLIENT", "Sharekhan", 2L), 1038.74, 1038.80);
        // Missing token stops this unit test before any network call.
        assertThat(result.getRejectionReason()).isEqualTo("Sharekhan access token is unavailable");
        assertThat(trade.getEntryPrice()).isEqualTo(1038.80);
        assertThat(trade.getStopLoss()).isEqualTo(1028.70);
        assertThat(trade.getTarget1()).isEqualTo(1053.30);
    }
    @Test
    void regularEntriesExitsAndModificationsUseStoredSharekhanTick() throws Throwable {
        var repository = org.mockito.Mockito.mock(org.com.sharekhan.repository.ScriptMasterRepository.class);
        var tokens = org.mockito.Mockito.mock(org.com.sharekhan.auth.TokenStoreService.class);
        var sdk = org.mockito.Mockito.mock(com.sharekhan.SharekhanConnect.class);
        var context = new BrokerContext(1L, "key", "CLIENT", "Sharekhan", 2L);
        var trade = TriggeredTradeSetupEntity.builder().id(101L).symbol("MAXHEALTH").scripCode(22377).exchange("NC")
                .quantity(4L).entryPrice(1038.74).intraday(true).build();
        org.mockito.Mockito.when(repository.findById(22377)).thenReturn(java.util.Optional.of(
                org.com.sharekhan.entity.ScriptMasterEntity.builder().exchange("NC").tickSize(0.1).build()));
        org.mockito.Mockito.when(sdk.placeOrder(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new JSONObject().put("data", new JSONObject().put("orderId", "ORDER-1")));
        var service = org.mockito.Mockito.spy(new SharekhanBrokerService(tokens, repository));
        org.mockito.Mockito.doReturn(sdk).when(service).createClient("key", null);
        org.mockito.Mockito.when(sdk.modifyorder(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new JSONObject().put("data", new JSONObject().put("orderId", "ORDER-1")));
        assertThat(service.placeTriggerPriceEntryOrder(trade, context, 1038.74, 1038.75).isSuccess()).isTrue();
        assertThat(service.placeExitOrder(trade, context, 1038.75).isSuccess()).isTrue();
        assertThat(service.modifyEntryOrder(trade, context, "ORDER-1", 1038.75).getAttemptedPrice()).isEqualTo(1038.8);
        var captor = org.mockito.ArgumentCaptor.forClass(com.sharekhan.model.OrderParams.class);
        org.mockito.Mockito.verify(sdk, org.mockito.Mockito.times(2)).placeOrder(captor.capture());
        assertThat(captor.getAllValues().get(0).triggerPrice).isEqualTo("1038.8");
        assertThat(captor.getAllValues().get(0).price).isEqualTo("1038.8");
        assertThat(captor.getAllValues().get(1).price).isEqualTo("1038.8");
        assertThat(captor.getAllValues()).allSatisfy(order->assertThat(order.productType).isEqualTo("INVESTMENT"));
        assertThat(trade.getBrokerExecutionProduct()).isEqualTo("INVESTMENT");
        assertThat(trade.getIntraday()).isTrue();
        org.mockito.Mockito.verify(sdk).modifyorder(captor.capture());
        assertThat(captor.getValue().price).isEqualTo("1038.8");
    }

    @Test
    void refusesTickFromDifferentExchangeEvenWithSameScripCode() {
        var repository = org.mockito.Mockito.mock(org.com.sharekhan.repository.ScriptMasterRepository.class);
        org.mockito.Mockito.when(repository.findById(22377)).thenReturn(java.util.Optional.of(
                org.com.sharekhan.entity.ScriptMasterEntity.builder().exchange("BC").tickSize(0.05).build()));
        var service = new SharekhanBrokerService(null, repository);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.instrumentTickSize(22377, "NC"))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void lostSellAcknowledgementIsRetainedAndNeverRetried() throws Throwable {
        var tokens=org.mockito.Mockito.mock(org.com.sharekhan.auth.TokenStoreService.class);
        var scripts=org.mockito.Mockito.mock(org.com.sharekhan.repository.ScriptMasterRepository.class);
        var sdk=org.mockito.Mockito.mock(com.sharekhan.SharekhanConnect.class);
        var store=org.mockito.Mockito.mock(org.com.sharekhan.service.BrokerExitSubmissionStore.class);
        var service=org.mockito.Mockito.spy(new SharekhanBrokerService(tokens,scripts));
        org.springframework.test.util.ReflectionTestUtils.setField(service,"exitSubmissions",store);
        org.mockito.Mockito.when(store.claim(12L,7L)).thenReturn(new org.com.sharekhan.service.BrokerExitSubmissionStore.Claim(true,"SK-UNKNOWN-7-12-1"),new org.com.sharekhan.service.BrokerExitSubmissionStore.Claim(false,"SK-UNKNOWN-7-12-1"));
        org.mockito.Mockito.doReturn(sdk).when(service).createClient("key",null);
        org.mockito.Mockito.doReturn(new BigDecimal("0.05")).when(service).instrumentTickSize(51346,"NF");
        org.mockito.Mockito.when(sdk.placeOrder(org.mockito.ArgumentMatchers.any())).thenThrow(new RuntimeException("lost ack"));
        var trade=TriggeredTradeSetupEntity.builder().id(12L).scripCode(51346).symbol("NIFTY").exchange("NF").quantity(65L).build();
        var context=new BrokerContext(99L,"key","CLIENT","Sharekhan",7L);
        assertThat(service.placeExitOrder(trade,context,250).getOrderId()).isEqualTo("SK-UNKNOWN-7-12-1");
        assertThat(service.placeExitOrder(trade,context,250).getOrderId()).isEqualTo("SK-UNKNOWN-7-12-1");
        org.mockito.Mockito.verify(sdk,org.mockito.Mockito.times(1)).placeOrder(org.mockito.ArgumentMatchers.any());
    }


    @Test void naturalGasEveningOrdersAreRegularAndBuyPeExitsSell() throws Throwable {
        var repository=org.mockito.Mockito.mock(org.com.sharekhan.repository.ScriptMasterRepository.class);
        var tokens=org.mockito.Mockito.mock(org.com.sharekhan.auth.TokenStoreService.class);
        var sdk=org.mockito.Mockito.mock(com.sharekhan.SharekhanConnect.class);
        var service=org.mockito.Mockito.spy(new SharekhanBrokerService(tokens,repository));
        org.mockito.Mockito.doReturn(sdk).when(service).createClient("key",null);
        org.mockito.Mockito.when(repository.findById(42)).thenReturn(java.util.Optional.of(org.com.sharekhan.entity.ScriptMasterEntity.builder().scripCode(42).exchange("MX").tickSize(.05).build()));
        org.mockito.Mockito.when(sdk.placeOrder(org.mockito.ArgumentMatchers.any())).thenReturn(new JSONObject().put("data",new JSONObject().put("orderId","MOCK-NG")));
        var trade=TriggeredTradeSetupEntity.builder().id(42L).scripCode(42).symbol("NATURALGAS").exchange("MX").optionType("PE").strikePrice(300d)
                .instrumentType("OPTC").expiry("20/11/2026").quantity(1250L).entryPrice(5d).entryAction("BUY")
                .source(org.com.sharekhan.strategy.mcx.NaturalGasSession.SOURCE).build();
        var context=new BrokerContext(73196L,"key","CLIENT","Sharekhan",2L);
        var time=java.time.LocalDateTime.of(2026,10,26,20,0);
        {
            var zone=java.time.ZoneId.of("Asia/Kolkata");
            org.springframework.test.util.ReflectionTestUtils.setField(service,"orderClock",java.time.Clock.fixed(time.atZone(zone).toInstant(),zone));
            assertThat(service.placeOrder(trade,context,5d).isSuccess()).isTrue();
            var captor=org.mockito.ArgumentCaptor.forClass(com.sharekhan.model.OrderParams.class);
            org.mockito.Mockito.verify(sdk).placeOrder(captor.capture());
            assertThat(captor.getValue().afterHour).isEqualTo("N");assertThat(captor.getValue().exchange).isEqualTo("MX");
            assertThat(captor.getValue().transactionType).isEqualTo("B");assertThat(captor.getValue().quantity).isEqualTo(1250L);
            assertThat(service.placeExitOrder(trade,context,6d).isSuccess()).isTrue();
            org.mockito.Mockito.verify(sdk,org.mockito.Mockito.times(2)).placeOrder(captor.capture());
            assertThat(captor.getValue().afterHour).isEqualTo("N");assertThat(captor.getValue().transactionType).isEqualTo("S");
            org.springframework.test.util.ReflectionTestUtils.setField(service,"orderClock",java.time.Clock.fixed(time.withHour(23).atZone(zone).toInstant(),zone));
            org.mockito.Mockito.clearInvocations(sdk);
            assertThat(service.placeOrder(trade,context,5d).isSuccess()).isFalse();
            org.mockito.Mockito.verify(sdk,org.mockito.Mockito.never()).placeOrder(org.mockito.ArgumentMatchers.any());
        }
    }
    @Test void naturalGasCannotTurnIntoAmoOutsideItsSession() {
        var trade=TriggeredTradeSetupEntity.builder().exchange("MX").source(org.com.sharekhan.strategy.mcx.NaturalGasSession.SOURCE).build();
        var day=java.time.LocalDate.of(2026,10,26);
        assertThat(org.com.sharekhan.util.ShareKhanOrderUtil.isAfterHours(trade,day.atTime(9,0))).isFalse();
        assertThat(org.com.sharekhan.util.ShareKhanOrderUtil.isAfterHours(trade,day.atTime(20,0))).isFalse();
        assertThat(org.com.sharekhan.util.ShareKhanOrderUtil.isAfterHours(trade,day.atTime(23,20))).isFalse();
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,()->org.com.sharekhan.util.ShareKhanOrderUtil.isAfterHours(trade,day.atTime(23,30)));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,()->org.com.sharekhan.util.ShareKhanOrderUtil.isAfterHours(trade,day.atTime(8,59)));
    }

    @Test void appNgPlacesRegularMcxOrderAtTimeOfReportedFailure() throws Throwable {
        var tokens = mock(org.com.sharekhan.auth.TokenStoreService.class);
        var repository = mock(org.com.sharekhan.repository.ScriptMasterRepository.class);
        var sdk = mock(com.sharekhan.SharekhanConnect.class);
        var service = spy(new SharekhanBrokerService(tokens, repository));
        var zone = java.time.ZoneId.of("Asia/Kolkata");
        var at = java.time.LocalDateTime.of(2026, 12, 14, 18, 0, 38);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "orderClock",
                java.time.Clock.fixed(at.atZone(zone).toInstant(), zone));
        var trade = TriggeredTradeSetupEntity.builder().triggerRequestId(15944L).appUserId(1L).brokerCredentialsId(2L)
                .scripCode(586589).symbol("NATURALGAS").exchange("MX").optionType("CE").strikePrice(360d)
                .instrumentType("OS").expiry("23/12/2026").quantity(1250L).entryPrice(20.95).entryAction("BUY")
                .source("app_ng").build();
        var context = new BrokerContext(99L, "key", "CLIENT", "Sharekhan", 2L);
        when(tokens.getSavedTokenInfoForBrokerCredentials(org.com.sharekhan.enums.Broker.SHAREKHAN, 2L))
                .thenReturn(new org.com.sharekhan.auth.TokenStoreService.TokenInfo("scoped", "key", 99L, 1L, 2L));
        when(repository.findById(586589)).thenReturn(java.util.Optional.of(org.com.sharekhan.entity.ScriptMasterEntity.builder()
                .scripCode(586589).exchange("MX").tickSize(.05).build()));
        doReturn(sdk).when(service).createClient("key", "scoped");
        when(sdk.placeOrder(any())).thenReturn(new JSONObject().put("data", new JSONObject().put("orderId", "MOCK-APP-NG")));

        assertThat(service.placeOrder(trade, context, 20.95).getOrderId()).isEqualTo("MOCK-APP-NG");
        var capture = org.mockito.ArgumentCaptor.forClass(com.sharekhan.model.OrderParams.class);
        verify(sdk).placeOrder(capture.capture());
        var order = capture.getValue();
        assertThat(order.afterHour).isEqualTo("N");
        assertThat(order.quantity).isEqualTo(1250L);
        assertThat(order.instrumentType).isEqualTo("OS");
        assertThat(order.price).isEqualTo("20.95");
        verify(tokens, never()).getAccessToken(org.com.sharekhan.enums.Broker.SHAREKHAN);
    }

    @Test void appNgPostsARegularLimitSellAndCancelsThatSameSharekhanOrder() throws Throwable {
        var tokens = mock(org.com.sharekhan.auth.TokenStoreService.class);
        var scripts = mock(org.com.sharekhan.repository.ScriptMasterRepository.class);
        var sdk = mock(com.sharekhan.SharekhanConnect.class);
        var service = spy(new SharekhanBrokerService(tokens, scripts));
        var zone = java.time.ZoneId.of("Asia/Kolkata");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "orderClock", java.time.Clock.fixed(
                java.time.LocalDateTime.of(2026, 12, 14, 19, 41).atZone(zone).toInstant(), zone));
        when(tokens.getSavedTokenInfoForBrokerCredentials(org.com.sharekhan.enums.Broker.SHAREKHAN, 2L))
                .thenReturn(new org.com.sharekhan.auth.TokenStoreService.TokenInfo("scoped", "key", 99L, 1L, 2L));
        when(scripts.findById(123)).thenReturn(java.util.Optional.of(org.com.sharekhan.entity.ScriptMasterEntity.builder()
                .scripCode(123).exchange("MX").tickSize(.05).build()));
        doReturn(sdk).when(service).createClient("key", "scoped");
        when(sdk.placeOrder(any())).thenReturn(new JSONObject().put("data", new JSONObject().put("orderId", "54321")));
        when(sdk.cancelOrder(any())).thenReturn(new JSONObject().put("status", 200));
        var context = new BrokerContext(99L, "key", "CLIENT", "Sharekhan", 2L);
        var trade = TriggeredTradeSetupEntity.builder().id(42L).appUserId(1L).brokerCredentialsId(2L)
                .scripCode(123).symbol("NATURALGAS").exchange("MX").optionType("CE").strikePrice(355d)
                .instrumentType("OS").expiry("23/12/2026").quantity(1250L).entryAction("BUY")
                .appNgLimitPrice(25.50).exitReason(org.com.sharekhan.appng.AppNgTrading.BROKER_LIMIT_EXIT)
                .source("app_ng").build();
        trade.setExitOrderId(service.placeExitOrder(trade, context, 25.50).getOrderId());
        assertThat(trade.getExitOrderId()).isEqualTo("54321");
        assertThat(service.cancelAppNgLimit(trade, context, "different-order")).isFalse();
        assertThat(service.cancelAppNgLimit(trade, context, "54321")).isTrue();
        var placed = org.mockito.ArgumentCaptor.forClass(com.sharekhan.model.OrderParams.class);
        var cancelled = org.mockito.ArgumentCaptor.forClass(com.sharekhan.model.OrderParams.class);
        verify(sdk).placeOrder(placed.capture());
        verify(sdk).cancelOrder(cancelled.capture());
        assertThat(placed.getValue().requestType).isEqualTo("NEW");
        assertThat(cancelled.getValue().requestType).isEqualTo("CANCEL");
        assertThat(cancelled.getValue().orderId).isEqualTo("54321");
        assertThat(java.util.List.of(placed.getValue(), cancelled.getValue())).allSatisfy(order -> {
            assertThat(order.transactionType).isEqualTo("S");
            assertThat(order.afterHour).isEqualTo("N");
            assertThat(order.scripCode).isEqualTo(123);
            assertThat(order.quantity).isEqualTo(1250L);
            assertThat(Double.parseDouble(order.price)).isEqualTo(25.50);
        });
    }

    @Test void appNgMissingOrderIdIsNotRetriedAndReportsAnExplicitRejection() throws Throwable {
        var tokens = mock(org.com.sharekhan.auth.TokenStoreService.class);
        var repository = mock(org.com.sharekhan.repository.ScriptMasterRepository.class);
        var sdk = mock(com.sharekhan.SharekhanConnect.class);
        var service = spy(new SharekhanBrokerService(tokens, repository));
        var zone = java.time.ZoneId.of("Asia/Kolkata");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "orderClock", java.time.Clock.fixed(
                java.time.LocalDateTime.of(2026,12,14,18,0).atZone(zone).toInstant(), zone));
        var trade = TriggeredTradeSetupEntity.builder().triggerRequestId(15944L).appUserId(1L).brokerCredentialsId(2L)
                .scripCode(586589).symbol("NATURALGAS").exchange("MX").optionType("CE")
                .quantity(1250L).entryAction("BUY").source("app_ng").build();
        var context = new BrokerContext(99L, "KEY", "CLIENT", "Sharekhan", 2L);
        when(tokens.getSavedTokenInfoForBrokerCredentials(org.com.sharekhan.enums.Broker.SHAREKHAN, 2L))
                .thenReturn(new org.com.sharekhan.auth.TokenStoreService.TokenInfo("scoped", "KEY", 99L, 1L, 2L));
        when(repository.findById(586589)).thenReturn(java.util.Optional.of(org.com.sharekhan.entity.ScriptMasterEntity.builder()
                .scripCode(586589).exchange("MX").tickSize(.05).build()));
        doReturn(sdk).when(service).createClient("KEY", "scoped");
        when(sdk.placeOrder(any())).thenReturn(
                new JSONObject().put("status", 500).put("message", "Failed To Place Order").put("data", "no_records"),
                new JSONObject().put("status", 400).put("message", "Failed To Place Order")
                        .put("data", new JSONObject().put("errormsg", "After-hour flag invalid")));

        assertThat(service.placeOrder(trade, context, 20.95).isReconciliationRequired()).isTrue();
        verify(sdk, times(1)).placeOrder(any());
        var rejected = service.placeOrder(trade, context, 20.95);
        assertThat(rejected.isDefinitiveBrokerRejection()).isTrue();
        assertThat(rejected.getRejectionReason()).isEqualTo("After-hour flag invalid");
        verify(sdk, times(2)).placeOrder(any());
    }

    @Test void appNgUsesSeasonalSessionAndRejectsOutsideIt() {
        var trade = TriggeredTradeSetupEntity.builder().exchange("MX").source("app_ng").build();
        var winter = java.time.LocalDate.of(2026, 12, 14);
        var summer = java.time.LocalDate.of(2026, 7, 6);
        assertThat(org.com.sharekhan.util.ShareKhanOrderUtil.isAfterHours(trade, winter.atTime(23, 54))).isFalse();
        assertThat(org.com.sharekhan.util.ShareKhanOrderUtil.isAfterHours(trade, summer.atTime(23, 29))).isFalse();
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> org.com.sharekhan.util.ShareKhanOrderUtil.isAfterHours(trade, winter.atTime(23, 55)));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> org.com.sharekhan.util.ShareKhanOrderUtil.isAfterHours(trade, summer.atTime(23, 30)));
        assertThat(org.com.sharekhan.util.ShareKhanOrderUtil.isAfterHours(
                TriggeredTradeSetupEntity.builder().exchange("NC").build(), winter.atTime(18, 0))).isTrue();
    }

    @Test void coveredCallUsesScopedSessionAndInvestmentForSellAndBuyback() throws Throwable {
        var tokens=org.mockito.Mockito.mock(org.com.sharekhan.auth.TokenStoreService.class);
        var repository=org.mockito.Mockito.mock(org.com.sharekhan.repository.ScriptMasterRepository.class);
        var sdk=org.mockito.Mockito.mock(com.sharekhan.SharekhanConnect.class);
        var service=org.mockito.Mockito.spy(new SharekhanBrokerService(tokens,repository));
        org.mockito.Mockito.when(tokens.getSavedTokenInfoForBrokerCredentials(org.com.sharekhan.enums.Broker.SHAREKHAN,2L))
            .thenReturn(new org.com.sharekhan.auth.TokenStoreService.TokenInfo("scoped","key",1L,3L,2L));
        org.mockito.Mockito.doReturn(sdk).when(service).createClient("key","scoped");
        org.mockito.Mockito.when(repository.findById(22)).thenReturn(java.util.Optional.of(org.com.sharekhan.entity.ScriptMasterEntity.builder().scripCode(22).exchange("NF").tickSize(.05).build()));
        org.mockito.Mockito.when(sdk.placeOrder(org.mockito.ArgumentMatchers.any())).thenReturn(new JSONObject().put("status",200).put("data",new JSONObject().put("orderId","CC-ORDER")));
        var trade=TriggeredTradeSetupEntity.builder().id(9L).appUserId(3L).brokerCredentialsId(2L).scripCode(22).symbol("POLICYBZR").exchange("NF").entryAction("SELL").intraday(false).source("covered-call:test").quantity(350L).entryPrice(50d).build();
        var context=new BrokerContext(1L,"key","CLIENT","Sharekhan",2L);
        service.placeOrder(trade,context,50);service.placeExitOrder(trade,context,45);
        var captured=org.mockito.ArgumentCaptor.forClass(com.sharekhan.model.OrderParams.class);
        org.mockito.Mockito.verify(sdk,org.mockito.Mockito.times(2)).placeOrder(captured.capture());
        assertThat(captured.getAllValues()).extracting(o->o.transactionType).containsExactly("S","B");
        assertThat(captured.getAllValues()).allSatisfy(o->assertThat(o.productType).isEqualTo("INVESTMENT"));
        assertThat(captured.getAllValues()).allSatisfy(o->{assertThat(o.orderType).isEqualTo("NORMAL");assertThat(o.validity).isEqualTo("GFD");});
        assertThat(Double.parseDouble(captured.getAllValues().getFirst().price)).isEqualTo(50d);
        org.mockito.Mockito.verify(tokens,org.mockito.Mockito.never()).getAccessToken(org.mockito.ArgumentMatchers.any(org.com.sharekhan.enums.Broker.class));
    }

    @Test void genericEntryChaseCannotChangeReviewedCoveredCallLimit() {
        var tokens=org.mockito.Mockito.mock(org.com.sharekhan.auth.TokenStoreService.class);
        var service=new SharekhanBrokerService(tokens,null);
        var trade=TriggeredTradeSetupEntity.builder().source("covered-call:test").status(org.com.sharekhan.enums.TriggeredTradeStatus.PLACED_PENDING_CONFIRMATION).entryAction("SELL").entryPrice(50d).build();
        assertThat(service.modifyEntryOrder(trade,new BrokerContext(),"ORDER",49).isSuccess()).isFalse();
        org.mockito.Mockito.verifyNoInteractions(tokens);
    }
}
