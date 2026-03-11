package dev.pugirc.discord;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.pugirc.network.SecureApiClient;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.UnixDomainSocketAddress;

public class DiscordIRCBridge {
    private static DiscordIRCBridge INSTANCE;

    private String discordUserId = null;
    private String discordUsername = null;
    private String discordDiscriminator = null;
    private String discordGlobalName = null;
    private String discordAvatar = null;
    private String arrpcFallbackUserId = null;
    private String arrpcFallbackUsername = null;
    private String arrpcFallbackDiscriminator = null;
    private String arrpcFallbackGlobalName = null;
    private String arrpcFallbackAvatar = null;
    private boolean arrpcFallbackActive = false;
    private boolean linked = false;
    private boolean connecting = false;
    private long lastAttemptTime = 0;
    private static final long RETRY_COOLDOWN_MS = 60000;
    private RandomAccessFile pipe;
    private SocketChannel unixSocket;
    private Process socatBridge;
    private java.net.Socket tcpSocketConnection;
    private java.io.InputStream tcpInputStream;
    private java.io.OutputStream tcpOutputStream;
    private InputStream activeInputStream;
    private OutputStream activeOutputStream;

    private static final Gson GSON = new Gson();
    private static final boolean IS_WINDOWS = System.getProperty("os.name").toLowerCase().contains("win");
    private static final boolean IS_MAC = System.getProperty("os.name").toLowerCase().contains("mac");
    private static final boolean IS_FLATPAK = checkFlatpak();

    private static final long DISCORD_APP_ID = 1239795044010164306L;

    private static final int OP_HANDSHAKE = 0;
    private static final int OP_FRAME = 1;

    private DiscordIRCBridge() {}

    public static DiscordIRCBridge getInstance() {
        if (INSTANCE == null) {
            INSTANCE = new DiscordIRCBridge();
        }
        return INSTANCE;
    }

    public void init(final String ircNick) {
        if (connecting) return;
        if (linked && !arrpcFallbackActive) return;

        resetArrpcCandidate();

        long now = System.currentTimeMillis();
        if (now - lastAttemptTime < RETRY_COOLDOWN_MS) return;
        lastAttemptTime = now;

        final String resolvedNick = ircNick != null && !ircNick.isEmpty() ? ircNick : "<unknown>";
        connecting = true;

        new Thread(() -> {
            try {
                boolean foundRealDiscord = false;

                if (IS_WINDOWS) {
                    for (int i = 0; i < 10 && !foundRealDiscord; i++) {
                        try {
                            String pipeName = "\\\\.\\pipe\\discord-ipc-" + i;
                            pipe = new RandomAccessFile(pipeName, "rw");
                            if (tryHandshakeAndValidate(resolvedNick)) {
                                foundRealDiscord = true;
                            } else {
                                try { pipe.close(); } catch (Exception e) {}
                                pipe = null;
                            }
                        } catch (IOException e) {}
                    }
                } else {
                    String[] possiblePaths = getUnixSocketPaths();
                    outer:
                    for (String basePath : possiblePaths) {
                        for (int i = 0; i < 10; i++) {
                            try {
                                Path socketPath = Path.of(basePath, "discord-ipc-" + i);
                                if (Files.exists(socketPath)) {
                                    UnixDomainSocketAddress address = UnixDomainSocketAddress.of(socketPath);
                                    unixSocket = SocketChannel.open(address);
                                    unixSocket.configureBlocking(true);
                                    activeInputStream = Channels.newInputStream(unixSocket);
                                    activeOutputStream = Channels.newOutputStream(unixSocket);
                                    if (tryHandshakeAndValidate(resolvedNick)) {
                                        foundRealDiscord = true;
                                        break outer;
                                    } else {
                                        closeActiveConnection();
                                    }
                                }
                            } catch (IOException e) {}
                        }
                    }
                }

                if (!foundRealDiscord && IS_FLATPAK) {
                    String hostSocket = findHostDiscordSocket();
                    if (hostSocket != null) {
                        String bridgeResult = startFlatpakBridge(hostSocket);
                        if (bridgeResult != null && bridgeResult.startsWith("TCP:")) {
                            int port = Integer.parseInt(bridgeResult.substring(4));
                            try {
                                java.net.Socket tcpSocket = new java.net.Socket("127.0.0.1", port);
                                try { tcpSocket.setSoTimeout(2000); } catch (Exception ignored) {}
                                tcpInputStream = tcpSocket.getInputStream();
                                tcpOutputStream = tcpSocket.getOutputStream();
                                tcpSocketConnection = tcpSocket;
                                activeInputStream = tcpInputStream;
                                activeOutputStream = tcpOutputStream;
                                if (tryHandshakeAndValidate(resolvedNick)) {
                                    foundRealDiscord = true;
                                } else {
                                    closeActiveConnection();
                                }
                            } catch (IOException e) {}
                        }
                    }
                }

                if (!foundRealDiscord && arrpcFallbackUserId != null) {
                    discordUserId = arrpcFallbackUserId;
                    discordUsername = arrpcFallbackUsername;
                    discordDiscriminator = arrpcFallbackDiscriminator;
                    discordGlobalName = arrpcFallbackGlobalName;
                    discordAvatar = arrpcFallbackAvatar;
                    arrpcFallbackActive = true;
                    linked = true;
                    foundRealDiscord = true;
                    linkDiscordToIRC(resolvedNick);
                }

                connecting = false;
            } catch (Exception e) {
                connecting = false;
            } finally {
                if (!linked) closeActiveConnection();
            }
        }, "Discord-IPC-Thread").start();
    }

