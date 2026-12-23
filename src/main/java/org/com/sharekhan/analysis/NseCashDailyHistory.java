package org.com.sharekhan.analysis;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.service.SharekhanHistoricalService.HistoricalCandle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.zip.ZipInputStream;

/** Published NSE equity bhavcopy bars, persisted independently of Dhan’s data. */
@Service
@Slf4j
public class NseCashDailyHistory {
    private static final int MAX_ARCHIVE = 4_000_000;
    private static final int MAX_CSV = 8_000_000;
    private static final int MIN_EQUITIES = 500;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final SwingSessions sessions;

    public NseCashDailyHistory(JdbcTemplate db, PlatformTransactionManager manager, SwingSessions sessions) {
        this.db = db;
        this.transactions = new TransactionTemplate(manager);
        this.sessions = sessions;
    }

    @PostConstruct
    void initialize() {
        db.execute("""
                CREATE TABLE IF NOT EXISTS nse_cash_daily_history (
                    session_date DATE NOT NULL, security_id VARCHAR(32) NOT NULL, symbol VARCHAR(64) NOT NULL,
                    isin VARCHAR(12) NOT NULL, open_price NUMERIC(20,8) NOT NULL, high_price NUMERIC(20,8) NOT NULL,
                    low_price NUMERIC(20,8) NOT NULL, close_price NUMERIC(20,8) NOT NULL,
                    previous_close NUMERIC(20,8) NOT NULL, traded_volume BIGINT NOT NULL,
                    PRIMARY KEY (session_date, security_id)
                )
                """);
    }

    public record EquityBar(String securityId, String symbol, String isin, HistoricalCandle candle, double previousClose) {}

    /** Cache only completed regular sessions. One validated file covers the entire NSE cash universe. */
    public synchronized void refreshRecent(LocalDate through) {
        for (LocalDate date = through.minusDays(7); !date.isAfter(through); date = date.plusDays(1)) {
            if (!sessions.regular(date)) continue;
            Integer count = db.queryForObject("SELECT count(*) FROM nse_cash_daily_history WHERE session_date=?", Integer.class, date);
            if (count != null && count >= MIN_EQUITIES) continue;
            try {
                var bars = fetch(date);
                transactions.executeWithoutResult(status -> db.batchUpdate("""
                        INSERT INTO nse_cash_daily_history(session_date,security_id,symbol,isin,open_price,high_price,
                            low_price,close_price,previous_close,traded_volume)
                        VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                        """, bars, 500, (statement, row) -> {
                    var bar = row.candle();
                    statement.setObject(1, bar.date());
                    statement.setString(2, row.securityId());
                    statement.setString(3, row.symbol());
                    statement.setString(4, row.isin());
                    statement.setBigDecimal(5, BigDecimal.valueOf(bar.open()));
                    statement.setBigDecimal(6, BigDecimal.valueOf(bar.high()));
                    statement.setBigDecimal(7, BigDecimal.valueOf(bar.low()));
                    statement.setBigDecimal(8, BigDecimal.valueOf(bar.close()));
                    statement.setBigDecimal(9, BigDecimal.valueOf(row.previousClose()));
                    statement.setLong(10, bar.volume());
                }));
                log.info("NSE_CASH_DAILY_HISTORY | session={} | equity_rows={}", date, bars.size());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException | RuntimeException unavailable) {
                log.warn("NSE cash archive unavailable for {}: {}", date, unavailable.getMessage());
            }
        }
    }

