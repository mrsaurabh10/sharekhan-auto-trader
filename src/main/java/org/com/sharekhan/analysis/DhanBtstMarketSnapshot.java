package org.com.sharekhan.analysis;

import org.com.sharekhan.auth.AccessTokenPersistenceService;
import org.com.sharekhan.repository.BrokerCredentialsRepository;
import org.com.sharekhan.util.CryptoService;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

@Service
public class DhanBtstMarketSnapshot {
    private final BrokerCredentialsRepository credentials;
    private final AccessTokenPersistenceService tokens;
    private final CryptoService crypto;
    private final long accountId;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    public DhanBtstMarketSnapshot(BrokerCredentialsRepository credentials, AccessTokenPersistenceService tokens,
                                 CryptoService crypto, @Value("${app.stock-history.dhan-credential-id:0}") long accountId) {
        this.credentials = credentials;
        this.tokens = tokens;
        this.crypto = crypto;
        this.accountId = accountId;
    }

    public JSONObject fetch(JSONObject instruments) {
        var account = credentials.findById(accountId)
                .filter(row -> "Dhan".equalsIgnoreCase(row.getBrokerName()) && Boolean.TRUE.equals(row.getActive()))
                .orElseThrow(() -> new IllegalStateException("Configure the Dhan market-data account for BTST"));
        var token = tokens.findLatestByBrokerAndBrokerCredentialsId("Dhan", accountId)
                .filter(row -> row.getToken() != null && !row.getToken().isBlank() && row.getExpiry() != null
                        && row.getExpiry().isAfter(Instant.now().plusSeconds(30)))
                .orElseThrow(() -> new IllegalStateException("The configured Dhan market-data session is unavailable"));
        String client = crypto.decrypt(account.getClientCode());
        if (client == null || !client.matches("[0-9]{1,20}"))
            throw new IllegalStateException("The configured Dhan client ID is unavailable");
        var request = HttpRequest.newBuilder(URI.create("https://api.dhan.co/v2/marketfeed/quote"))
                .timeout(Duration.ofSeconds(8)).header("access-token", token.getToken()).header("client-id", client)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(instruments.toString())).build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                if (response.statusCode() != 200) throw new IllegalStateException("Dhan quote HTTP " + response.statusCode());
                byte[] bytes = body.readNBytes(3_000_001);
                if (bytes.length > 3_000_000) throw new IllegalStateException("Dhan quote response exceeds size limit");
                var json = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                if (!"success".equalsIgnoreCase(json.optString("status")))
                    throw new IllegalStateException("Dhan market snapshot unavailable");
                return json.getJSONObject("data");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Dhan market snapshot interrupted");
        } catch (IOException unavailable) {
            throw new IllegalStateException("Dhan market snapshot connection unavailable");
        }
    }
}
