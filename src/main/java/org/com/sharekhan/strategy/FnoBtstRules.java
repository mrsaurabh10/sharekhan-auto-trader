package org.com.sharekhan.strategy;

import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;

public final class FnoBtstRules {
    public static final String TEMPLATE_ID = "FNO_BTST_ATM_CE";
    public static final String SOURCE = "strategy:" + TEMPLATE_ID;
    public static final LocalTime SCAN = LocalTime.of(15, 15);
    public static final LocalTime EXIT = LocalTime.of(9, 20);

    private FnoBtstRules() {}

    public static boolean tradingDay(org.com.sharekhan.service.NseMarketCalendar calendar, java.time.LocalDate day) {
        return calendar.isTradingDay(day) && !org.com.sharekhan.analysis.SwingSessions.exchangeHoliday(day);
    }

    public static boolean entryWindow(LocalTime time) {
        return !time.isBefore(SCAN) && time.isBefore(SCAN.plusMinutes(1));
    }

    static boolean matches(List<StrategyCandle> bars, IndicatorService indicators, double volumeMultiple) {
        if (bars.size() < 51) return false;
        int last = bars.size() - 1;
        StrategyCandle today = bars.getLast();
        if (today.close() <= today.open() || !today.hasVolume()) return false;
        var volumeWindow = bars.subList(last - 20, last);
        if (volumeWindow.stream().anyMatch(bar -> !bar.hasVolume())) return false;
        double averageVolume = volumeWindow.stream().mapToLong(StrategyCandle::volume).average().orElseThrow();
        if (today.volume() < volumeMultiple * averageVolume) return false;
        double ema20 = indicators.computeEma(bars, 20)[last];
        double ema50 = indicators.computeEma(bars, 50)[last];
        double[] rsi = indicators.computeRsi(bars, 14);
        return today.close() > ema20 && ema20 > ema50 && rsi[last] >= 50 && rsi[last] <= 65
                && today.close() > indicators.computeSupertrend(bars, 10, 3)[last]
                && macdHistogram(bars, indicators) > 0
                && stochasticK(rsi, last) > stochasticK(rsi, last - 1);
    }

    private static double macdHistogram(List<StrategyCandle> bars, IndicatorService indicators) {
        double[] fast = indicators.computeEma(bars, 12);
        double[] slow = indicators.computeEma(bars, 26);
        double signal = 0;
        double macd = 0;
        for (int i = 25; i < bars.size(); i++) {
            macd = fast[i] - slow[i];
            if (i < 34) signal += macd / 9;
            else signal += (macd - signal) * 0.2;
        }
        return macd - signal;
    }

    private static double stochasticK(double[] rsi, int end) {
        double total = 0;
        for (int i = end - 2; i <= end; i++) {
            double min = Arrays.stream(rsi, i - 13, i + 1).min().orElseThrow();
            double max = Arrays.stream(rsi, i - 13, i + 1).max().orElseThrow();
            if (!(max > min)) return Double.NaN;
            total += (rsi[i] - min) / (max - min);
        }
        return total / 3;
    }
}
