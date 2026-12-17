package org.com.sharekhan.parser;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TelegramSignalParserTest {

    private final TelegramSignalParser parser = new TelegramSignalParser();

    @Test
    void parsesRegularSignalWithHyphenInSymbol() {
        String text = """
                BUY BAJAJ-AUTO 10100 CE ABOVE 120
                TARGET :- 130 / 140
                SL :- 110
                MAY EXPIRY
                """;

        Map<String, Object> result = parser.parse(text);

        assertNotNull(result);
        assertEquals("BAJAJ-AUTO", result.get("symbol"));
        assertEquals("10100", result.get("strike"));
        assertEquals("CE", result.get("optionType"));
        assertEquals(120.0, (Double) result.get("entry"), 0.01);
        assertEquals("130", result.get("target1"));
        assertEquals("140", result.get("target2"));
        assertNull(result.get("target3"));
        assertEquals(110.0, (Double) result.get("stopLoss"), 0.01);
    }

    @Test
    void parsesBreakoutSignalEvenWhenAboveHasTypoAndReadsThreeTargets() {
        String text = """
                Mazdock 2400 pe abive 88
                Tgt - 95/100/105
                Sl - 75
                """;

        Map<String, Object> result = parser.parse(text);

        assertNotNull(result);
        assertEquals("MAZDOCK", result.get("symbol"));
        assertEquals("2400", result.get("strike"));
        assertEquals("PE", result.get("optionType"));
        assertEquals(88.0, (Double) result.get("entry"), 0.01);
        assertEquals("95", result.get("target1"));
        assertEquals("100", result.get("target2"));
        assertEquals("105", result.get("target3"));
        assertEquals(75.0, (Double) result.get("stopLoss"), 0.01);
        assertNotEquals(true, result.get("quickTrade"));
    }

    @Test
    void replacesCeStopLossAboveTargetWithTenPercentOptionStop() {
        Map<String, Object> result = parser.parse("""
                BUY EICHERMOT 7400 CE ABOVE 175
                TARGET :- 190 / 205
                SL :- 1440
                """);

        assertNotNull(result);
        assertEquals(157.5, (Double) result.get("stopLoss"), 0.01);
    }

    @Test
    void preservesPeStopLossBelowTargetBecauseLevelsAreOptionPremiums() {
        Map<String, Object> result = parser.parse("""
                BUY EICHERMOT 7400 PE ABOVE 175
                TARGET :- 160 / 145
                SL :- 144
                """);

        assertNotNull(result);
        assertEquals(144.0, (Double) result.get("stopLoss"), 0.01);
    }

    @Test
    void preservesRequestedPeStopLossWhenTargetsAreAboveEntry() {
        Map<String, Object> result = parser.parse("""
                BUY PIIND 2500 PE above 93
                TARGET 110 135 170
                SL 65
                LOTS 2
                """);

        assertNotNull(result);
        assertEquals("PIIND", result.get("symbol"));
        assertEquals(93.0, (Double) result.get("entry"), 0.01);
        assertEquals(65.0, (Double) result.get("stopLoss"), 0.01);
        assertEquals(2, result.get("quantity"));
    }

    @Test
    void retainsValidDirectionalStopLoss() {
        Map<String, Object> result = parser.parse("""
                BUY EICHERMOT 7400 CE ABOVE 175
                TARGET :- 190 / 205
                SL :- 160
                """);

        assertNotNull(result);
        assertEquals(160.0, (Double) result.get("stopLoss"), 0.01);
    }

    @Test
    void parsesQuickSignalWithHyphenInSymbol() {
        Map<String, Object> result = parser.parse("BAJAJ-AUTO 10100 CE Lots 1");

        assertNotNull(result);
        assertEquals("BAJAJ-AUTO", result.get("symbol"));
        assertEquals("10100", result.get("strike"));
        assertEquals("CE", result.get("optionType"));
        assertEquals(true, result.get("quickTrade"));
        assertEquals(1, result.get("quantity"));
    }

    @Test
    void enablesTslWhenTelegramSignalExplicitlyRequestsIt() {
        Map<String, Object> result = parser.parse("""
                BUY BAJAJ-AUTO 10100 CE ABOVE 120
                TARGET :- 130
                SL :- 110
                TSL
                """);

        assertNotNull(result);
        assertEquals(true, result.get("tslEnabled"));
    }

    @Test
    void enablesTslByDefaultForMultipleTargetsAndMultipleLots() {
        Map<String, Object> result = parser.parse("""
                BUY BAJAJ-AUTO 10100 CE ABOVE 120
                TARGET :- 130 / 140 / 150
                SL :- 110
                3 LOTS
                """);

        assertNotNull(result);
        assertEquals(3, result.get("quantity"));
        assertEquals(true, result.get("tslEnabled"));
    }

    @Test
    void doesNotEnableDefaultTslForOneLot() {
        Map<String, Object> result = parser.parse("""
                BUY BAJAJ-AUTO 10100 CE ABOVE 120
                TARGET :- 130 / 140
                SL :- 110
                LOTS 1
                """);

        assertNotNull(result);
        assertEquals(1, result.get("quantity"));
        assertNull(result.get("tslEnabled"));
    }

    @Test
    void preservesLotsDirectiveOnLineAfterStopLoss() {
        Map<String, Object> result = parser.parse("""
                BUY TATAELXSI 3750 CE above 68
                TARGET 90
                SL 35
                LOTS 2
                """);

        assertNotNull(result);
        assertEquals(2, result.get("quantity"));
        assertEquals(35.0, (Double) result.get("stopLoss"), 0.01);
    }

    @Test
    void parsesStockBazaariSignalAndKeepsTheContractMonth() {
        Map<String, Object> result = parser.parse("""
                New Trade Opportunity – Delivered as part of your subscription plan

                📈 Trade: LODHA AUG 1160 CE
                📍 Trigger Price: BUY ABOVE 38.3
                🎯 Target: 40.5/43/46
                🛑 SL: 32
                """);

        assertNotNull(result);
        assertEquals("StockBazaari", result.get("source"));
        assertEquals("LODHA", result.get("symbol"));
        assertEquals("1160", result.get("strike"));
        assertEquals("CE", result.get("optionType"));
        assertEquals(38.3, (Double) result.get("entry"), 0.01);
        assertEquals("40.5", result.get("target1"));
        assertEquals("43", result.get("target2"));
        assertEquals("46", result.get("target3"));
        assertEquals(32.0, (Double) result.get("stopLoss"), 0.01);
        assertEquals(8, result.get("expiryMonth"));
        assertNull(result.get("expiry"));
    }

    @Test
    void parsesStockBazaariEquityAsDeliveryTradeWithTsl() {
        Map<String, Object> result = parser.parse("""
                New Trade Opportunity
                Trade: RELIANCE
                Trigger Price: BUY ABOVE 1450.50
                Target: 1475/1500/1530
                SL: 1425
                """);

        assertNotNull(result);
        assertEquals("StockBazaari", result.get("source"));
        assertEquals("RELIANCE", result.get("symbol"));
        assertEquals("NC", result.get("exchange"));
        assertNull(result.get("strike"));
        assertNull(result.get("optionType"));
        assertEquals(1450.50, (Double) result.get("entry"), 0.01);
        assertEquals(false, result.get("intraday"));
        assertEquals(true, result.get("tslEnabled"));
    }

    @Test
    void distinguishesMonthAndYearFromAnExplicitDay() {
        String message = """
                BUY MOTHERSON 180 CE above 4
                TARGET 4.50 5.50
                SL 3
                %s
                LOTS 1
                """;

        Map<String, Object> monthOnly = parser.parse(message.formatted("JAN EXPIRY"));
        assertEquals(1, monthOnly.get("expiryMonth"));
        assertEquals(1, monthOnly.get("quantity"));
        assertNull(monthOnly.get("expiry"));

        Map<String, Object> monthAndYear = parser.parse(message.formatted("JANUARY 2027 EXPIRY"));
        assertEquals(1, monthAndYear.get("expiryMonth"));
        assertEquals(2027, monthAndYear.get("expiryYear"));
        assertNull(monthAndYear.get("expiry"));

        Map<String, Object> explicitDay = parser.parse(message.formatted("25 JAN 2027 EXPIRY"));
        assertEquals("25/01/2027", explicitDay.get("expiry"));
        assertFalse(explicitDay.containsKey("expiryMonth"));
        assertEquals("25/01/2027", parser.parse(message.formatted("25JAN2027 EXPIRY")).get("expiry"));
    }
}
