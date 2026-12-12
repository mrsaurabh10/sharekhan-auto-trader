package org.com.sharekhan.ng;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class FuturesChart extends View {
    static final int EMA_9_COLOR = 0xff89510b;
    static final int EMA_20_COLOR = 0xff7642a1;

    private record Candle(double open, double high, double low, double close, String time) {}

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final DashPathEffect priceLine;
    private List<Candle> candles = java.util.Collections.emptyList();
    private double[] ema9 = new double[0];
    private double[] ema20 = new double[0];
    private Double mark;
    private String placeholder = "Loading futures chart…";

    FuturesChart(Context context) {
        super(context);
        float dash = 3 * getResources().getDisplayMetrics().density;
        priceLine = new DashPathEffect(new float[]{dash, dash}, 0);
        setContentDescription("Natural Gas futures candlestick chart with EMA 9 and EMA 20");
    }

    void mark(Double price) {
        if (java.util.Objects.equals(mark, price)) return;
        mark = price;
        invalidate();
    }

    void clear(String message) {
        candles = java.util.Collections.emptyList();
        ema9 = new double[0];
        ema20 = new double[0];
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
        ema9 = ema(result, 9);
        ema20 = ema(result, 20);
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
        int firstVisible = Math.max(0, candles.size() - 50);
        List<Candle> visible = candles.subList(firstVisible, candles.size());
        double low = visible.stream().mapToDouble(Candle::low).min().orElse(0);
        double high = visible.stream().mapToDouble(Candle::high).max().orElse(1);
        if (mark != null && Double.isFinite(mark)) {
            low = Math.min(low, mark);
            high = Math.max(high, mark);
        }
        for (int i = firstVisible; i < candles.size(); i++) {
            if (Double.isFinite(ema9[i])) {
                low = Math.min(low, ema9[i]);
                high = Math.max(high, ema9[i]);
            }
            if (Double.isFinite(ema20[i])) {
                low = Math.min(low, ema20[i]);
                high = Math.max(high, ema20[i]);
            }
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
        drawEma(canvas, ema20, firstVisible, EMA_20_COLOR, left, stepX, bottomPrice, range, top, bottom);
        drawEma(canvas, ema9, firstVisible, EMA_9_COLOR, left, stepX, bottomPrice, range, top, bottom);
        paint.setColor(Color.rgb(79, 97, 120));
        canvas.drawText(visible.get(0).time(), left, getHeight() - 5 * density, paint);
        if (visible.size() > 1) {
            String end = visible.get(visible.size() - 1).time();
            canvas.drawText(end, right - paint.measureText(end), getHeight() - 5 * density, paint);
        }
    }

    private static double[] ema(List<Candle> candles, int period) {
        double[] values = new double[candles.size()];
        java.util.Arrays.fill(values, Double.NaN);
        if (candles.size() < period) return values;
        double total = 0;
        for (int i = 0; i < period; i++) total += candles.get(i).close();
        values[period - 1] = total / period;
        double weight = 2.0 / (period + 1);
        for (int i = period; i < candles.size(); i++) {
            double previous = values[i - 1];
            values[i] = previous + weight * (candles.get(i).close() - previous);
        }
        return values;
    }

    private void drawEma(Canvas canvas, double[] values, int firstVisible, int color, float left, float stepX,
                         double bottomPrice, double range, float top, float bottom) {
        Path path = new Path();
        int points = 0;
        float x = 0;
        float pointY = 0;
        for (int i = firstVisible; i < values.length; i++) {
            if (!Double.isFinite(values[i])) continue;
            x = left + (i - firstVisible + .5f) * stepX;
            pointY = y(values[i], bottomPrice, range, top, bottom);
            if (points++ == 0) path.moveTo(x, pointY);
            else path.lineTo(x, pointY);
        }
        if (points == 0) return;
        paint.setColor(color);
        float thickness = 1.6f * getResources().getDisplayMetrics().density;
        if (points == 1) {
            canvas.drawCircle(x, pointY, thickness, paint);
        } else {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(thickness);
            canvas.drawPath(path, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setStrokeWidth(0);
        }
    }

    private static float y(double price, double low, double range, float top, float bottom) {
        return bottom - (float) ((price - low) / range) * (bottom - top);
    }
}
