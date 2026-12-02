package org.com.sharekhan.service.broker;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Set;
import org.com.sharekhan.entity.MStockInstrumentEntity;
import org.json.*;

/** Accept broker display aliases only when the master token and full contract agree. */
final class MStockOrderIdentity {
    private MStockOrderIdentity() {}
    static boolean tagMatches(JSONObject row, String tag) {
        Object value=row.opt("tag");
        if(value instanceof String text)return tag.equals(text);
        if(value instanceof JSONArray tags)return tags.length()==1 && tag.equals(tags.opt(0));
        return false;
    }
    static boolean matches(MStockInstrumentEntity master, JSONObject row, String product) {
        try {
            String symbol=row.getString("tradingsymbol"), exchange=row.getString("exchange");
            boolean exact=master.getTradingSymbol().equals(symbol)&&master.getExchange().equals(exchange);
            boolean derivative=Set.of("NFO","BFO").contains(master.getExchange());
            boolean token=row.has("instrument_token") && master.getInstrumentToken()!=null
                    && new BigDecimal(row.get("instrument_token").toString()).longValueExact()==master.getInstrumentToken();
            if(row.has("instrument_token") && !token)return false;
            if(!exact) {
                if(!derivative || !token || !Set.of("CE","PE").contains(master.getInstrumentType()))return false;
                String display=master.getName()+"-"+LocalDate.parse(master.getExpiry()).format(DateTimeFormatter.ofPattern("ddMMMuuuu",Locale.ENGLISH))
                        +"-"+BigDecimal.valueOf(master.getStrike()).stripTrailingZeros().toPlainString()+"-"+master.getInstrumentType();
                if(!master.getTradingSymbol().equals(symbol)&&!display.equals(symbol))return false;
                String base="NFO".equals(master.getExchange())?"NSE":"BSE";
                if(!master.getExchange().equals(exchange)&&!base.equals(exchange))return false;
            }
            String actual=row.getString("product");
            return product.equals(actual) || derivative && "NRML".equals(product) && "MARGIN".equals(actual) && token;
        } catch(RuntimeException invalid) {return false;}
    }
}
