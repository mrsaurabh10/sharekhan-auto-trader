package org.com.sharekhan.service;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import org.com.sharekhan.entity.MStockInstrumentEntity;
import org.springframework.stereotype.Component;
import java.io.*;
import java.net.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.zip.GZIPInputStream;

/** Fill missing Type-A option ticks only from an exact matching official Type-B contract. */
@Component
public class MStockOptionTickMetadata {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final DateTimeFormatter EXPIRY=new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("ddMMMuuuu").toFormatter(Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT);
    public int enrich(List<MStockInstrumentEntity> rows,String apiKey,String token) throws IOException {
        if(rows.stream().noneMatch(this::needsTick))return 0;
        if(apiKey==null||apiKey.isBlank()||token==null||token.isBlank())throw new IOException("Saved master session unavailable");
        byte[] data=download(apiKey,token);return merge(rows,data);
    }
    byte[] download(String apiKey,String token)throws IOException {
        var c=(HttpURLConnection)URI.create("https://api.mstock.trade/openapi/typeb/instruments/OpenAPIScripMaster").toURL().openConnection();
        c.setInstanceFollowRedirects(false);c.setRequestMethod("GET");c.setConnectTimeout(15000);c.setReadTimeout(60000);
        c.setRequestProperty("X-Mirae-Version","1");c.setRequestProperty("Authorization","Bearer "+token);c.setRequestProperty("X-PrivateKey",apiKey);
        try {
            if(c.getResponseCode()!=200)throw new IOException("Alternate master unavailable");
            try(InputStream raw=c.getInputStream();InputStream in="gzip".equalsIgnoreCase(c.getContentEncoding())?new GZIPInputStream(raw):raw) {
                byte[] data=in.readNBytes(50_000_001);if(data.length>50_000_000)throw new IOException("Alternate master too large");return data;
            }
        }finally{c.disconnect();}
    }
    int merge(List<MStockInstrumentEntity> rows,byte[] data)throws IOException {
        var wanted=new HashMap<String,MStockInstrumentEntity>();
        for(var row:rows)if(needsTick(row))wanted.put(row.getExchange()+":"+row.getInstrumentToken(),row);
        var ticks=new HashMap<String,Double>();var conflicts=new HashSet<String>();var seen=new HashMap<String,String>();
        try(var parser=JSON.getFactory().createParser(data)) {
            if(parser.nextToken()!=JsonToken.START_ARRAY)throw new IOException("Alternate master must be an array");
            int count=0;
            while(parser.nextToken()!=JsonToken.END_ARRAY) {
                if(parser.currentToken()!=JsonToken.START_OBJECT||++count>250_000)throw new IOException("Invalid alternate master");
                JsonNode node=JSON.readTree(parser);String key=node.path("exch_seg").asText()+":"+node.path("token").asText();
                var row=wanted.get(key);if(row==null)continue;
                var fingerprint=fingerprint(node);var previous=seen.putIfAbsent(key,fingerprint);
                if(previous!=null&&!previous.equals(fingerprint)){conflicts.add(key);continue;}
                if(matches(row,node))ticks.put(key,node.path("tick_size").asDouble());
            }
            if(parser.nextToken()!=null)throw new IOException("Unexpected alternate master content");
        }
        int changed=0;
        for(var entry:ticks.entrySet())if(!conflicts.contains(entry.getKey())){wanted.get(entry.getKey()).setTickSize(entry.getValue());changed++;}
        return changed;
    }
    private static String fingerprint(JsonNode node) {
        try{return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(node.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    private boolean needsTick(MStockInstrumentEntity row) {
        return row!=null&&row.getTickSize()==null&&row.getInstrumentToken()!=null
                &&Set.of("NFO","BFO").contains(Objects.toString(row.getExchange(),""))
                &&Set.of("CE","PE").contains(Objects.toString(row.getInstrumentType(),""))
                &&Set.of("OPTIDX","OPTSTK").contains(Objects.toString(row.getSegment(),""));
    }
    private boolean matches(MStockInstrumentEntity row,JsonNode n) {
        try {
            double tick=n.path("tick_size").asDouble(Double.NaN);
            return row.getInstrumentKey().equals(row.getExchange()+":"+row.getTradingSymbol())
                    &&row.getTradingSymbol().equals(n.path("name").asText())
                    &&Objects.equals(row.getName(),n.path("symbol").asText())
                    &&row.getTradingSymbol().endsWith(row.getInstrumentType())
                    &&row.getSegment().equals(n.path("instrumenttype").asText())
                    &&row.getLotSize()!=null&&row.getLotSize()>0&&row.getLotSize()==Integer.parseInt(n.path("lotsize").asText())
                    &&row.getStrike()!=null&&Double.isFinite(row.getStrike())&&row.getStrike()>0
                    &&Double.compare(row.getStrike(),Double.parseDouble(n.path("strike").asText()))==0
                    &&LocalDate.parse(row.getExpiry()).equals(LocalDate.parse(n.path("expiry").asText(),EXPIRY))
                    &&Double.isFinite(tick)&&tick>0;
        }catch(RuntimeException invalid){return false;}
    }
}
