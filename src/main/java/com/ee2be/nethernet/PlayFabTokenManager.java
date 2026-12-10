package com.ee2be.nethernet;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Acquires and caches an anonymous PlayFab {@code MCToken} for Microsoft's
 * NetherNet Xbox RPC signaling service.
 *
 * <p>Auth chain: PlayFab {@code LoginWithCustomID} -> {@code SessionTicket} ->
 * {@code authorization.franchise.minecraft-services.net/api/v1.0/session/start} -> {@code MCToken} + {@code pmid}.
 */
public final class PlayFabTokenManager {
    private static final Logger log = LoggerFactory.getLogger(PlayFabTokenManager.class);

    private static final String PLAYFAB_LOGIN_URL = "https://6955f.playfabapi.com/Client/LoginWithCustomID";
    private static final String SESSION_START_URL = "https://authorization.franchise.minecraft-services.net/api/v1.0/session/start";
    private static final String TITLE_ID = "6955F";
    private static final String CLIENT_USER_AGENT = "libhttpclient/1.0.0.0";
    private static final String GAME_VERSION = "1.21.133";
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(15);
    private static final long TOKEN_EXPIRY_MARGIN_MILLIS = 10 * 60 * 1000L;

    private static HttpClient http;

    private final String customId;
    private final String deviceId;

    private volatile String sessionTicket;
    private volatile String mcToken;
    private volatile String mcTokenExpiry;
    private volatile String pmsgId;

    public PlayFabTokenManager(String customId, String deviceId) {
        this.customId = customId;
        this.deviceId = deviceId;
    }

    public String authenticate() {
        String cached = mcToken;
        if (cached != null && tokenStillValid()) {
            return cached;
        }
        return renew();
    }

    public String renew() {
        try {
            loginToPlayFab();
            obtainMCToken();
            return mcToken;
        } catch (Exception e) {
            log.error("[NetherNet] PlayFab authentication failed: {}", e.getMessage());
            return null;
        }
    }

    public void invalidate() {
        mcToken = null;
        mcTokenExpiry = null;
        sessionTicket = null;
    }

    public String getMCToken() {
        return mcToken;
    }

    public String getPmsgId() {
        return pmsgId;
    }

    private boolean tokenStillValid() {
        String expiry = mcTokenExpiry;
        if (expiry == null) {
            return false;
        }
        try {
            long expiresAt;
            try {
                expiresAt = Instant.parse(expiry).toEpochMilli();
            } catch (Exception e) {
                expiresAt = OffsetDateTime.parse(expiry).toInstant().toEpochMilli();
            }
            return expiresAt - TOKEN_EXPIRY_MARGIN_MILLIS > System.currentTimeMillis();
        } catch (Exception e) {
            return false;
        }
    }

    private void loginToPlayFab() throws IOException {
        JsonObject response;
        try {
            response = postJson(PLAYFAB_LOGIN_URL, loginBody(customId, false));
        } catch (HttpStatusException e) {
            if (!e.isAccountNotFound()) {
                throw e;
            }
            response = postJson(PLAYFAB_LOGIN_URL, loginBody(customId, true));
        }

        if (!response.has("data") || !response.getAsJsonObject("data").has("SessionTicket")) {
            throw new IOException("PlayFab login response missing SessionTicket");
        }
        this.sessionTicket = response.getAsJsonObject("data").get("SessionTicket").getAsString();
        log.debug("[NetherNet] PlayFab anonymous login succeeded");
    }

    private static String loginBody(String customId, boolean createAccount) {
        return """
                {
                   "CreateAccount" : %s,
                   "CustomId" : %s,
                   "InfoRequestParameters" : {
                      "GetPlayerProfile" : true,
                      "GetUserAccountInfo" : true
                   },
                   "TitleId" : "%s"
                }
                """.formatted(createAccount, new JsonPrimitive(customId), TITLE_ID);
    }

