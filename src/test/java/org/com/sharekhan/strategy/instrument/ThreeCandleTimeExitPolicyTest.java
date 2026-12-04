package org.com.sharekhan.strategy.instrument;
import org.com.sharekhan.dto.*;
import org.com.sharekhan.entity.*;
import org.com.sharekhan.repository.*;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class ThreeCandleTimeExitPolicyTest {
 final StrategyCandleHistoryRepository candles=mock(StrategyCandleHistoryRepository.class);
 final ThreeCandleQuotes quotes=mock(ThreeCandleQuotes.class);
 final ThreeCandleTimeExitPolicy policy=new ThreeCandleTimeExitPolicy(candles,quotes,mock(TriggeredTradeSetupRepository.class),mock(ScriptMasterRepository.class));
 final LocalDateTime start=LocalDateTime.of(2026,12,3,13,37,42);
 TriggeredTradeSetupEntity trade;
 @BeforeEach void setup(){ReflectionTestUtils.setField(policy,"subscriptionIds","194, 195");trade=TriggeredTradeSetupEntity.builder().source("strategy:THREE_CANDLE_ATM").symbol("NIFTY").spotScripCode(20000).build();trade.setExecutionSettings(settings(194L,"NC","NIFTY","CE"));}
 org.com.sharekhan.execution.TradeExecutionSettings settings(Long id,String exchange,String symbol,String side){
  var r=new StrategyApplyRequest();r.setSubscriptionId(id);r.setExchange(exchange);r.setSymbol(symbol);
  var t=new TriggerRequest();t.setEntryPrice(100d);t.setStopLoss("PE".equals(side)?110d:90d);t.setOptionType(side);policy.configure(r,t);return t.getExecutionSettings();
 }
 @Test void explicitSubscriptionsOnly(){assertNull(settings(null,"NC","NIFTY","CE"));assertNull(settings(188L,"NC","NIFTY","CE"));assertNull(settings(194L,"MX","NATURALGAS","CE"));assertNull(settings(194L,"NC","BANKNIFTY","CE"));assertNotNull(settings(195L,"BC","SENSEX","PE"));}
 @Test void halfOriginalRiskAndUniqueGroups(){var c=trade.getExecutionSettings();assertEquals(15,c.getTimeExitMinutes());assertEquals(105d,c.getTimeExitProgressPrice());assertEquals(95d,settings(195L,"BC","SENSEX","PE").getTimeExitProgressPrice());assertNotEquals(c.getTimeExitGroupId(),settings(194L,"NC","NIFTY","CE").getTimeExitGroupId());assertTrue(ThreeCandleTimeExitPolicy.owns(trade));trade.setSource("strategy:NIFTY_THREE_CANDLE_ATM");assertFalse(ThreeCandleTimeExitPolicy.owns(trade));}
 @Test void fillAlignedDeadline(){assertEquals(start.withMinute(55).withSecond(0),ThreeCandleTimeExitPolicy.deadline(start,15));var exact=start.withMinute(40).withSecond(0);assertEquals(exact.plusMinutes(15),ThreeCandleTimeExitPolicy.deadline(exact,15));}
 List<StrategyCandleHistoryEntity> series(){var bs=new ArrayList<StrategyCandleHistoryEntity>();for(int m:new int[]{35,40,45,50})bs.add(StrategyCandleHistoryEntity.builder().candleTime(start.withMinute(m).withSecond(0)).openPrice(100).closePrice(101).lowPrice(99).highPrice(102).build());return bs;}
 void bars(List<StrategyCandleHistoryEntity> bs){when(candles.findTop250ByInstrumentKeyOrderByCandleTimeDesc("NC:20000")).thenReturn(bs);}
 @Test void contiguousBarsPermitTimeout(){bars(series());assertTrue(policy.history(trade,start,ThreeCandleTimeExitPolicy.deadline(start,15)).ready());}
 @Test void missingOrZeroRangeBarsWait(){var bs=series();bs.remove(1);bars(bs);assertFalse(policy.history(trade,start,start.withMinute(55).withSecond(0)).ready());bs=series();bs.get(1).setHighPrice(100);bs.get(1).setLowPrice(100);bs.get(1).setClosePrice(100);bars(bs);assertFalse(policy.history(trade,start,start.withMinute(55).withSecond(0)).ready());}
 @Test void partialEntryBarCannotInventOrdering(){var bs=series();bs.getFirst().setHighPrice(105);bars(bs);var e=policy.history(trade,start,start.withMinute(55).withSecond(0));assertFalse(e.ready());assertNull(e.progressAt());}
 @Test void postEntryProgressSurvivesRetracement(){var bs=series();bs.get(1).setHighPrice(105);bars(bs);assertEquals(start.withMinute(45).withSecond(0),policy.history(trade,start,start.withMinute(55).withSecond(0)).progressAt());}
 @Test void futureBarCannotCancelTimeout(){var bs=series();bs.add(StrategyCandleHistoryEntity.builder().candleTime(start.withMinute(55).withSecond(0)).openPrice(100).closePrice(106).lowPrice(99).highPrice(110).build());bars(bs);assertNull(policy.history(trade,start,start.withMinute(55).withSecond(0)).progressAt());assertTrue(policy.history(trade,start,start.withMinute(55).withSecond(0)).ready());}
 @Test void untrustedCacheCannotGrantProgress(){when(quotes.cached(20000,"NC")).thenReturn(null);assertNull(policy.observation(trade,start).price());}

 @Test void entryStopIsSeparatelyOptedInAndRetainsOriginalSLAndTarget(){
  ReflectionTestUtils.setField(policy,"entryStopSubscriptionIds","194");
  trade.setExecutionSettings(settings(194L,"NC","NIFTY","CE"));trade.setUseSpotForSl(true);trade.setEntryPrice(100d);trade.setStopLoss(90d);trade.setTarget1(110d);
  assertTrue(ThreeCandleTimeExitPolicy.entryStopEnabled(trade));assertEquals(90d,ThreeCandleTimeExitPolicy.effectiveSpotStop(trade));
  trade.setTrailingSl(100d);assertEquals(100d,ThreeCandleTimeExitPolicy.effectiveSpotStop(trade));assertEquals(90d,trade.getStopLoss());assertEquals(110d,trade.getTarget1());
  trade.setStopLoss(103d);assertEquals(103d,ThreeCandleTimeExitPolicy.effectiveSpotStop(trade));
  trade.setTrailingSl(Double.NaN);assertEquals(103d,ThreeCandleTimeExitPolicy.effectiveSpotStop(trade));
  trade.setExecutionSettings(settings(195L,"BC","SENSEX","PE"));assertFalse(ThreeCandleTimeExitPolicy.entryStopEnabled(trade));
 }
 @Test void putEntryStopNeverLoosensAndOtherPoliciesIgnoreItsField(){
  ReflectionTestUtils.setField(policy,"entryStopSubscriptionIds","194");trade.setExecutionSettings(settings(194L,"NC","NIFTY","PE"));
  trade.setOptionType("PE");trade.setUseSpotForSl(true);trade.setEntryPrice(100d);trade.setStopLoss(110d);trade.setTrailingSl(100d);
  assertEquals(100d,ThreeCandleTimeExitPolicy.effectiveSpotStop(trade));trade.setTrailingSl(98d);assertEquals(98d,ThreeCandleTimeExitPolicy.effectiveSpotStop(trade));
  trade.setExecutionSettings(settings(195L,"BC","SENSEX","PE"));assertEquals(110d,ThreeCandleTimeExitPolicy.effectiveSpotStop(trade));
 }
}