    private static String[] getUnixSocketPaths() {
        String xdgRuntime = System.getenv("XDG_RUNTIME_DIR");
        String tmpDir = System.getenv("TMPDIR");
        String temp = System.getenv("TEMP");
        String tmp = System.getenv("TMP");

        java.util.List<String> paths = new java.util.ArrayList<>();

        if (xdgRuntime != null && !xdgRuntime.isEmpty()) {
            paths.add(xdgRuntime);
            paths.add(xdgRuntime + "/app/com.discordapp.Discord");
            paths.add(xdgRuntime + "/app/com.discordapp.DiscordCanary");
            paths.add(xdgRuntime + "/app/com.discordapp.DiscordPTB");
            paths.add(xdgRuntime + "/app/dev.vencord.Vesktop");
            paths.add(xdgRuntime + "/app/io.github.vencord.Vesktop");
            paths.add(xdgRuntime + "/app/app.vencord.Vesktop");
            paths.add(xdgRuntime + "/app/net.legcord.Legcord");
            paths.add(xdgRuntime + "/app/io.github.spacingbat3.webcord");
            paths.add(xdgRuntime + "/snap.discord");
        }

        String uid = getLinuxUid();
        if (uid != null) {
            paths.add("/run/user/" + uid);
            paths.add("/run/user/" + uid + "/app/com.discordapp.Discord");
            paths.add("/run/user/" + uid + "/app/com.discordapp.DiscordCanary");
            paths.add("/run/user/" + uid + "/app/dev.vencord.Vesktop");
        }

        if (tmpDir != null && !tmpDir.isEmpty()) paths.add(tmpDir);
        if (temp != null && !temp.isEmpty()) paths.add(temp);
        if (tmp != null && !tmp.isEmpty()) paths.add(tmp);
        paths.add("/tmp");

        if (IS_MAC) {
            String home = System.getProperty("user.home");
            if (home != null) {
                paths.add(home + "/Library/Application Support/discord");
                paths.add(home + "/Library/Application Support/Vesktop");
            }
        }

        return paths.toArray(new String[0]);
    }

