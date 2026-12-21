package org.com.sharekhan.strategy;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.com.sharekhan.strategy.FnoBtstScanner.Signal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FnoBtstRulesTest {
    @Test
    void onlyAcceptsEntriesDuringThe1515Minute() {
        assertFalse(FnoBtstRules.entryWindow(LocalTime.of(15, 14, 59)));
        assertTrue(FnoBtstRules.entryWindow(LocalTime.of(15, 15)));
        assertTrue(FnoBtstRules.entryWindow(LocalTime.of(15, 15, 59)));
        assertFalse(FnoBtstRules.entryWindow(LocalTime.of(15, 16)));
        assertEquals(LocalTime.of(9, 20), FnoBtstRules.EXIT);
    }

    @Test
    void returnsOnlyTheFiveHighestVolumesWithDeterministicTies() {
        var result = FnoBtstScanner.topByVolume(List.of(new Signal("F", 1000, 20),
                new Signal("E", 100, 30), new Signal("B", 10, 100), new Signal("A", 200, 100),
                new Signal("D", 100, 40), new Signal("C", 100, 90)));
        assertEquals(List.of("A", "B", "C", "D", "E"), result.stream().map(Signal::symbol).toList());
    }

    @Test
    void dailyTrendAndRisingMomentumStillRequireUnusualVolume() {
        var indicators = mock(IndicatorService.class);
        var day = LocalDate.of(2026, 12, 22);
        var bars = new ArrayList<StrategyCandle>();
        for (int i = 0; i < 50; i++) {
            bars.add(new StrategyCandle(day.minusDays(50L - i), LocalTime.MIDNIGHT, 100, 104, 98, 101, 100L));
        }
        bars.add(new StrategyCandle(day, FnoBtstRules.SCAN, 101, 110, 100, 108, 150L));
        var rsi = series(56);
        rsi[37] = 47;
        rsi[46] = 65;
        rsi[50] = 61;
        when(indicators.computeRsi(bars, 14)).thenReturn(rsi);
        when(indicators.computeEma(bars, 20)).thenReturn(series(105));
        when(indicators.computeEma(bars, 50)).thenReturn(series(100));
        when(indicators.computeSupertrend(bars, 10, 3)).thenReturn(series(98));
        var fast = series(105);
        fast[50] = 106;
        when(indicators.computeEma(bars, 12)).thenReturn(fast);
        when(indicators.computeEma(bars, 26)).thenReturn(series(100));

        assertTrue(FnoBtstRules.matches(bars, indicators, 1.5));
        assertFalse(FnoBtstRules.matches(bars, indicators, 1.51));
        rsi[50] = 48;
        assertFalse(FnoBtstRules.matches(bars, indicators, 1.5));
    }

    private double[] series(double value) {
        var values = new double[51];
        Arrays.fill(values, value);
        return values;
    }

    @Test
    void usesIntradayLastPriceInsteadOfThePreviousCloseForThePartialDailyBar() {
        var snapshot = LocalDateTime.of(2026, 12, 22, 15, 15, 5);
        var quote = new JSONObject("""
                {
                  "last_price": 104.0, "volume": 625000, "last_trade_time": "22/12/2026 15:15:04",
                  "ohlc": {"open": 100.0, "high": 105.0, "low": 99.0, "close": 98.0}
                }
                """);
        var bar = FnoBtstScanner.currentBar(quote, snapshot).orElseThrow();
        assertEquals(104.0, bar.close());
        assertEquals(625000L, bar.volume());
        assertTrue(FnoBtstScanner.currentBar(quote, snapshot.plusMinutes(3)).isEmpty());
        assertTrue(FnoBtstScanner.currentBar(quote, snapshot.minusSeconds(2)).isEmpty());
    }
}
