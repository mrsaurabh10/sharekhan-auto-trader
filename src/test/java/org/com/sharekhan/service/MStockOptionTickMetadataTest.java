package org.com.sharekhan.service;

import org.com.sharekhan.entity.MStockInstrumentEntity;
import org.json.*;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MStockOptionTickMetadataTest {
    final MStockOptionTickMetadata service=new MStockOptionTickMetadata();
    MStockInstrumentEntity row(){return MStockInstrumentEntity.builder().instrumentToken(822773L).instrumentKey("BFO:SENSEX26D0383500PE")
            .exchange("BFO").name("SENSEX").tradingSymbol("SENSEX26D0383500PE").instrumentType("PE").segment("OPTIDX")
            .lotSize(20).strike(83500d).expiry("2026-12-03").build();}
    JSONObject alternate(){return new JSONObject().put("token","822773").put("symbol","SENSEX").put("name","SENSEX26D0383500PE")
            .put("exch_seg","BFO").put("expiry","03Dec2026").put("strike","83500").put("lotsize","20").put("instrumenttype","OPTIDX").put("tick_size","0.05");}
    byte[] data(JSONObject... rows){return new JSONArray(Arrays.asList(rows)).toString().getBytes(StandardCharsets.UTF_8);}
    @Test void enrichesExactOfficialContractWithoutChangingOtherFields()throws Exception {
        var row=row();assertEquals(1,service.merge(List.of(row),data(alternate())));assertEquals(.05,row.getTickSize());
        assertEquals(20,row.getLotSize());assertEquals("2026-12-03",row.getExpiry());assertEquals(83500,row.getStrike());
    }
    @Test void rejectsEveryIdentityMismatchAndInvalidTick()throws Exception {
        for(String field:List.of("token","symbol","name","exch_seg","expiry","strike","lotsize","instrumenttype","tick_size")) {
            var row=row();var wrong=alternate().put(field,switch(field){case"strike"->"83600";case"lotsize"->"25";case"tick_size"->"0";default->"WRONG";});
            assertEquals(0,service.merge(List.of(row),data(wrong)),field);assertNull(row.getTickSize());
        }
    }
    @Test void preservesExplicitTicksAndRejectsDuplicateConflictsAndMalformedDownloadsAtomically()throws Exception {
        var explicit=row();explicit.setTickSize(.1);assertEquals(0,service.merge(List.of(explicit),data(alternate())));assertEquals(.1,explicit.getTickSize());
        var conflict=row();assertEquals(0,service.merge(List.of(conflict),data(alternate(),alternate().put("tick_size",".1"))));assertNull(conflict.getTickSize());
        var malformed=row();byte[] partial=(new String(data(alternate()),StandardCharsets.UTF_8)+"junk").getBytes(StandardCharsets.UTF_8);
        assertThrows(java.io.IOException.class,()->service.merge(List.of(malformed),partial));assertNull(malformed.getTickSize());
    }
    @Test void supportsRealNiftyFormatAndNeverInfersCashOrFutureTicks()throws Exception {
        var nifty=row();nifty.setInstrumentToken(64061L);nifty.setInstrumentKey("NFO:NIFTY26DEC25650PE");nifty.setExchange("NFO");
        nifty.setName("NIFTY");nifty.setTradingSymbol("NIFTY26DEC25650PE");nifty.setExpiry("2026-12-29");nifty.setStrike(25650d);nifty.setLotSize(65);
        var exact=alternate().put("token","64061").put("exch_seg","NFO").put("name",nifty.getTradingSymbol()).put("symbol","NIFTY")
                .put("expiry","29Dec2026").put("strike","25650").put("lotsize","65");
        assertEquals(1,service.merge(List.of(nifty),data(exact)));assertEquals(.05,nifty.getTickSize());
        var future=row();future.setInstrumentType("FUT");assertEquals(0,service.merge(List.of(future),data(alternate())));assertNull(future.getTickSize());
    }
    @Test void impossibleAlternateExpiryCannotNormalizeToAnotherContract()throws Exception {
        var row=row();row.setExpiry("2026-02-28");
        assertEquals(0,service.merge(List.of(row),data(alternate().put("expiry","31Feb2026"))));assertNull(row.getTickSize());
    }

}
