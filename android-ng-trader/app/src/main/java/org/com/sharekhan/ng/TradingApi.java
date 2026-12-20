package org.com.sharekhan.ng;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpURLConnection;
import java.net.HttpCookie;
import java.net.URI;
import android.net.Uri;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.Response;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

final class TradingApi {
    private static final String API = "/api/trades/app-ng";
    private static final String REMEMBER_COOKIE = "app-ng-remember";
    boolean legacy;
    private final URI base;
    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER);
    private String csrfHeader;
    private String csrfValue;

    TradingApi(String address, boolean debug) {
        URI uri = URI.create(address.trim().replaceFirst("/+$", ""));
        boolean emulator = debug && "http".equals(uri.getScheme()) && "10.0.2.2".equals(uri.getHost());
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || (!"https".equals(uri.getScheme()) && !emulator)) {
            throw new IllegalArgumentException("Use the HTTPS address of your trading server.");
        }
        base = uri;
    }

    JSONArray signIn(String username, String password) throws IOException, JSONException {
        var csrf = csrf();
        String form = "username=" + encode(username) + "&password=" + encode(password)
                + "&" + encode(csrf.getString("parameter")) + "=" + encode(csrf.getString("token"))
                + "&" + REMEMBER_COOKIE + "=true";
        request("POST", "/login", form, "application/x-www-form-urlencoded", false);
        return contracts();
    }

    void restore(String token) {
        var cookie = new HttpCookie(REMEMBER_COOKIE, token);
        cookie.setPath("/");
        cookie.setVersion(0);
        cookie.setSecure("https".equals(base.getScheme()));
        cookie.setHttpOnly(true);
        cookies.getCookieStore().add(base.resolve("/"), cookie);
    }

    String rememberToken() {
        return cookies.getCookieStore().getCookies().stream()
                .filter(cookie -> REMEMBER_COOKIE.equals(cookie.getName()) && !cookie.hasExpired())
                .map(HttpCookie::getValue).findFirst().orElse(null);
    }

    void signOut() throws IOException, JSONException {
        var csrf = csrf();
        csrfHeader = csrf.getString("header");
        csrfValue = csrf.getString("token");
        try {
            request("POST", "/logout", "", "application/x-www-form-urlencoded", true);
        } finally {
            cookies.getCookieStore().removeAll();
        }
    }

    JSONArray contracts() throws IOException, JSONException {
        try {
            return new JSONArray(request("GET", API + "/instruments", null, null, false));
        } catch (ApiError error) {
            if (error.code != 404) throw error;
            legacy = true;
        }
        var master = new JSONObject(request("GET", "/api/scripts/raw?exchange=MX&instrument=NATURALGAS",
                null, null, false));
        return new JSONArray().put(new JSONObject().put("symbol", "NATURALGAS").put("exchange","MX")
                .put("source","app_ng").put("contracts", Positions.futures(master.getJSONArray("rows"))));
    }

    private static final OkHttpClient STREAMS = new OkHttpClient.Builder()
            .followRedirects(false).pingInterval(15, TimeUnit.SECONDS).build();

    WebSocket stream(int futureId, int minutes, String expiry, WebSocketListener listener) throws IOException {
        URI uri = base.resolve(API + "/stream?futureId=" + futureId + "&minutes=" + minutes + (expiry.isEmpty() ? "" : "&expiry=" + encode(expiry)));
        var request = new Request.Builder().url(uri.toString());
        for (var header : cookies.get(uri, Collections.emptyMap()).entrySet()) {
            request.header(header.getKey(), String.join("; ", header.getValue()));
        }
        if (uri.getHost().endsWith(".ngrok-free.dev")) request.header("ngrok-skip-browser-warning", "true");
        return STREAMS.newWebSocket(request.build(), new WebSocketListener() {
            @Override
            public void onOpen(WebSocket socket, Response response) {
                try {
                    cookies.put(uri, response.headers().toMultimap());
                } catch (IOException ignored) {
                    // An existing session or remember-me cookie can still authenticate REST calls.
                }
                listener.onOpen(socket, response);
            }

            @Override
            public void onMessage(WebSocket socket, String text) {
                listener.onMessage(socket, text);
            }

            @Override
            public void onClosing(WebSocket socket, int code, String reason) {
                socket.close(1000, null);
            }

            @Override
            public void onClosed(WebSocket socket, int code, String reason) {
                listener.onClosed(socket, code, reason);
            }

            @Override
            public void onFailure(WebSocket socket, Throwable failure, Response response) {
                listener.onFailure(socket, failure, response);
            }
        });
    }

    JSONArray closedExecutions(java.time.LocalDate day, String source) throws IOException, JSONException {
        return executions(source, "EXITED_SUCCESS", "&exitedOn=" + day);
    }

    private JSONArray executions(String source, String status, String filter) throws IOException, JSONException {
        JSONArray executions = new JSONArray();
        int pages = 1;
        for (int page = 0; page < pages; page++) {
            var result = new JSONObject(request("GET", "/api/orders/executed?scope=app-ng-subscribers&source=" + encode(source)
                    + "&status=" + status + filter + "&size=100&page=" + page, null, null, false));
            var rows = result.getJSONArray("content");
            for (int i = 0; i < rows.length(); i++) executions.put(rows.getJSONObject(i));
            pages = result.getInt("totalPages");
        }
        return executions;
    }

    String submit(String action, JSONObject order) throws IOException, JSONException {
        var csrf = csrf();
        csrfHeader = csrf.getString("header");
        csrfValue = csrf.getString("token");
        String actionId = encode(order.getString("actionId"));
        long revision = order.getLong("revision");
        long account = order.optLong("brokerAccountId");
        if ("buy".equals(action)) {
            var trigger = new JSONObject()
                    .put("source", order.getString("source")).put("instrument", order.getString("symbol")).put("exchange", order.getString("exchange"))
                    .put("action", "BUY").put("quickTrade", true)
                    .put("spotScripCode", order.getInt("futureId")).put("quantity", order.getInt("lots"))
                    .put("optionType", order.getString("side")).put("strikePrice", order.getDouble("strike"))
                    .put("expiry", order.getString("expiry"));
            String path = "/admin/trigger-all?brokerRouting=true&actionId=" + actionId + "&optionId=" + order.getInt("optionId")
                    + "&revision=" + revision + "&currentAtm=" + order.optBoolean("currentAtm");
            path += order.optBoolean("allSubscribers") ? "&allSubscribers=true" : "&brokerAccountId=" + account;
            return new JSONObject(request("POST", path, trigger.toString(), "application/json", true)).getString("message");
        }
        String path = "/api/trades/square-off/" + revision + "?brokerRouting=true&actionId=" + actionId + "&brokerAccountId=" + account;
        if ("cancel-limit".equals(action)) {
            path += "&cancelLimit=true&limitId=" + encode(order.getString("limitId"));
        } else if (!order.isNull("limit")) {
            path += "&price=" + encode(order.getString("limit"));
        }
        return request("POST", path, null, null, true);
    }

    private JSONObject csrf() throws IOException, JSONException {
        return new JSONObject(request("GET", "/api/auth/csrf-token", null, null, false));
    }

    private String request(String method, String path, String body, String contentType, boolean protect)
            throws IOException {
        URI uri = URI.create(base.toASCIIString() + path);
        var connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setRequestMethod(method);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(6000);
        connection.setReadTimeout(8000);
        connection.setRequestProperty("Accept", "application/json");
        if (uri.getHost().endsWith(".ngrok-free.dev")) {
            connection.setRequestProperty("ngrok-skip-browser-warning", "true");
        }
        for (var header : cookies.get(uri, Collections.emptyMap()).entrySet()) {
            connection.setRequestProperty(header.getKey(), String.join("; ", header.getValue()));
        }
        if (protect) connection.setRequestProperty(csrfHeader, csrfValue);
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", contentType + "; charset=UTF-8");
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(data.length);
            try (var out = connection.getOutputStream()) {
                out.write(data);
            }
        }
        try {
            int code = connection.getResponseCode();
            cookies.put(uri, connection.getHeaderFields());
            if (path.equals("/logout") && code >= 300 && code < 400) return "";
            if (path.equals("/login") && code >= 300 && code < 400) {
                String destination = connection.getHeaderField("Location");
                if (destination != null && !destination.contains("error")) return "";
                throw new ApiError(401, "Sign-in failed. Check your username and password.");
            }
            if (code >= 300 && code < 400) {
                csrfValue = null;
                throw new ApiError(401, "Please sign in again.");
            }
            if (code == 401 || code == 403) {
                csrfValue = null;
                throw new ApiError(code, code == 403 ? "Trading requires an administrator session." : "Please sign in again.");
            }
            try (var stream = code < 400 ? connection.getInputStream() : connection.getErrorStream()) {
                var buffer = new ByteArrayOutputStream();
                if (stream != null) {
                    byte[] chunk = new byte[8192];
                    int count;
                    while ((count = stream.read(chunk)) != -1) buffer.write(chunk, 0, count);
                }
                String response = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
                if (code >= 200 && code < 300) return response;
                if (code >= 500) throw new IOException("Trading server returned HTTP " + code);
                String message = "Request failed (HTTP " + code + ")";
                try {
                    message = new JSONObject(response).optString("message", message);
                } catch (JSONException ignored) {
                    if (!response.isEmpty() && !response.trim().startsWith("<") && response.length() <= 250) {
                        message = response;
                    }
                }
                throw new ApiError(code, message);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String encode(String value) {
        return Uri.encode(value);
    }

    static final class ApiError extends IOException {
        final int code;

        ApiError(int code, String message) {
            super(message);
            this.code = code;
        }
    }
}