    private void obtainMCToken() throws IOException {
        if (sessionTicket == null) {
            throw new IOException("No PlayFab session ticket available");
        }
        JsonObject response = postJson(SESSION_START_URL, sessionStartBody(deviceId, sessionTicket));

        if (!(response.get("result") instanceof JsonObject result)
                || !(result.get("authorizationHeader") instanceof JsonPrimitive header)
                || !header.isString()
                || header.getAsString().isBlank()) {
            throw new IOException("session/start response missing authorizationHeader");
        }

        String token = header.getAsString();
        JsonElement validUntil = result.get("validUntil");
        String expiry = (validUntil == null || validUntil.isJsonNull()) ? null : validUntil.getAsString();

        this.mcToken = token;
        this.mcTokenExpiry = expiry;
        this.pmsgId = extractPmsgId(token);
        log.debug("[NetherNet] Acquired MCToken (pmid={})", pmsgId);
    }

    private static String sessionStartBody(String deviceId, String sessionTicket) {
        JsonArray capabilities = new JsonArray();
        capabilities.add("RayTracing");

        JsonObject device = new JsonObject();
        device.addProperty("applicationType", "MinecraftPE");
        device.add("capabilities", capabilities);
        device.addProperty("gameVersion", GAME_VERSION);
        device.addProperty("hardwareMemoryTier", 5);
        device.addProperty("id", deviceId);
        device.addProperty("isPreview", false);
        device.addProperty("memory", "29687091200");
        device.addProperty("platform", "Win32");
        device.addProperty("playFabTitleId", TITLE_ID);
        device.addProperty("storePlatform", "uwp.store");
        device.add("treatmentOverrides", null);
        device.addProperty("type", "Win32");

        JsonObject user = new JsonObject();
        user.addProperty("language", "en");
        user.addProperty("languageCode", "en-US");
        user.addProperty("regionCode", "US");
        user.addProperty("token", sessionTicket);
        user.addProperty("tokenType", "PlayFab");

        JsonObject payload = new JsonObject();
        payload.add("device", device);
        payload.add("user", user);
        return payload + "\n";
    }

    private static String extractPmsgId(String token) {
        String[] parts = token.split(" ", 2);
        if (parts.length < 2) {
            return null;
        }
        String[] jwtParts = parts[1].split("\\.");
        if (jwtParts.length < 2) {
            return null;
        }
        try {
            String payload = new String(Base64.getUrlDecoder().decode(jwtParts[1]), StandardCharsets.UTF_8);
            JsonObject claims = JsonParser.parseString(payload).getAsJsonObject();
            return claims.has("pmid") ? claims.get("pmid").getAsString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static synchronized HttpClient http() {
        if (http == null) {
            http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        }
        return http;
    }

    private static JsonObject postJson(String url, String jsonBody) throws IOException {
        URI uri = URI.create(url);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .header("User-Agent", CLIENT_USER_AGENT)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();

        CompletableFuture<HttpResponse<String>> pending =
                http().sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        HttpResponse<String> response;
        try {
            response = pending.get(HTTP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new IOException("Timed out waiting for " + uri.getHost());
        } catch (ExecutionException e) {
            throw (e.getCause() instanceof IOException io) ? io : new IOException(e.getCause());
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            InterruptedIOException io = new InterruptedIOException("Interrupted while contacting " + url);
            io.initCause(e);
            throw io;
        }

        if (response.statusCode() / 100 != 2) {
            throw new HttpStatusException(response.statusCode(), response.body());
        }
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static final class HttpStatusException extends IOException {
        private final int status;
        private final String body;

        HttpStatusException(int status, String body) {
            super("HTTP " + status + ": " + body);
            this.status = status;
            this.body = body;
        }

        boolean isAccountNotFound() {
            if (status != 400) {
                return false;
            }
            try {
                JsonElement code = JsonParser.parseString(body).getAsJsonObject().get("errorCode");
                return code instanceof JsonPrimitive number && number.isNumber()
                        && number.getAsBigDecimal().compareTo(BigDecimal.valueOf(1001)) == 0;
            } catch (RuntimeException e) {
                return false;
            }
        }
    }
}
