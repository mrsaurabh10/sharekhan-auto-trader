package org.com.sharekhan.ng;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.TreeMap;

final class Positions {
    private static final DateTimeFormatter EXPIRY = DateTimeFormatter.ofPattern("dd/MM/uuuu")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");

    private Positions() {}

    static JSONArray futures(JSONArray rows) throws JSONException {
        var items = new TreeMap<LocalDate, JSONObject>();
        var today = LocalDate.now(MARKET_ZONE);
        for (int i = 0; i < rows.length(); i++) {
            var row = rows.getJSONObject(i);
            if (!"NATURALGAS".equalsIgnoreCase(row.optString("tradingSymbol"))
                    || !"MX".equalsIgnoreCase(row.optString("exchange"))
                    || !row.optString("instrumentType").startsWith("F")
                    || row.optInt("scripCode") <= 0) continue;
            try {
                String expiry = row.getString("expiry");
                LocalDate day = LocalDate.parse(expiry, EXPIRY);
                if (day.isAfter(today)) items.put(day, new JSONObject().put("id", row.getInt("scripCode")).put("expiry", expiry));
            } catch (DateTimeParseException ignored) {
                // Skip incomplete script-master records.
            }
        }
        return new JSONArray(items.values());
    }

    private record Key(long userId, long accountId, int optionId) {}

    static JSONObject populate(JSONObject screen, JSONArray executions, JSONObject marks, Instant now) throws JSONException {
        var groups = new LinkedHashMap<Key, Position>();
        for (int i = 0; i < executions.length(); i++) {
            var row = executions.getJSONObject(i);
            int code = row.optInt("scripCode");
            var key = new Key(row.optLong("appUserId"), row.optLong("brokerAccountId"), code);
            if (code <= 0 || key.userId() <= 0 || key.accountId() <= 0 || row.optLong("quantity") <= 0) continue;
            groups.computeIfAbsent(key, ignored -> new Position(row)).add(row, marks.optJSONObject(Integer.toString(code)), now);
        }
        var positions = new JSONArray();
        var sum = BigDecimal.ZERO;
        boolean complete = true;
        boolean fresh = true;
        for (var position : groups.values()) {
            positions.put(position.json(now));
            BigDecimal pnl = position.pnl();
            if (pnl == null) complete = false;
            else sum = sum.add(pnl);
            fresh &= position.fresh(now);
        }
        return screen.put("positions", positions).put("pnlFresh", fresh)
                .put("runningPnl", complete ? sum.setScale(2, RoundingMode.HALF_UP) : JSONObject.NULL);
    }

    private static final class Position {
        private final JSONObject contract;
        private long revision;
        private int lots;
        private long units;
        private BigDecimal cost = BigDecimal.ZERO;

        private boolean costKnown = true;
        private boolean pendingExit;
        private boolean failedExit;
        private boolean brokerLimit;
        private boolean brokerLimitCancellable;
        private boolean brokerCancelPending;
        private final LinkedHashSet<String> brokerOrderIds = new LinkedHashSet<>();
        private Instant observed;
        private BigDecimal cmp;
        private Double limit;
        private String limitId;

        Position(JSONObject row) {
            contract = row;
        }

        void add(JSONObject row, JSONObject mark, Instant now) throws JSONException {
            revision = Math.max(revision, row.getLong("id"));
            lots += row.getInt("lots");
            long quantity = row.getLong("quantity");
            units += quantity;
            if (row.isNull("actualEntryPrice")) costKnown = false;
            else cost = cost.add(decimal(row, "actualEntryPrice").multiply(BigDecimal.valueOf(quantity)));
            if (mark != null && observed == null && !mark.isNull("price")) {
                Instant tick = time(mark.optString("time"));
                BigDecimal price = decimal(mark, "price");
                if (tick != null && !tick.isAfter(now) && price.signum() > 0) {
                    observed = tick;
                    cmp = price;
                }
            }
            String status = row.optString("status", "EXECUTED");
            pendingExit |= "EXIT_TRIGGERED".equals(status) || "EXIT_ORDER_PLACED".equals(status);
            failedExit |= "EXIT_FAILED".equals(status);
            brokerLimit |= row.optBoolean("brokerLimit");
            brokerLimitCancellable |= row.optBoolean("brokerLimitCancellable");
            brokerCancelPending |= row.optBoolean("brokerCancelPending");
            if (!row.isNull("brokerLimitOrderId")) brokerOrderIds.add(row.getString("brokerLimitOrderId"));
            if (!row.isNull("appNgLimitPrice")) {
                limit = row.getDouble("appNgLimitPrice");
                limitId = row.getString("appNgLimitId");
            }
        }

        BigDecimal pnl() {
            return cmp == null || !costKnown ? null
                    : cmp.multiply(BigDecimal.valueOf(units)).subtract(cost).setScale(2, RoundingMode.HALF_UP);
        }

        boolean fresh(Instant now) {
            return observed != null && !observed.isBefore(now.minusSeconds(15));
        }

        JSONObject json(Instant now) throws JSONException {
            BigDecimal pnl = pnl();
            return new JSONObject().put("revision", revision).put("optionId", contract.getInt("scripCode"))
                    .put("brokerAccountId", contract.getLong("brokerAccountId")).put("appUserId", contract.getLong("appUserId"))
                    .put("userLabel", contract.getString("userLabel")).put("brokerLabel", contract.getString("brokerLabel"))
                    .put("strike", contract.getDouble("strikePrice")).put("side", contract.getString("optionType"))
                    .put("expiry", contract.getString("expiry")).put("lots", lots)
                    .put("average", costKnown ? cost.divide(BigDecimal.valueOf(units), 8, RoundingMode.HALF_UP) : JSONObject.NULL)
                    .put("cmp", cmp == null ? JSONObject.NULL : cmp)
                    .put("pnl", pnl == null ? JSONObject.NULL : pnl).put("fresh", fresh(now))
                    .put("pendingExit", pendingExit).put("failedExit", failedExit)
                    .put("brokerLimit", brokerLimit).put("brokerLimitCancellable", brokerLimitCancellable)
                    .put("brokerCancelPending", brokerCancelPending).put("brokerLimitOrderIds", String.join(", ", brokerOrderIds))
                    .put("workingLimit", limit == null ? JSONObject.NULL : limit)
                    .put("limitId", limitId == null ? JSONObject.NULL : limitId);
        }
    }

    private static BigDecimal decimal(JSONObject row, String key) throws JSONException {
        return new BigDecimal(row.getString(key));
    }

    private static Instant time(String timestamp) {
        try {
            return Instant.parse(timestamp);
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }
}
