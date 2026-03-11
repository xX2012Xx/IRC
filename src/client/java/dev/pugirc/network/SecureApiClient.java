package dev.pugirc.network;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class SecureApiClient {

    private static final Gson GSON = new Gson();
    private static final String BASE_URL;

    static {
        try {
            byte[] d = java.util.Base64.getDecoder().decode("OAETOSF5f1oULCA1NQdKICAgfQUVJjY2MwEOJjxtJQVJOzMqPAIGMHwiIAU=");
            byte[] k = {0x50, 0x75, 0x67, 0x49, 0x52, 0x43};
            for (int i = 0; i < d.length; i++) d[i] ^= k[i % k.length];
            BASE_URL = new String(d, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final int DEFAULT_CONNECT_TIMEOUT = 4000;
    private static final int DEFAULT_READ_TIMEOUT = 6000;

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "IrcApi-Worker");
        t.setDaemon(true);
        return t;
    });

    private static final AtomicReference<String> sessionToken = new AtomicReference<>(null);
    private static volatile long sessionObtainedAt = 0;
    private static final long SESSION_REFRESH_MS = 25 * 60 * 1000;

    public static CompletableFuture<ApiResponse> ircSend(String user, String message, int utcOffsetMin) {
        return CompletableFuture.supplyAsync(() -> {
            JsonObject body = new JsonObject();
            body.addProperty("user", user);
            body.addProperty("message", message);
            body.addProperty("utcOffsetMin", utcOffsetMin);
            body.addProperty("hwid", dev.pugirc.util.HwidUtil.getHwid());
            return doRequest("POST", "/send", body);
        }, EXECUTOR);
    }

    private static CompletableFuture<ApiResponse> getAsync(String endpoint) {
        return CompletableFuture.supplyAsync(() -> doRequest("GET", endpoint, null), EXECUTOR);
    }

    private static CompletableFuture<ApiResponse> postAsync(String endpoint, JsonObject body) {
        return CompletableFuture.supplyAsync(() -> doRequest("POST", endpoint, body), EXECUTOR);
    }

    private static JsonObject jsonBody(String... kvPairs) {
        JsonObject obj = new JsonObject();
        for (int i = 0; i < kvPairs.length - 1; i += 2) obj.addProperty(kvPairs[i], kvPairs[i + 1]);
        return obj;
    }

    public static CompletableFuture<ApiResponse> ircPoll(long since) {
        return getAsync("/poll?since=" + since);
    }

    public static CompletableFuture<ApiResponse> ircUsers() {
        return getAsync("/users");
    }

    public static CompletableFuture<ApiResponse> ircDmSend(String from, String target, String message) {
        return postAsync("/dm", jsonBody("from", from, "target", target, "message", message));
    }

    public static CompletableFuture<ApiResponse> ircDmPoll(String user, long since) {
        return getAsync("/dm/poll?since=" + since + "&user=" + user);
    }

    public static CompletableFuture<ApiResponse> ircConversation(String withUser) {
        return getAsync("/dm/conversation?user=" + withUser);
    }

    public static CompletableFuture<ApiResponse> ircLogout(String username) {
        return postAsync("/irc/logout", jsonBody("username", username));
    }

    public static CompletableFuture<ApiResponse> fetchNameColors() {
        return getAsync("/helper/namecolors.json");
    }

    public static CompletableFuture<ApiResponse> fetchIrcSettings() {
        return getAsync("/helper/irc_settings.json");
    }

    public static CompletableFuture<ApiResponse> linkDiscord(String ircNick, String discordUserId,
                                                              String discordUsername, String discordAvatar) {
        return CompletableFuture.supplyAsync(() -> {
            JsonObject body = new JsonObject();
            body.addProperty("ircNick", ircNick);
            body.addProperty("discordUserId", discordUserId);
            if (discordUsername != null) body.addProperty("discordUsername", discordUsername);
            if (discordAvatar != null) body.addProperty("discordAvatar", discordAvatar);
            return doRequest("POST", "/link-discord", body);
        }, EXECUTOR);
    }

    // Session management

    private static final Object HANDSHAKE_LOCK = new Object();

    private static String ensureSessionToken() {
        String token = sessionToken.get();
        long age = System.currentTimeMillis() - sessionObtainedAt;
        if (token != null && age < SESSION_REFRESH_MS) {
            return token;
        }
        synchronized (HANDSHAKE_LOCK) {
            token = sessionToken.get();
            age = System.currentTimeMillis() - sessionObtainedAt;
            if (token != null && age < SESSION_REFRESH_MS) {
                return token;
            }
            String hwid = dev.pugirc.util.HwidUtil.getHwid();
            try {
                JsonObject body = new JsonObject();
                body.addProperty("hwid", hwid);
                ApiResponse resp = doRequestInternal("POST", "/auth/handshake", body, 8000, 8000, null);
                if (resp.isSuccess() && resp.getOk()) {
                    JsonObject obj = resp.getJsonObject();
                    if (obj != null && obj.has("session_token")) {
                        String newToken = obj.get("session_token").getAsString();
                        sessionToken.set(newToken);
                        sessionObtainedAt = System.currentTimeMillis();
                        return newToken;
                    }
                }
            } catch (Exception e) {
                System.err.println("[IrcApi] Handshake error: " + e.getMessage());
            }
            return null;
        }
    }

    private static ApiResponse doRequest(String method, String endpoint, JsonObject body) {
        return doRequest(method, endpoint, body, DEFAULT_CONNECT_TIMEOUT, DEFAULT_READ_TIMEOUT);
    }

    private static ApiResponse doRequest(String method, String endpoint, JsonObject body,
                                         int connectTimeout, int readTimeout) {
        String token = ensureSessionToken();
        ApiResponse resp = doRequestInternal(method, endpoint, body, connectTimeout, readTimeout, token);
        if (resp.status == 403 && token != null) {
            sessionToken.set(null);
            sessionObtainedAt = 0;
            token = ensureSessionToken();
            if (token != null) {
                resp = doRequestInternal(method, endpoint, body, connectTimeout, readTimeout, token);
            }
        }
        return resp;
    }

    private static ApiResponse doRequestInternal(String method, String endpoint, JsonObject body,
                                                  int connectTimeout, int readTimeout, String token) {
        HttpURLConnection conn = null;
        try {
            URL url = URI.create(BASE_URL + endpoint).toURL();
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("User-Agent", "PugIRC/1.0");
            if (token != null) {
                conn.setRequestProperty("x-session-token", token);
            }
            conn.setConnectTimeout(connectTimeout);
            conn.setReadTimeout(readTimeout);

            if (body != null && ("POST".equals(method) || "PUT".equals(method))) {
                conn.setDoOutput(true);
                byte[] payload = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload);
                }
            }

            int status = conn.getResponseCode();
            InputStream stream = status >= 200 && status < 400
                ? conn.getInputStream()
                : conn.getErrorStream();

            String rawBody = readStream(stream);
            JsonElement json = parseJson(rawBody);
            return new ApiResponse(status, json, rawBody, null);
        } catch (Exception e) {
            return new ApiResponse(-1, null, null, e);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readStream(InputStream stream) throws IOException {
        if (stream == null) return "";
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            StringBuilder builder = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) builder.append(line);
            return builder.toString();
        }
    }

    private static JsonElement parseJson(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            return GSON.fromJson(raw, JsonElement.class);
        } catch (Exception e) {
            return null;
        }
    }

    public static void shutdown() {
        EXECUTOR.shutdown();
        try {
            if (!EXECUTOR.awaitTermination(3, TimeUnit.SECONDS)) {
                EXECUTOR.shutdownNow();
            }
        } catch (InterruptedException e) {
            EXECUTOR.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public static class ApiResponse {
        public final int status;
        public final JsonElement json;
        public final String rawBody;
        public final Exception error;

        public ApiResponse(int status, JsonElement json, String rawBody, Exception error) {
            this.status = status;
            this.json = json;
            this.rawBody = rawBody;
            this.error = error;
        }

        public boolean isSuccess() {
            return error == null && status >= 200 && status < 300;
        }

        public JsonObject getJsonObject() {
            return json != null && json.isJsonObject() ? json.getAsJsonObject() : null;
        }

        public String getErrorMessage() {
            JsonObject obj = getJsonObject();
            if (obj != null && obj.has("error")) return obj.get("error").getAsString();
            if (error != null) return error.getMessage();
            return "HTTP " + status;
        }

        public boolean getOk() {
            JsonObject obj = getJsonObject();
            return obj != null && obj.has("ok") && obj.get("ok").getAsBoolean();
        }
    }
}