    private static String getLinuxUid() {
        try {
            String[] cmd = IS_FLATPAK
                    ? new String[]{"flatpak-spawn", "--host", "id", "-u"}
                    : new String[]{"id", "-u"};
            ProcessBuilder pb = new ProcessBuilder(cmd);
            Process p = pb.start();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()))) {
                String line = reader.readLine();
                if (line != null && !line.isEmpty()) return line.trim();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static boolean checkFlatpak() {
        String flatpakId = System.getenv("FLATPAK_ID");
        if (flatpakId != null && !flatpakId.isEmpty()) return true;
        return Files.exists(Path.of("/.flatpak-info"));
    }

    private static String findHostDiscordSocket() {
        try {
            ProcessBuilder uidPb = new ProcessBuilder("flatpak-spawn", "--host", "id", "-u");
            Process uidP = uidPb.start();
            String uid = null;
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(uidP.getInputStream()))) {
                uid = reader.readLine();
            }
            uidP.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
            if (uid == null || uid.isEmpty()) return null;
            uid = uid.trim();

            String[] basePaths = {
                    "/run/user/" + uid,
                    "/run/user/" + uid + "/app/com.discordapp.Discord",
                    "/run/user/" + uid + "/app/dev.vencord.Vesktop",
                    "/tmp"
            };
            for (String basePath : basePaths) {
                for (int i = 0; i < 10; i++) {
                    String socketPath = basePath + "/discord-ipc-" + i;
                    ProcessBuilder checkPb = new ProcessBuilder(
                            "flatpak-spawn", "--host", "test", "-S", socketPath);
                    Process checkP = checkPb.start();
                    boolean finished = checkP.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
                    if (finished && checkP.exitValue() == 0) return socketPath;
                }
            }
        } catch (Exception e) {}
        return null;
    }

    private String startFlatpakBridge(String hostSocketPath) {
        try {
            int port = 16372;
            try {
                new ProcessBuilder("flatpak-spawn", "--host", "pkill", "-f", "discord-ipc-bridge-" + port)
                    .start().waitFor(1, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception ignored) {}

            ProcessBuilder bridgePb = new ProcessBuilder(
                    "flatpak-spawn", "--host", "/bin/sh", "-c",
                    String.format("exec socat -d TCP-LISTEN:%d,fork,reuseaddr UNIX-CONNECT:%s 2>/dev/null & echo discord-ipc-bridge-%d",
                            port, hostSocketPath, port));
            socatBridge = bridgePb.start();
            Thread.sleep(200);

            ProcessBuilder checkPb = new ProcessBuilder(
                    "flatpak-spawn", "--host", "pgrep", "-f", "discord-ipc-bridge-" + port);
            Process checkP = checkPb.start();
            boolean running = checkP.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) && checkP.exitValue() == 0;
            if (running) return "TCP:" + port;
        } catch (Exception e) {}
        return null;
    }

    private boolean tryHandshakeAndValidate(String ircNick) {
        try {
            JsonObject handshake = new JsonObject();
            handshake.addProperty("v", 1);
            handshake.addProperty("client_id", String.valueOf(DISCORD_APP_ID));
            sendPacket(OP_HANDSHAKE, handshake);

            JsonObject ready = readPacket();
            if (ready == null) return false;

            if (ready.has("data")) {
                JsonObject data = ready.getAsJsonObject("data");
                if (data != null && data.has("user")) {
                    JsonObject user = data.getAsJsonObject("user");
                    if (user != null && user.has("id")) {
                        String rawUsername = user.has("username") ? user.get("username").getAsString() : "Unknown";
                        String userId = user.get("id").getAsString();

                        boolean arrpcLike = rawUsername != null && rawUsername.toLowerCase().contains("arrpc");
                        boolean hasArrpcConfig = dataContainsArrpcHint(data);
                        boolean validSnowflake = isLikelyDiscordSnowflake(userId);
                        if (arrpcLike || hasArrpcConfig) {
                            if (validSnowflake) rememberArrpcFallback(userId, rawUsername, user);
                            return false;
                        }
                        if (!validSnowflake) return false;

                        discordUserId = userId;
                        discordUsername = rawUsername;
                        discordDiscriminator = user.has("discriminator") ? user.get("discriminator").getAsString() : "0";
                        discordGlobalName = user.has("global_name") && !user.get("global_name").isJsonNull()
                                ? user.get("global_name").getAsString() : null;
                        discordAvatar = user.has("avatar") && !user.get("avatar").isJsonNull()
                                ? user.get("avatar").getAsString() : null;
                        arrpcFallbackActive = false;
                        linked = true;

                        linkDiscordToIRC(ircNick);
                        return true;
                    }
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private void sendPacket(int opcode, JsonObject data) throws IOException {
        byte[] jsonBytes = GSON.toJson(data).getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(8 + jsonBytes.length);
        buffer.order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(opcode);
        buffer.putInt(jsonBytes.length);
        buffer.put(jsonBytes);
        buffer.flip();

        if (IS_WINDOWS) {
            pipe.write(buffer.array());
            return;
        }
        OutputStream out = activeOutputStream;
        if (out != null) {
            out.write(buffer.array());
            out.flush();
            return;
        }
        if (unixSocket != null) {
            while (buffer.hasRemaining()) unixSocket.write(buffer);
            return;
        }
        throw new IOException("No Discord IPC connection available");
    }

    private JsonObject readPacket() throws IOException {
        ByteBuffer headerBuf = ByteBuffer.allocate(8);
        headerBuf.order(ByteOrder.LITTLE_ENDIAN);

        if (IS_WINDOWS) {
            byte[] header = new byte[8];
            pipe.readFully(header);
            headerBuf.put(header);
            headerBuf.flip();
        } else {
            byte[] header = readFully(8);
            headerBuf.put(header);
            headerBuf.flip();
        }

        int opcode = headerBuf.getInt();
        int length = headerBuf.getInt();

        byte[] dataBytes;
        if (IS_WINDOWS) {
            dataBytes = new byte[length];
            pipe.readFully(dataBytes);
        } else {
            dataBytes = readFully(length);
        }

        String jsonString = new String(dataBytes, 0, length, StandardCharsets.UTF_8);
        JsonElement parsed = JsonParser.parseString(jsonString);
        if (parsed == null || !parsed.isJsonObject()) return null;
        return parsed.getAsJsonObject();
    }

    private byte[] readFully(int length) throws IOException {
        byte[] buffer = new byte[length];
        int read = 0;
        InputStream in = activeInputStream;
        if (in != null) {
            while (read < length) {
                int r = in.read(buffer, read, length - read);
                if (r == -1) throw new IOException("Connection closed");
                read += r;
            }
            return buffer;
        }
        if (unixSocket != null) {
            ByteBuffer dataBuf = ByteBuffer.allocate(length);
            while (dataBuf.hasRemaining()) {
                if (unixSocket.read(dataBuf) == -1) throw new IOException("Connection closed");
            }
            return dataBuf.array();
        }
        throw new IOException("No Discord IPC input available");
    }

    private boolean dataContainsArrpcHint(JsonObject data) {
        if (data == null) return false;
        try {
            if (data.has("config")) {
                return data.get("config").toString().toLowerCase().contains("arrpc");
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean isLikelyDiscordSnowflake(String id) {
        if (id == null) return false;
        int len = id.length();
        if (len < 17 || len > 20) return false;
        for (int i = 0; i < len; i++) {
            char c = id.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private void closeActiveConnection() {
        try { if (activeInputStream != null) activeInputStream.close(); } catch (Exception ignored) {}
        try { if (activeOutputStream != null) activeOutputStream.close(); } catch (Exception ignored) {}
        try { if (tcpInputStream != null) tcpInputStream.close(); } catch (Exception ignored) {}
        try { if (tcpOutputStream != null) tcpOutputStream.close(); } catch (Exception ignored) {}
        try { if (tcpSocketConnection != null) tcpSocketConnection.close(); } catch (Exception ignored) {}
        try { if (unixSocket != null) unixSocket.close(); } catch (Exception ignored) {}
        try { if (pipe != null) pipe.close(); } catch (Exception ignored) {}
        try { if (socatBridge != null) socatBridge.destroy(); } catch (Exception ignored) {}
        activeInputStream = null;
        activeOutputStream = null;
        tcpInputStream = null;
        tcpOutputStream = null;
        tcpSocketConnection = null;
        unixSocket = null;
        pipe = null;
        socatBridge = null;
    }

    private void resetArrpcCandidate() {
        arrpcFallbackUserId = null;
        arrpcFallbackUsername = null;
        arrpcFallbackDiscriminator = null;
        arrpcFallbackGlobalName = null;
        arrpcFallbackAvatar = null;
    }

    private void rememberArrpcFallback(String userId, String username, JsonObject user) {
        arrpcFallbackUserId = userId;
        arrpcFallbackUsername = username;
        arrpcFallbackDiscriminator = user.has("discriminator") ? user.get("discriminator").getAsString() : "0";
        arrpcFallbackGlobalName = user.has("global_name") && !user.get("global_name").isJsonNull()
                ? user.get("global_name").getAsString() : null;
        arrpcFallbackAvatar = user.has("avatar") && !user.get("avatar").isJsonNull()
                ? user.get("avatar").getAsString() : null;
    }

    private void linkDiscordToIRC(final String ircNick) {
        if (discordUserId == null) {
            connecting = false;
            return;
        }
        String displayName = discordGlobalName != null ? discordGlobalName : discordUsername;

        SecureApiClient.linkDiscord(ircNick, discordUserId, displayName, discordAvatar)
                .thenAccept(result -> {
                    if (result.isSuccess() && result.getOk()) {
                        linked = true;
                    }
                    connecting = false;
                })
                .exceptionally(throwable -> {
                    connecting = false;
                    return null;
                });
    }

    public boolean isLinked() { return linked; }
    public String getDiscordUserId() { return discordUserId; }
    public String getDiscordUsername() { return discordUsername; }
    public String getDiscordGlobalName() { return discordGlobalName; }

    public String getDiscordDisplayName() {
        if (discordGlobalName != null && !discordGlobalName.isEmpty()) return discordGlobalName;
        return discordUsername;
    }

    public void shutdown() {
        closeActiveConnection();
        discordUserId = null;
        discordUsername = null;
        discordDiscriminator = null;
        discordGlobalName = null;
        discordAvatar = null;
        arrpcFallbackActive = false;
        resetArrpcCandidate();
        linked = false;
        connecting = false;
    }
}