    private List<EquityBar> fetch(LocalDate date) throws IOException, InterruptedException {
        String name = "BhavCopy_NSE_CM_0_0_0_" + date.format(DateTimeFormatter.BASIC_ISO_DATE) + "_F_0000.csv";
        var request = HttpRequest.newBuilder(URI.create("https://nsearchives.nseindia.com/content/cm/" + name + ".zip"))
                .timeout(Duration.ofSeconds(15)).header("User-Agent", "Mozilla/5.0").GET().build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() != 200) throw new IOException("Archive HTTP " + response.statusCode());
            byte[] archive = body.readNBytes(MAX_ARCHIVE + 1);
            if (archive.length > MAX_ARCHIVE) throw new IOException("Archive exceeded the size limit");
            try (var zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
                var entry = zip.getNextEntry();
                if (entry == null || !name.equalsIgnoreCase(entry.getName()))
                    throw new IOException("Unexpected cash archive entry");
                byte[] csv = zip.readNBytes(MAX_CSV + 1);
                if (csv.length > MAX_CSV) throw new IOException("Cash archive CSV exceeded the size limit");
                var bars = parse(new String(csv, StandardCharsets.UTF_8), date);
                if (bars.size() < MIN_EQUITIES) throw new IOException("Incomplete NSE cash archive");
                return bars;
            }
        }
    }

    public Map<String, List<EquityBar>> readRecent(LocalDate through) {
        var result = new HashMap<String, List<EquityBar>>();
        db.query("""
                SELECT session_date,security_id,symbol,isin,open_price,high_price,low_price,close_price,previous_close,traded_volume
                FROM nse_cash_daily_history WHERE session_date BETWEEN ? AND ? ORDER BY session_date
                """, row -> {
            var candle = new HistoricalCandle(row.getObject(1, LocalDate.class), LocalTime.MIDNIGHT,
                    row.getDouble(5), row.getDouble(6), row.getDouble(7), row.getDouble(8), row.getLong(10));
            var bar = new EquityBar(row.getString(2), row.getString(3), row.getString(4), candle, row.getDouble(9));
            result.computeIfAbsent(bar.symbol(), ignored -> new ArrayList<>()).add(bar);
        }, through.minusDays(7), through);
        return result;
    }

    static List<EquityBar> parse(String csv, LocalDate date) {
        var lines = csv.lines().iterator();
        if (!lines.hasNext()) throw new IllegalArgumentException("Cash archive is empty");
        var header = splitCsv(lines.next().replace("\uFEFF", ""));
        for (String name : List.of("TradDt","BizDt","Sgmt","Src","FinInstrmTp","FinInstrmId","ISIN","TckrSymb","SctySrs",
                "OpnPric","HghPric","LwPric","ClsPric","PrvsClsgPric","TtlTradgVol"))
            if (!header.contains(name)) throw new IllegalArgumentException("Cash archive field missing: " + name);

        var equities = new LinkedHashMap<String, EquityBar>();
        while (lines.hasNext()) {
            var line = lines.next();
            if (line.isBlank()) continue;
            var fields = splitCsv(line);
            if (fields.size() < header.size() || !date.toString().equals(field(header, fields, "TradDt"))
                    || !date.toString().equals(field(header, fields, "BizDt")))
                throw new IllegalArgumentException("Cash archive does not match the requested session");
            if (!"CM".equals(field(header, fields, "Sgmt")) || !"NSE".equals(field(header, fields, "Src"))
                    || !"STK".equals(field(header, fields, "FinInstrmTp")) || !"EQ".equals(field(header, fields, "SctySrs"))) continue;
            String id = field(header, fields, "FinInstrmId"), isin = field(header, fields, "ISIN");
            String symbol = field(header, fields, "TckrSymb");
            if (!id.matches("[0-9]+") || !isin.matches("[A-Z]{2}[A-Z0-9]{10}") || symbol.isBlank()) continue;
            EquityBar bar;
            try {
                long volume = Long.parseLong(field(header, fields, "TtlTradgVol"));
                if (volume <= 0) continue;
                double open = price(header, fields, "OpnPric"), high = price(header, fields, "HghPric");
                double low = price(header, fields, "LwPric"), close = price(header, fields, "ClsPric");
                double previous = price(header, fields, "PrvsClsgPric");
                if (open <= 0 || close <= 0 || low <= 0 || previous <= 0 || high < Math.max(open, close)
                        || low > Math.min(open, close)) continue;
                var candle = new HistoricalCandle(date, LocalTime.MIDNIGHT, open, high, low, close, volume);
                bar = new EquityBar(id, symbol, isin, candle, previous);
            } catch (NumberFormatException missingPrice) {
                continue;
            }
            var prior = equities.putIfAbsent(id, bar);
            if (prior != null && !prior.equals(bar)) throw new IllegalArgumentException("Conflicting NSE cash rows");
        }
        return List.copyOf(equities.values());
    }

    private static String field(List<String> header, List<String> values, String name) {
        return values.get(header.indexOf(name)).trim();
    }

    private static double price(List<String> header, List<String> values, String name) {
        double price = new BigDecimal(field(header, values, name)).doubleValue();
        if (!Double.isFinite(price)) throw new IllegalArgumentException("Non-finite cash archive price");
        return price;
    }

    private static List<String> splitCsv(String line) {
        var fields = new ArrayList<String>();
        var value = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char character = line.charAt(i);
            if (character == '"') {
                if (quoted && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    value.append('"');
                    i++;
                } else quoted = !quoted;
            } else if (character == ',' && !quoted) {
                fields.add(value.toString());
                value.setLength(0);
            } else value.append(character);
        }
        if (quoted) throw new IllegalArgumentException("Unclosed quote in NSE cash archive");
        fields.add(value.toString());
        return fields;
    }
}
