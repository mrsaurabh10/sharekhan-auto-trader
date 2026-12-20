package org.com.sharekhan.ng;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import java.time.Instant;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    static final int GREEN = 0xff106850;
    static final int RED = 0xffa03936;
    private static final int BLUE = 0xff234dbe;
    private static final int TINT = 0xffe6eeff;
    private static final int INK = 0xff172437;
    private static final int MUTED = 0xff4e6077;
    private static final int SURFACE = Color.WHITE;
    private static final int BACKGROUND = 0xfff4f7fb;
    private static final int LINE = 0xffdce5f0;

    private final ExecutorService orders = Executors.newSingleThreadExecutor();
    private final ExecutorService history = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final NumberFormat currency = NumberFormat.getCurrencyInstance(Locale.forLanguageTag("en-IN"));
    private TradingApi api;
    private SavedSignIn savedSignIn;
    private ClosedPositions closedStore;
    private String historyAccount = "";
    private java.time.LocalDate historyDay;
    private boolean historyRequested;
    private boolean historyLoading;
    private boolean historySynced;
    private JSONArray closedRows = new JSONArray();
    private JSONArray contracts = new JSONArray();
    private String catalogSession;
    private final Runnable rollover = this::checkCatalog;
    private JSONObject instrument;
    private JSONObject selected;
    private final java.util.Map<Integer,TextView> quotes = new java.util.HashMap<>();
    private int futureId;
    private int minutes = 5;
    private int generation;
    private boolean foreground;
    private int streamGeneration;
    private int reconnectAttempts;
    private boolean streamReady;
    private WebSocket socket;
    private JSONArray fills = new JSONArray();
    private boolean submitting;
    private JSONObject snapshot;
    private String message = "";
    private Pending pending;
    private boolean messageIsError;

    private LinearLayout content;
    private LinearLayout positions;
    private LinearLayout closedPositions;
    private TextView futurePrice;
    private TextView priceStatus;
    private TextView atm;
    private TextView orderStatus;
    private TextView brokerStatus;
    private TextView runningPnl;
    private TextView positionCount;
    private Button ce;
    private Button pe;
    private Button retry;
    private Button fiveMinutes;
    private Button fifteenMinutes;
    private Spinner lots;
    private FuturesChart chart;

    private record Pending(String action, JSONObject body) {}

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(SURFACE);
        getWindow().setNavigationBarColor(SURFACE);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        currency.setMinimumFractionDigits(2);
        currency.setMaximumFractionDigits(2);
        savedSignIn = new SavedSignIn(this);
        closedStore = new ClosedPositions(this);
        historyAccount = getPreferences(MODE_PRIVATE).getString("username", "");
        String token = savedSignIn.load();
        if (token == null) showLogin("");
        else restoreSignIn(token);
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        if (api != null && !sessionKey().equals(catalogSession)) checkCatalog();
        else connectStream();
    }

    @Override
    protected void onStop() {
        foreground = false;
        handler.removeCallbacks(rollover);
        stopStream();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        history.execute(closedStore::close);
        history.shutdown();
        orders.shutdown();
        super.onDestroy();
    }

    private TradingApi newClient() {
        return new TradingApi(BuildConfig.SERVER_URL, BuildConfig.DEBUG);
    }

    private void restoreSignIn(String token) {
        resetLayout();
        header("Trading dashboard", "NSE  ·  BSE  ·  MCX");
        var box = section();
        var status = text("Restoring your sign-in…", 15, MUTED);
        box.addView(status);
        var retryConnection = button("Retry connection", true);
        retryConnection.setVisibility(View.GONE);
        box.addView(retryConnection);
        retryConnection.setOnClickListener(view -> restoreSignIn(token));
        orders.execute(() -> {
            try {
                var client = newClient();
                client.restore(token);
                JSONArray available = client.contracts();
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    api = client;
                    contracts = available;
                    catalogSession = sessionKey();
                    showPicker();
                });
            } catch (Exception failure) {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    if (failure instanceof TradingApi.ApiError apiError && (apiError.code == 401 || apiError.code == 403)) {
                        disconnect("Your saved sign-in expired. Please sign in again.");
                    } else {
                        status.setText(error(failure));
                        retryConnection.setVisibility(View.VISIBLE);
                    }
                });
            }
        });
    }

    private void showLogin(String warning) {
        resetLayout();
        header("Trading dashboard", "NSE  ·  BSE  ·  MCX");
        var body = section();
        var intro = text("Sign in to trade", 18, INK);
        bold(intro);
        body.addView(intro);
        var prefs = getPreferences(MODE_PRIVATE);
        EditText username = field(body, "Username", InputType.TYPE_CLASS_TEXT);
        username.setText(prefs.getString("username", ""));
        EditText password = field(body, "Password", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        var signIn = button("Sign in", true);
        body.addView(signIn);
        var feedback = text(warning, 13, RED);
        body.addView(feedback);
        signIn.setOnClickListener(view -> {
            String user = username.getText().toString().trim();
            String secret = password.getText().toString();
            if (user.isEmpty() || secret.isEmpty()) {
                feedback.setText(R.string.missing_credentials);
                return;
            }
            signIn.setEnabled(false);
            feedback.setText(R.string.signing_in);
            orders.execute(() -> {
                try {
                    var client = newClient();
                    JSONArray available = client.signIn(user, secret);
                    boolean remembered = savedSignIn.save(client.rememberToken());
                    runOnUiThread(() -> {
                        if (isDestroyed()) return;
                        prefs.edit().remove("server").putString("username", user).apply();
                        password.setText("");
                        historyAccount = user;
                        api = client;
                        contracts = available;
                    catalogSession = sessionKey();
                        showPicker();
                        if (!remembered) android.widget.Toast.makeText(this,
                                "Signed in for this session. Secure sign-in could not be saved.",
                                android.widget.Toast.LENGTH_LONG).show();
                    });
                } catch (Exception failure) {
                    runOnUiThread(() -> {
                        feedback.setText(error(failure));
                        signIn.setEnabled(true);
                    });
                }
            });
        });
    }

    private static String sessionKey() {
        var now = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Kolkata"));
        return now.toLocalDate() + (now.toLocalTime().isBefore(java.time.LocalTime.of(15,30)) ? "-day" : "-evening");
    }

    private void scheduleCatalog() {
        handler.removeCallbacks(rollover);
        var now = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Kolkata"));
        var cutoff = now.withHour(15).withMinute(30).withSecond(0).withNano(0);
        if (!now.isBefore(cutoff)) cutoff = now.plusDays(1).toLocalDate().atStartOfDay(now.getZone());
        handler.postDelayed(rollover,java.time.Duration.between(now,cutoff).toMillis()+1000);
    }

    private void checkCatalog() {
        if (!foreground || api == null) return;
        if (pending != null || submitting) {
            handler.postDelayed(rollover,30000);
            if (socket == null) connectStream();
            return;
        }
        if (sessionKey().equals(catalogSession)) { scheduleCatalog(); return; }
        var client = api;
        var symbol = instrument == null ? "" : instrument.optString("symbol");
        int request = ++generation;
        stopStream();
        snapshot = null;
        render();
        orders.execute(() -> {
            try {
                var updated = client.contracts();
                runOnUiThread(() -> {
                    if (isDestroyed() || request != generation || api != client) return;
                    contracts = updated;
                    catalogSession = sessionKey();
                    for(int i=0;i<contracts.length();i++) {
                        var item = contracts.optJSONObject(i);
                        if (!symbol.equals(item.optString("symbol"))) continue;
                        var first = array(item,"contracts").optJSONObject(0);
                        if(first != null) {
                            instrument = item;
                            choose(first);
                            return;
                        }
                    }
                    showPicker();
                });
            } catch (Exception failure) {
                runOnUiThread(() -> {
                    if (isDestroyed() || request != generation || api != client) return;
                    if (failure instanceof TradingApi.ApiError e && e.code==401) disconnect(error(e));
                    else handler.postDelayed(rollover,15000);
                });
            }
        });
    }

    private void showPicker() {
        generation++;
        stopStream();
        futureId = 0;
        snapshot = null;
        resetLayout();
        header("Trading dashboard", "NSE  ·  BSE  ·  MCX");
        instrument = null;
        selected = null;
        quotes.clear();
        content.addView(text("Choose an instrument  ·  Change vs previous close", 13, MUTED), spaced(-1, 8));
        for (int i = 0; i < contracts.length(); i++) {
            var item = contracts.optJSONObject(i);
            var dates = array(item,"contracts");
            var first = dates.optJSONObject(0);
            var card = section();
            var line = row();
            var name = text(title(item), 18, INK);
            bold(name);
            line.addView(name,new LinearLayout.LayoutParams(0,-2,1));
            line.addView(text("›",24,BLUE));
            card.addView(line);
            var quote = text(first == null ? "No listed expiry" : "Connecting…",16,MUTED);
            bold(quote);
            card.addView(quote,spaced(-1,4));
            card.addView(text(item.optString("source") + (first == null ? "" : "  ·  " +
                    (gas(item) ? "Future " : "Nearest ") + first.optString("expiry")),12,MUTED),spaced(-1,5));
            if (first != null) {
                if (api.legacy) quote.setText(R.string.open_chart);
                quotes.put(first.optInt("id"), quote);
                card.setOnClickListener(v -> { instrument = item; choose(first); });
            }
        }
        if (api.legacy) content.addView(text("Server update required for index trading and dashboard quotes.",14,MUTED));
        else connectStream();
        var box = content;
        var signOut = button("Sign out", false);
        box.addView(signOut, spaced(ViewGroup.LayoutParams.MATCH_PARENT, 12));
        signOut.setOnClickListener(view -> {
            var client = api;
            disconnect("");
            pending = null;
            message = "";
            if (client != null) orders.execute(() -> {
                try {
                    client.signOut();
                } catch (Exception ignored) {
                    // Local sign-out still succeeds while the server is unreachable.
                }
            });
        });
    }

    private static boolean gas(JSONObject item) {
        return "NATURALGAS".equals(item.optString("symbol"));
    }

    private static String title(JSONObject item) {
        return switch(item.optString("symbol")) {
            case "NIFTY" -> "NIFTY 50 Spot";
            case "BANKNIFTY" -> "BANK NIFTY Spot";
            case "SENSEX" -> "SENSEX Spot";
            default -> "Natural Gas Futures";
        };
    }

    private void dashboardQuotes(JSONArray prices) {
        for (int i=0; i<prices.length(); i++) {
            var row = prices.optJSONObject(i);
            var label = quotes.get(row.optInt("id"));
            if (label == null) continue;
            Double price = number(row,"price"), prior = number(row,"previousClose");
            boolean live = row.optBoolean("fresh");
            String change = prior == null || prior <= 0 || price == null ? "  ·  —"
                    : String.format(Locale.US,"  %+.2f (%+.2f%%)", price-prior, (price-prior)*100/prior);
            label.setText(price == null ? "Waiting for quote" : String.format(Locale.US,"%,.2f", price)
                    + change + (live ? "" : " · stale"));
            label.setTextColor(!live || price == null || prior == null || price.equals(prior) ? MUTED : price > prior ? GREEN : RED);
        }
    }

    @Override public void onBackPressed() {
        if (futureId == 0) super.onBackPressed();
        else if (canNavigate()) showPicker();
    }

    private boolean canNavigate() {
        if (!submitting && pending == null) return true;
        android.widget.Toast.makeText(this,"Resolve the pending order before switching.",android.widget.Toast.LENGTH_SHORT).show();
        return false;
    }

    private String dateKey() { return "expiry." + historyAccount + "." + instrument.optString("source"); }

    private void editDates() {
        var dates = array(instrument,"contracts");
        String[] labels = new String[dates.length()];
        boolean[] checked = new boolean[dates.length()];
        var saved = getPreferences(MODE_PRIVATE).getStringSet(dateKey(),null);
        int count = 0;
        for(int i=0;i<dates.length();i++) {
            labels[i] = dates.optJSONObject(i).optString("expiry");
            checked[i] = saved == null ? i<4 : saved.contains(labels[i]);
            if (checked[i]) count++;
        }
        if(count == 0) for(int i=0;i<Math.min(4,dates.length());i++) checked[i]=true;
        var dialog = new AlertDialog.Builder(this).setTitle("Choose 1–4 " + (gas(instrument)?"futures":"expiries"))
                .setMultiChoiceItems(labels,checked,(d,index,enabled)->{
                    int total = 0;
                    for(boolean on:checked) if(on) total++;
                    if(total>4 || total==0) {
                        checked[index]=!enabled;
                        ((AlertDialog)d).getListView().setItemChecked(index,!enabled);
                        android.widget.Toast.makeText(this,"Choose one to four dates",android.widget.Toast.LENGTH_SHORT).show();
                    }
                }).setPositiveButton("Save",(d,w)->{
                    if(!canNavigate()) return;
                    var pins = new java.util.LinkedHashSet<String>();
                    JSONObject first = null;
                    for(int i=0;i<labels.length;i++) if(checked[i]) {
                        pins.add(labels[i]);
                        if(first==null) first=dates.optJSONObject(i);
                    }
                    if(first==null || pins.size()>4) return;
                    getPreferences(MODE_PRIVATE).edit().putStringSet(dateKey(),pins).apply();
                    choose(pins.contains(selected.optString("expiry")) ? selected : first);
                }).setNegativeButton("Cancel",null).create();
        dialog.show();
    }

    private void shortcuts(LinearLayout container) {
        var dates = array(instrument,"contracts");
        var pins = getPreferences(MODE_PRIVATE).getStringSet(dateKey(),null);
        var choices = row();
        container.addView(choices);
        var pinned = new java.util.ArrayList<JSONObject>();
        for(int i=0;i<dates.length();i++) {
            var date = dates.optJSONObject(i);
            if(pins == null || pins.contains(date.optString("expiry"))) pinned.add(date);
        }
        if(pinned.isEmpty()) for(int i=0;i<dates.length();i++) pinned.add(dates.optJSONObject(i));
        if(!pinned.contains(selected)) {
            var active = text("Selected " + selected.optString("expiry"),12,BLUE);
            container.addView(active);
        }
        for(int i=0;i<Math.min(4,pinned.size());i++) {
            var date = pinned.get(i);
            String value = date.optString("expiry");
            String label = java.time.LocalDate.parse(value,java.time.format.DateTimeFormatter.ofPattern("dd/MM/uuuu"))
                    .format(java.time.format.DateTimeFormatter.ofPattern("dd MMM",Locale.ENGLISH));
            var chip = button(label,date==selected);
            chip.setContentDescription(value);
            chip.setOnClickListener(v->{ if(date!=selected && canNavigate()) choose(date); });
            choices.addView(chip,new LinearLayout.LayoutParams(0,-2,1));
        }
    }

    private void choose(JSONObject contract) {
        generation++;
        stopStream();
        futureId = contract.optInt("id");
        snapshot = null;
        fills = new JSONArray();
        message = "";
        resetLayout();
        selected = contract;
        var navigation = row();
        content.addView(navigation);
        var back = button("‹  " + title(instrument),false);
        navigation.addView(back,new LinearLayout.LayoutParams(0,-2,1));
        back.setOnClickListener(v->{if(canNavigate()) showPicker();});
        var toggle = button("",false);
        navigation.addView(toggle);
        var settings = column();
        content.addView(settings);
        var edit = button((gas(instrument)?"Futures expiry":"Option expiry") + "   ·   Edit dates",false);
        edit.setOnClickListener(v->editDates());
        settings.addView(edit);
        shortcuts(settings);
        int ticketIndex = content.getChildCount();
        var quote = section();
        var quoteHeader = row();
        quote.addView(quoteHeader);
        var priceBox = column();
        quoteHeader.addView(priceBox, new LinearLayout.LayoutParams(0, -2, 1));
        futurePrice = text("—", 29, INK);
        bold(futurePrice);
        priceStatus = text("Waiting for underlying quote", 12, MUTED);
        priceBox.addView(futurePrice);
        priceBox.addView(priceStatus);
        fiveMinutes = button("5m", minutes == 5);
        fifteenMinutes = button("15m", minutes == 15);
        quoteHeader.addView(fiveMinutes);
        quoteHeader.addView(fifteenMinutes);
        fiveMinutes.setOnClickListener(view -> changeInterval(5));
        fifteenMinutes.setOnClickListener(view -> changeInterval(15));
        chart = new FuturesChart(this);
        quote.addView(chart, new LinearLayout.LayoutParams(-1, dp(170)));
        var chartLegend = row();
        quote.addView(chartLegend, spaced(-1, 3));
        var ema9Legend = text("EMA 9", 12, FuturesChart.EMA_9_COLOR);
        bold(ema9Legend);
        chartLegend.addView(ema9Legend);
        var ema20Legend = text("EMA 20", 12, FuturesChart.EMA_20_COLOR);
        bold(ema20Legend);
        var ema20Params = new LinearLayout.LayoutParams(-2, -2);
        ema20Params.setMarginStart(dp(14));
        chartLegend.addView(ema20Legend, ema20Params);

        var ticket = section();
        content.removeView(ticket);
        content.addView(ticket,ticketIndex);
        var ticketHeader = row();
        ticket.addView(ticketHeader);
        var ticketLabels = column();
        ticketHeader.addView(ticketLabels, new LinearLayout.LayoutParams(0, -2, 1));
        var quick = text((gas(instrument) ? "Fut " : "") + contract.optString("expiry"), 15, INK);
        bold(quick);
        atm = text("Waiting for ATM strikes", 12, MUTED);
        ticketLabels.addView(quick);
        ticketLabels.addView(atm);
        ticketHeader.addView(text("Lots per account", 13, MUTED));
        lots = new Spinner(this);
        var lotAdapter = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, new String[]{"1", "2", "3"}) {
            @Override
            public View getView(int index, View previous, ViewGroup parent) {
                TextView item = (TextView) super.getView(index, previous, parent);
                item.setTextColor(INK);
                item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                item.setPadding(dp(6), 0, 0, 0);
                return item;
            }
        };
        lotAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        lots.setAdapter(lotAdapter);
        lots.setContentDescription("Lots per buy");
        ticketHeader.addView(lots, new LinearLayout.LayoutParams(dp(64), dp(48)));
        var buttons = row();
        ticket.addView(buttons, spaced(-1, 6));
        ce = button("Buy ATM CE", true);
        pe = button("Buy ATM PE", false);
        ce.setMinHeight(dp(62));
        pe.setMinHeight(dp(62));
        buttons.addView(ce, new LinearLayout.LayoutParams(0, -2, 1));
        var putParams = new LinearLayout.LayoutParams(0, -2, 1);
        putParams.setMarginStart(dp(8));
        buttons.addView(pe, putParams);
        orderStatus = text("Waiting for trading status…", 13, MUTED);
        ticket.addView(orderStatus, spaced(-1, 7));
        brokerStatus = text("", 13, MUTED);
        ticket.addView(brokerStatus, spaced(-1, 3));
        brokerStatus.setVisibility(View.GONE);
        retry = button("Retry same order", false);
        retry.setVisibility(View.GONE);
        ticket.addView(retry, spaced(-1, 5));
        retry.setOnClickListener(view -> submitPending());

        Runnable layout = () -> {
            boolean compact = getPreferences(MODE_PRIVATE).getBoolean("compact",true);
            settings.setVisibility(compact ? View.GONE : View.VISIBLE);
            toggle.setText(compact ? "Expand ▾" : "Collapse ▴");
            chart.getLayoutParams().height = dp(compact ? 420 : 295);
            chart.requestLayout();
        };
        toggle.setOnClickListener(v -> {
            getPreferences(MODE_PRIVATE).edit().putBoolean("compact",settings.getVisibility()==View.VISIBLE).apply();
            layout.run();
        });
        layout.run();
        var enlarge = button("Full chart",false);
        chartLegend.addView(new View(this),new LinearLayout.LayoutParams(0,1,1));
        chartLegend.addView(enlarge);
        enlarge.setOnClickListener(v -> {
            int index = quote.indexOfChild(chart);
            var params = chart.getLayoutParams();
            quote.removeView(chart);
            var full = new android.app.Dialog(this,android.R.style.Theme_Material_Light_NoActionBar);
            var panel = column();
            var done = button("‹  " + title(instrument) + "  ·  " + minutes + "m   ·   EMA 9 / 20",false);
            panel.addView(done);
            panel.addView(chart,new LinearLayout.LayoutParams(-1,0,1));
            full.setContentView(panel);
            done.setOnClickListener(view -> full.dismiss());
            var expandedChart = chart;
            full.setOnDismissListener(d -> {
                panel.removeView(expandedChart);
                quote.addView(expandedChart,index,params);
            });
            full.show();
        });
        var portfolio = section();
        var portfolioHeader = row();
        portfolio.addView(portfolioHeader);
        var left = column();
        portfolioHeader.addView(left, new LinearLayout.LayoutParams(0, -2, 1));
        var open = text("Open positions", 17, INK);
        bold(open);
        positionCount = text("", 12, MUTED);
        left.addView(open);
        left.addView(positionCount);
        var right = column();
        right.setGravity(Gravity.END);
        portfolioHeader.addView(right);
        right.addView(text("Running P&L", 12, MUTED));
        runningPnl = text("—", 20, INK);
        bold(runningPnl);
        right.addView(runningPnl);
        positions = column();
        portfolio.addView(positions, spaced(-1, 7));

        var closed = section();
        var closedTitle = text("Today’s closed positions   ▾", 17, INK);
        bold(closedTitle);
        closed.addView(closedTitle);
        closedPositions = column();
        closed.addView(closedPositions, spaced(-1, 7));
        closedTitle.setOnClickListener(v -> closedPositions.setVisibility(closedPositions.getVisibility()==View.VISIBLE ? View.GONE : View.VISIBLE));
        historyDay = null;
        closedRows = new JSONArray();
        historySynced = false;
        renderClosed();
        render();
        connectStream();
    }

    private void changeInterval(int interval) {
        if (minutes == interval) return;
        minutes = interval;
        chart.clear("Loading chart…");
        styleButton(fiveMinutes, minutes == 5);
        styleButton(fifteenMinutes, minutes == 15);
        connectStream();
    }

    private void stopStream() {
        streamGeneration++;
        streamReady = false;
        if (socket != null) {
            socket.cancel();
            socket = null;
        }
    }

    private void connectStream() {
        stopStream();
        if (!foreground || api == null) return;
        if (!sessionKey().equals(catalogSession) && pending == null && !submitting) { checkCatalog(); return; }
        if (sessionKey().equals(catalogSession)) scheduleCatalog();
        if (futureId == 0 && api.legacy) return;
        int request = streamGeneration;
        render();
        try {
            socket = api.stream(futureId, minutes, selected == null || gas(instrument) ? "" : selected.optString("optionExpiry"), new WebSocketListener() {
                @Override
                public void onMessage(WebSocket socket, String value) {
                    runOnUiThread(() -> {
                        if (request != streamGeneration || isDestroyed()) return;
                        try {
                            var frame = new JSONObject(value);
                            if (futureId == 0) {
                                dashboardQuotes(frame.getJSONArray("dashboard"));
                                streamReady = true;
                                reconnectAttempts = 0;
                                return;
                            }
                            var updatedFills = frame.optJSONArray("fills");
                            if (updatedFills != null) {
                                fills = updatedFills;
                                refreshHistory();
                            }
                            var candles = frame.optJSONArray("candles");
                            if (candles != null) chart.show(candles);
                            snapshot = Positions.populate(frame.getJSONObject("screen"), fills,
                                    frame.getJSONObject("marks"), Instant.parse(frame.getString("asOf")));
                            streamReady = true;
                            reconnectAttempts = 0;
                            render();
                        } catch (Exception invalid) {
                            streamLost(request, 0);
                        }
                    });
                }

                @Override
                public void onClosed(WebSocket socket, int code, String reason) {
                    runOnUiThread(() -> streamLost(request, 0));
                }

                @Override
                public void onFailure(WebSocket socket, Throwable failure, Response response) {
                    int status = response == null ? 0 : response.code();
                    runOnUiThread(() -> streamLost(request, status));
                }
            });
            handler.postDelayed(() -> {
                if (request == streamGeneration && !streamReady) streamLost(request, 0);
            }, 20_000);
        } catch (Exception unavailable) {
            streamLost(request, 0);
        }
    }

    private void streamLost(int request, int status) {
        if (request != streamGeneration || !foreground || isDestroyed()) return;
        if (status == 401 || status == 403 || status == 302) {
            disconnect("Your saved sign-in expired. Please sign in again.");
            return;
        }
        stopStream();
        if (futureId == 0) for(var quote : quotes.values()) {
            quote.setText(R.string.reconnecting);
            quote.setTextColor(MUTED);
        }
        int retryGeneration = streamGeneration;
        render();
        long delay = Math.min(30_000, 1000L << Math.min(++reconnectAttempts, 5));
        handler.postDelayed(() -> {
            if (retryGeneration == streamGeneration) connectStream();
        }, delay);
    }

    private void render() {
        if (futureId == 0) return;
        var price = snapshot == null ? null : snapshot.optJSONObject("futuresPrice");
        futurePrice.setText(price == null ? "—" : gas(instrument) ? money(price.optDouble("amount"))
                : String.format(Locale.US,"%,.2f",price.optDouble("amount")));
        priceStatus.setText(!streamReady ? "Connecting to live quotes…" : price == null ? "Waiting for underlying quote"
                : price.optBoolean("fresh") ? "Live" : "Stale");
        chart.mark(streamReady && price != null && price.optBoolean("fresh") ? price.optDouble("amount") : null);
        JSONArray atmTickets = array(snapshot, "atm");
        var atmCe = side(atmTickets, "CE");
        var atmPe = side(atmTickets, "PE");
        if (atmCe != null && atmPe != null) {
            String strike = strike(atmCe);
            String putStrike = strike(atmPe);
            String selection = strike.equals(putStrike) ? strike : getString(R.string.different_atm_strikes, strike, putStrike);
            atm.setText(getString(R.string.current_atm, selection));
        } else {
            atm.setText(R.string.waiting_atm);
        }
        JSONArray subscriberAtm = array(snapshot, "subscriberAtm");
        JSONArray heldTickets = array(snapshot, "accountPositions");
        boolean supportsSubscriberBuy = snapshot != null && snapshot.has("eligibleAccounts");
        setTicket(ce, atmCe, supportsSubscriberBuy ? side(subscriberAtm, "CE") : null, "CE");
        setTicket(pe, atmPe, supportsSubscriberBuy ? side(subscriberAtm, "PE") : null, "PE");
        String displayedMessage = message;
        if (submitting) displayedMessage = "Submitting order…";
        if (displayedMessage.isEmpty() && supportsSubscriberBuy && snapshot.optInt("eligibleAccounts") > 0)
            displayedMessage = "All subscribed accounts · " + instrument.optString("source");
        if (displayedMessage.isEmpty() && snapshot != null && snapshot.optInt("eligibleAccounts") == 0) {
            displayedMessage = "No eligible subscription · " + instrument.optString("source");
        }
        if (displayedMessage.isEmpty() && snapshot != null && !supportsSubscriberBuy) {
            displayedMessage = "Waiting for the updated trading server.";
        }
        orderStatus.setText(displayedMessage);
        orderStatus.setTextColor(messageIsError && !submitting ? RED : MUTED);
        JSONArray brokerEntries = array(snapshot, "brokerEntries");
        var lastBroker = brokerEntries.optJSONObject(0);
        String brokerMessage = lastBroker == null ? "" : switch (lastBroker.optString("status")) {
            case "ENTRY_SUBMITTING" -> lastBroker.optString("brokerLabel") + " · Awaiting broker confirmation";
            case "REJECTED" -> lastBroker.optString("brokerLabel") + " · Latest entry rejected";
            case "EXECUTED" -> lastBroker.optString("brokerLabel") + " · Latest entry filled";
            default -> "";
        };
        brokerStatus.setText(brokerMessage);
        brokerStatus.setVisibility(brokerMessage.isEmpty() ? View.GONE : View.VISIBLE);
        retry.setVisibility(pending != null && !submitting ? View.VISIBLE : View.GONE);
        lots.setEnabled(!submitting && pending == null);

        JSONArray open = array(snapshot, "positions");
        int totalLots = 0;
        for (int i = 0; i < open.length(); i++) totalLots += open.optJSONObject(i).optInt("lots");
        String counts = open.length() + (open.length() == 1 ? " position · " : " positions · ") + lotText(totalLots);
        positionCount.setText(snapshot == null ? "Waiting for positions" : counts
                + (snapshot.optBoolean("pnlFresh") ? "" : " · stale quotes"));
        Double total = number(snapshot, "runningPnl");
        setPnl(runningPnl, total);
        String positionState = open.toString() + "|" + heldTickets + "|" + canSubmit();
        if (positionState.equals(positions.getTag())) return;
        positions.setTag(positionState);
        positions.removeAllViews();
        for (int i = 0; i < open.length(); i++) {
            var position = open.optJSONObject(i);
            if (position == null) continue;
            addPosition(position, accountTicket(heldTickets, position.optLong("brokerAccountId"), position.optLong("appUserId"), position));
        }
    }

    private static JSONObject accountTicket(JSONArray tickets, long account, long user, JSONObject contract) {
        if (account <= 0 || contract == null) return null;
        for (int i = 0; i < tickets.length(); i++) {
            var entry = tickets.optJSONObject(i);
            if (entry == null || entry.optLong("brokerAccountId") != account || entry.optLong("appUserId") != user) continue;
            var ticket = entry.optJSONObject("ticket");
            if (ticket != null && ticket.optInt("optionId") == contract.optInt("optionId")) return ticket;
        }
        return null;
    }

    private void setTicket(Button button, JSONObject display, JSONObject ticket, String side) {
        String label = "Buy ATM " + side;
        if (display != null) {
            Double value = number(display, "cmp");
            label += "\n" + strike(display) + " " + side + " · " + display.optString("expiry")
                    + " · " + (value == null ? "—" : money(value));
        }
        button.setText(label);
        button.setEnabled(canSubmit() && ticket != null && ticket.optBoolean("ready"));
        button.setOnClickListener(view -> buyTicket(ticket, true, 0));
    }

    private void buyTicket(JSONObject ticket, boolean currentAtm, long account) {
        if ((!currentAtm && account <= 0) || ticket == null || !ticket.optBoolean("ready")) return;
        JSONObject body = object();
        for(String key : new String[]{"source","symbol","exchange"}) put(body,key,instrument.optString(key));
        put(body, "futureId", futureId);
        put(body, "optionId", ticket.optInt("optionId"));
        put(body, "side", ticket.optString("side"));
        put(body, "strike", ticket.optDouble("strike"));
        put(body, "expiry", ticket.optString("expiry"));
        put(body, "lots", lots.getSelectedItemPosition() + 1);
        put(body, "currentAtm", currentAtm);
        if (currentAtm) put(body, "allSubscribers", true);
        else put(body, "brokerAccountId", account);
        put(body, "revision", ticket.optLong("revision"));
        startAction("buy", body);
    }

    private void addPosition(JSONObject position, JSONObject addTicket) {
        var card = column();
        card.setPadding(dp(10), dp(8), dp(8), dp(8));
        card.setBackground(background(SURFACE, LINE));
        positions.addView(card, spaced(-1, 7));
        var item = row();
        card.addView(item);
        var values = column();
        item.addView(values, new LinearLayout.LayoutParams(0, -2, 1));
        var name = text(positionName(position), 14, INK);
        bold(name);
        values.addView(name);
        values.addView(text(accountName(position), 12, MUTED));
        Double cmp = number(position, "cmp");
        Double average = number(position, "average");
        values.addView(text(lotText(position.optInt("lots")) + " · Avg " + (average == null ? "—" : money(average))
                + " · Option CMP " + (cmp == null ? "—" : money(cmp))
                + (position.optBoolean("fresh") ? "" : " · stale"), 12, MUTED));
        var pnl = text("", 13, INK);
        bold(pnl);
        setPnl(pnl, number(position, "pnl"));
        values.addView(pnl);
        Double limit = number(position, "workingLimit");
        boolean pendingExit = position.optBoolean("pendingExit");
        boolean failedExit = position.optBoolean("failedExit");
        boolean brokerLimit = position.optBoolean("brokerLimit");
        boolean canCancelBroker = position.optBoolean("brokerLimitCancellable");
        boolean cancelPending = position.optBoolean("brokerCancelPending");
        String closeLabel;
        if (canCancelBroker) closeLabel = "Cancel Limit";
        else if (failedExit) closeLabel = "Exit needs review";
        else if (cancelPending) closeLabel = "Cancel pending";
        else if (pendingExit) closeLabel = "Exit pending";
        else closeLabel = limit == null ? "Close" : "Cancel limit";
        var action = button(closeLabel, false);
        var actions = row();
        card.addView(actions, spaced(-1, 4));
        var add = button("Add Lots", true);
        add.setContentDescription("Add Lots · " + positionName(position) + " · " + accountName(position));
        action.setContentDescription(closeLabel + " · " + positionName(position) + " · " + accountName(position));
        add.setEnabled(canSubmit() && limit == null && addTicket != null && addTicket.optBoolean("ready")
                && addTicket.optLong("revision") == position.optLong("revision"));
        add.setOnClickListener(view -> buyTicket(addTicket, false, position.optLong("brokerAccountId")));
        actions.addView(add, new LinearLayout.LayoutParams(0, -2, 1));
        var closeParams = new LinearLayout.LayoutParams(0, -2, 1);
        closeParams.setMarginStart(dp(8));
        actions.addView(action, closeParams);
        action.setEnabled(canSubmit() && (canCancelBroker || (!pendingExit && !failedExit && !brokerLimit)));
        if (limit != null) {
            String limitStatus = "Sell limit working";
            if (brokerLimit) {
                if (failedExit) limitStatus = "Sharekhan sell limit needs review";
                else if (cancelPending) limitStatus = "Sharekhan cancellation pending";
                else if (canCancelBroker) limitStatus = "Sharekhan sell limit working";
                else limitStatus = "Awaiting Sharekhan order confirmation";
            }
            card.addView(text(limitStatus + " · " + money(limit), 13, BLUE));
            String ids = position.optString("brokerLimitOrderIds");
            if (!ids.isEmpty()) card.addView(text("Order " + ids, 12, MUTED));
            action.setOnClickListener(view -> startAction("cancel-limit", closeBody(position)));
        } else {
            action.setOnClickListener(view -> showClose(position));
        }
    }

    private void refreshHistory() {
        if (api == null || futureId == 0 || historyAccount.isEmpty()) return;
        if (historyLoading) {
            historyRequested = true;
            return;
        }
        var day = ClosedPositions.today();
        if (!day.equals(historyDay)) {
            historyDay = day;
            closedRows = new JSONArray();
            historySynced = false;
            renderClosed();
        }
        historyLoading = true;
        int requestGeneration = generation;
        var client = api;
        var item = instrument;
        String source = item.optString("source");
        String account = historyAccount + "|" + source;
        history.execute(() -> {
            try {
                showHistory(requestGeneration, day, closedStore.load(account, day), false);
                closedStore.save(account, day, client.closedExecutions(day,source),item);
                showHistory(requestGeneration, day, closedStore.load(account, day), true);
            } catch (Exception failure) {
                android.util.Log.w("ClosedPositions", "Could not sync closed positions", failure);
            } finally {
                runOnUiThread(() -> {
                    historyLoading = false;
                    if (historyRequested && !isDestroyed()) {
                        historyRequested = false;
                        refreshHistory();
                    }
                });
            }
        });
    }

    private void showHistory(int requestGeneration, java.time.LocalDate day, JSONArray rows, boolean synced) {
        runOnUiThread(() -> {
            if (isDestroyed() || requestGeneration != generation || !day.equals(historyDay)) return;
            closedRows = rows;
            historySynced |= synced;
            renderClosed();
        });
    }

    private void renderClosed() {
        String state = closedRows.toString() + "|" + historySynced;
        if (state.equals(closedPositions.getTag())) return;
        closedPositions.setTag(state);
        closedPositions.removeAllViews();
        if (closedRows.length() == 0) {
            closedPositions.addView(text(historySynced ? "No positions closed today" : "Waiting for closed positions", 13, MUTED));
        }
        for (int i = 0; i < closedRows.length(); i++) {
            var position = closedRows.optJSONObject(i);
            if (position == null) continue;
            var card = column();
            card.setPadding(dp(10), dp(8), dp(10), dp(8));
            card.setBackground(background(SURFACE, LINE));
            closedPositions.addView(card, spaced(-1, 7));
            var title = row();
            card.addView(title);
            var name = text(positionName(position), 14, INK);
            bold(name);
            title.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            var pnl = text("", 14, INK);
            bold(pnl);
            setPnl(pnl, number(position, "pnl"));
            title.addView(pnl);
            card.addView(text(accountName(position), 12, MUTED));
            card.addView(text(lotText(position.optInt("lots")) + " closed · Avg entry " + money(position.optDouble("entry"))
                    + " · Avg exit " + money(position.optDouble("exit")), 12, MUTED));
        }
    }

    private void showClose(JSONObject position) {
        Double cmp = number(position, "cmp");
        var summary = positionName(position) + "\n" + accountName(position) + "\n" + lotText(position.optInt("lots"))
                + " to sell · Option CMP " + (cmp == null ? "—" : money(cmp));
        new AlertDialog.Builder(this)
                .setTitle("Close position").setMessage(summary)
                .setPositiveButton("Sell at current bid", (dialog, which) -> startAction("close", closeBody(position)))
                .setNeutralButton("Limit", (dialog, which) -> showLimit(position))
                .setNegativeButton("Back", null).show();
    }

    private void showLimit(JSONObject position) {
        var fields = column();
        fields.setPadding(dp(20), 0, dp(20), 0);
        EditText price = field(fields, "Minimum sell price (₹)", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        var dialog = new AlertDialog.Builder(this).setTitle("Sell " + lotText(position.optInt("lots")) + " · Limit")
                .setMessage(positionName(position) + "\n" + accountName(position)).setView(fields)
                .setPositiveButton("Place limit", null).setNegativeButton("Back", null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            try {
                var limit = new BigDecimal(price.getText().toString().trim());
                double amount = limit.doubleValue();
                if (amount <= 0 || !Double.isFinite(amount)) throw new NumberFormatException();
                var body = closeBody(position);
                put(body, "limit", amount);
                dialog.dismiss();
                startAction("close", body);
            } catch (NumberFormatException invalid) {
                price.setError("Enter a positive limit price");
            }
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        price.requestFocus();
    }

    private JSONObject closeBody(JSONObject position) {
        JSONObject body = object();
        put(body, "revision", position.optLong("revision"));
        put(body, "brokerAccountId", position.optLong("brokerAccountId"));
        if (!position.isNull("limitId")) put(body, "limitId", position.optString("limitId"));
        return body;
    }

    private boolean canSubmit() {
        return streamReady && snapshot != null && pending == null && !submitting;
    }

    private void startAction(String action, JSONObject body) {
        if (!canSubmit()) return;
        put(body, "actionId", UUID.randomUUID().toString());
        pending = new Pending(action, body);
        submitPending();
    }

    private void submitPending() {
        if (pending == null || submitting || api == null) return;
        submitting = true;
        render();
        var action = pending;
        var client = api;
        orders.execute(() -> {
            try {
                String result = client.submit(action.action(), action.body());
                runOnUiThread(() -> finishAction(result, false, false));
            } catch (TradingApi.ApiError failure) {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    finishAction(error(failure), true, false);
                    if (failure.code == 401) disconnect(error(failure));
                });
            } catch (Exception failure) {
                runOnUiThread(() -> finishAction("Order status unknown. Retry the same order to check safely.", true, true));
            }
        });
    }

    private void finishAction(String result, boolean failed, boolean uncertain) {
        if (isDestroyed()) return;
        submitting = false;
        if (!uncertain) pending = null;
        // Hide old executable tickets until the server confirms the new position.
        snapshot = null;
        messageIsError = failed;
        message = result;
        render();
        connectStream();
    }

    private void disconnect(String reason) {
        savedSignIn.clear();
        api = null;
        generation++;
        stopStream();
        futureId = 0;
        showLogin(reason);
    }

    private void resetLayout() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BACKGROUND);
        content = column();
        content.setPadding(dp(15), dp(10), dp(15), dp(20));
        scroll.addView(content);
        setContentView(scroll);
    }

    private void header(String title, String subtitle) {
        var tag = text(subtitle, 12, BLUE);
        bold(tag);
        content.addView(tag);
        var name = text(title, 23, INK);
        bold(name);
        content.addView(name, spaced(-1, 4));
    }

    private LinearLayout section() {
        var layout = column();
        layout.setPadding(dp(12), dp(10), dp(12), dp(10));
        layout.setBackground(background(SURFACE, LINE));
        content.addView(layout, spaced(-1, 10));
        return layout;
    }

    private EditText field(LinearLayout container, String label, int inputType) {
        var field = new EditText(this);
        field.setSingleLine(true);
        field.setHint(label);
        field.setContentDescription(label);
        field.setInputType(inputType);
        container.addView(field, spaced(-1, 5));
        return field;
    }

    private Button button(String label, boolean primary) {
        var button = new Button(this);
        button.setAllCaps(false);
        button.setTextSize(13);
        button.setMinHeight(dp(48));
        button.setMinWidth(dp(44));
        button.setMinimumWidth(dp(44));
        button.setPadding(dp(8), dp(5), dp(8), dp(5));
        button.setText(label);
        styleButton(button, primary);
        return button;
    }

    private void styleButton(Button button, boolean primary) {
        button.setBackgroundTintList(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{LINE, primary ? BLUE : TINT}));
        button.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{MUTED, primary ? SURFACE : BLUE}));
    }

    private GradientDrawable background(int color, int outline) {
        var shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(13));
        shape.setStroke(dp(1), outline);
        return shape;
    }

    private TextView text(String value, float size, int color) {
        var label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        return label;
    }

    private static void bold(TextView label) {
        label.setTypeface(label.getTypeface(), Typeface.BOLD);
    }

    private LinearLayout column() {
        var layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        var layout = new LinearLayout(this);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private LinearLayout.LayoutParams spaced(int width, int top) {
        var params = new LinearLayout.LayoutParams(width, -2);
        params.topMargin = dp(top);
        return params;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private String money(double amount) {
        return currency.format(amount);
    }

    private void setPnl(TextView target, Double value) {
        target.setText(value == null ? "—" : (value > 0 ? "+" : value < 0 ? "−" : "") + money(Math.abs(value)));
        target.setTextColor(value != null && value > 0 ? GREEN : value != null && value < 0 ? RED : INK);
    }

    private static String lotText(int lots) {
        return lots + (lots == 1 ? " lot" : " lots");
    }

    private static String accountName(JSONObject row) {
        return row.optString("userLabel") + " · " + row.optString("brokerLabel");
    }

    private static String positionName(JSONObject position) {
        return strike(position) + " " + position.optString("side") + " · " + position.optString("expiry");
    }

    private static String strike(JSONObject item) {
        return BigDecimal.valueOf(item.optDouble("strike", 0)).stripTrailingZeros().toPlainString();
    }

    private static Double number(JSONObject source, String key) {
        return source == null || source.isNull(key) ? null : source.optDouble(key);
    }

    private static JSONArray array(JSONObject source, String key) {
        return source == null || source.optJSONArray(key) == null ? new JSONArray() : source.optJSONArray(key);
    }

    private static JSONObject side(JSONArray list, String side) {
        for (int i = 0; i < list.length(); i++) {
            JSONObject row = list.optJSONObject(i);
            if (row != null && side.equals(row.optString("side"))) return row;
        }
        return null;
    }

    private static JSONObject object() {
        return new JSONObject();
    }

    private static void put(JSONObject object, String key, Object value) {
        try {
            object.put(key, value);
        } catch (JSONException invalid) {
            throw new IllegalArgumentException("Invalid " + key, invalid);
        }
    }

    private static String error(Exception failure) {
        if (failure instanceof TradingApi.ApiError || failure instanceof IllegalArgumentException) {
            return failure.getMessage();
        }
        return "Could not reach the trading server.";
    }
}
