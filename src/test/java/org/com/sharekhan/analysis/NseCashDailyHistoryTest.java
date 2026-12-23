package org.com.sharekhan.analysis;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class NseCashDailyHistoryTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 23);
    private static final String CSV = """
            TradDt,BizDt,Sgmt,Src,FinInstrmTp,FinInstrmId,ISIN,TckrSymb,SctySrs,FinInstrmNm,OpnPric,HghPric,LwPric,ClsPric,PrvsClsgPric,TtlTradgVol
            2026-12-23,2026-12-23,CM,NSE,STK,1333,INE040A01034,HDFCBANK,EQ,"HDFC BANK, LTD",864,870,860,865,863.85,19735004
            2026-12-23,2026-12-23,CM,NSE,STK,76,INE099Z01011,OTHER,BE,OTHER,5,8,5,8,5,500
            """;

    @Test
    void acceptsPublishedEquityBarsAndPreservesIdentityAndPreviousClose() {
        var rows = NseCashDailyHistory.parse(CSV, DAY);
        assertEquals(1, rows.size());
        var row = rows.getFirst();
        assertEquals("1333", row.securityId());
        assertEquals("INE040A01034", row.isin());
        assertEquals(DAY, row.candle().date());
        assertEquals(865, row.candle().close());
        assertEquals(863.85, row.previousClose());
        assertEquals(19735004L, row.candle().volume());
    }

    @Test
    void rejectsArchivesForAnotherSession() {
        assertThrows(IllegalArgumentException.class, () -> NseCashDailyHistory.parse(CSV, DAY.minusDays(1)));
    }

    @Test
    void verifiedCalendarCoversNextYearAndSkipsRegularSessionHolidays() {
        var sessions = new SwingSessions();
        assertTrue(sessions.regular(LocalDate.of(2027, 1, 4)));
        assertFalse(sessions.regular(LocalDate.of(2027, 1, 26)));
        assertFalse(sessions.regular(LocalDate.of(2026, 12, 25)));
        assertEquals(LocalDate.of(2026, 12, 28), sessions.next(LocalDate.of(2026, 12, 24)));
    }
}
