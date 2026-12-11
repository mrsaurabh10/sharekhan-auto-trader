package org.com.sharekhan.ng;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class FuturesChart extends View {
    private record Candle(double open, double high, double low, double close, String time) {}

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final DashPathEffect priceLine;
    private List<Candle> candles = java.util.Collections.emptyList();
    private Double mark;
    private String placeholder = "Loading futures chart…";

    FuturesChart(Context context) {
        super(context);
        float dash = 3 * getResources().getDisplayMetrics().density;
        priceLine = new DashPathEffect(new float[]{dash, dash}, 0);
        setContentDescription("Natural Gas futures candlestick chart");
    }

    void mark(Double price) {
        if (java.util.Objects.equals(mark, price)) return;
        mark = price;
        invalidate();
    }

    void clear(String message) {
        candles = java.util.Collections.emptyList();
        placeholder = message;
        invalidate();
    }

    void show(JSONArray rows) {
        var result = new ArrayList<Candle>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject item = rows.optJSONObject(i);
            if (item == null) continue;
            double high = item.optDouble("high");
            double low = item.optDouble("low");
            double open = item.optDouble("open");
            double close = item.optDouble("close");
            String timestamp = item.optString("time");
            if (Double.isFinite(high) && Double.isFinite(low) && Double.isFinite(open) && Double.isFinite(close)) {
                result.add(new Candle(open, high, low, close, timestamp.length() >= 16 ? timestamp.substring(11, 16) : ""));
            }
        }
        candles = result;
        placeholder = "No candles available for this contract.";
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float density = getResources().getDisplayMetrics().density;
        float scaledDensity = getResources().getDisplayMetrics().scaledDensity;
        paint.setTextSize(11 * scaledDensity);
        if (candles.isEmpty()) {
            paint.setColor(Color.rgb(79, 97, 120));
            canvas.drawText(placeholder, 8 * density, getHeight() * .55f, paint);
            return;
        }
        List<Candle> visible = candles.subList(Math.max(0, candles.size() - 50), candles.size());
        double low = visible.stream().mapToDouble(Candle::low).min().orElse(0);
        double high = visible.stream().mapToDouble(Candle::high).max().orElse(1);
        if (mark != null && Double.isFinite(mark)) {
            low = Math.min(low, mark);
            high = Math.max(high, mark);
        }
        double pad = Math.max(.05, (high - low) * .07);
        double bottomPrice = low - pad;
        double range = high - low + 2 * pad;
        float left = 3 * density;
        float right = getWidth() - 54 * density;
        float top = 10 * density;
        float bottom = getHeight() - 23 * density;
        if (right <= left || bottom <= top) return;
        for (int step = 0; step <= 4; step++) {
            float y = bottom - (bottom - top) * step / 4;
            paint.setColor(Color.rgb(219, 228, 240));
            canvas.drawLine(left, y, right, y, paint);
            paint.setColor(Color.rgb(79, 97, 120));
            canvas.drawText(String.format(Locale.US, "%.1f", bottomPrice + range * step / 4),
                    right + 5 * density, y + 3 * density, paint);
        }
        if (mark != null && Double.isFinite(mark)) {
            float markY = y(mark, bottomPrice, range, top, bottom);
            paint.setColor(Color.rgb(35, 77, 190));
            paint.setPathEffect(priceLine);
            canvas.drawLine(left, markY, right, markY, paint);
            paint.setPathEffect(null);
        }
        float stepX = (right - left) / visible.size();
        for (int i = 0; i < visible.size(); i++) {
            Candle candle = visible.get(i);
            float x = left + (i + .5f) * stepX;
            paint.setColor(candle.close() >= candle.open() ? MainActivity.GREEN : MainActivity.RED);
            float highY = y(candle.high(), bottomPrice, range, top, bottom);
            float lowY = y(candle.low(), bottomPrice, range, top, bottom);
            canvas.drawLine(x, highY, x, lowY, paint);
            float openY = y(candle.open(), bottomPrice, range, top, bottom);
            float closeY = y(candle.close(), bottomPrice, range, top, bottom);
            float half = Math.max(density, stepX * .32f);
            float bodyTop = Math.min(openY, closeY);
            canvas.drawRect(x - half, bodyTop, x + half, Math.max(bodyTop + density, Math.max(openY, closeY)), paint);
        }
        paint.setColor(Color.rgb(79, 97, 120));
        canvas.drawText(visible.get(0).time(), left, getHeight() - 5 * density, paint);
        if (visible.size() > 1) {
            String end = visible.get(visible.size() - 1).time();
            canvas.drawText(end, right - paint.measureText(end), getHeight() - 5 * density, paint);
        }
    }

    private static float y(double price, double low, double range, float top, float bottom) {
        return bottom - (float) ((price - low) / range) * (bottom - top);
    }
}
