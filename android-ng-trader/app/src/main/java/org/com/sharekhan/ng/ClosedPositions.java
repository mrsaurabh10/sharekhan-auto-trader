package org.com.sharekhan.ng;

import android.content.ContentValues;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.ZoneId;

final class ClosedPositions extends SQLiteOpenHelper {
    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");

    ClosedPositions(Context context) {
        super(context.getApplicationContext(), "closed-positions.db", null, 1);
    }

    static LocalDate today() {
        return LocalDate.now(MARKET_ZONE);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("""
                CREATE TABLE fills (
                    account TEXT NOT NULL, day TEXT NOT NULL, id INTEGER NOT NULL,
                    option_id INTEGER NOT NULL, strike REAL NOT NULL, side TEXT NOT NULL,
                    expiry TEXT NOT NULL, lots INTEGER NOT NULL, units INTEGER NOT NULL,
                    entry REAL NOT NULL, exit REAL NOT NULL, pnl REAL, exited_at TEXT NOT NULL,
                    PRIMARY KEY (account, day, id)
                )
                """);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        throw new IllegalStateException("Missing closed-position database migration");
    }

    void save(String account, LocalDate day, JSONArray executions) throws JSONException {
        var db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("fills", "account = ? AND day = ?", new String[]{account, day.toString()});
            for (int i = 0; i < executions.length(); i++) {
                var row = executions.getJSONObject(i);
                String exitedAt = row.optString("exitedAt");
                if (!exitedAt.startsWith(day + "T") || !"app_ng".equalsIgnoreCase(row.optString("source"))
                        || !row.optBoolean("simulator") || !"MX".equalsIgnoreCase(row.optString("exchange"))
                        || !"NATURALGAS".equalsIgnoreCase(row.optString("symbol"))
                        || row.optInt("scripCode") <= 0 || row.optLong("quantity") <= 0
                        || row.isNull("actualEntryPrice") || row.isNull("exitPrice")) continue;

                var values = new ContentValues();
                values.put("account", account);
                values.put("day", day.toString());
                values.put("id", row.getLong("id"));
                values.put("option_id", row.getInt("scripCode"));
                values.put("strike", row.getDouble("strikePrice"));
                values.put("side", row.getString("optionType"));
                values.put("expiry", row.getString("expiry"));
                values.put("lots", row.getInt("lots"));
                values.put("units", row.getLong("quantity"));
                values.put("entry", row.getDouble("actualEntryPrice"));
                values.put("exit", row.getDouble("exitPrice"));
                if (!row.isNull("pnl")) values.put("pnl", row.getDouble("pnl"));
                values.put("exited_at", exitedAt);
                db.insertWithOnConflict("fills", null, values, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    JSONArray load(String account, LocalDate day) throws JSONException {
        var positions = new JSONArray();
        try (var rows = getReadableDatabase().rawQuery("""
                SELECT strike, side, expiry, SUM(lots),
                    SUM(entry * units) / SUM(units), SUM(exit * units) / SUM(units),
                    CASE WHEN COUNT(pnl) = COUNT(*) THEN ROUND(SUM(pnl), 2) END
                FROM fills WHERE account = ? AND day = ?
                GROUP BY option_id, strike, side, expiry
                ORDER BY MAX(exited_at) DESC
                """, new String[]{account, day.toString()})) {
            while (rows.moveToNext()) {
                positions.put(new JSONObject().put("strike", rows.getDouble(0)).put("side", rows.getString(1))
                        .put("expiry", rows.getString(2)).put("lots", rows.getInt(3))
                        .put("entry", rows.getDouble(4)).put("exit", rows.getDouble(5))
                        .put("pnl", rows.isNull(6) ? JSONObject.NULL : rows.getDouble(6)));
            }
        }
        return positions;
    }
}
