package dev.pugirc;

import dev.pugirc.discord.DiscordIRCBridge;
import dev.pugirc.network.SecureApiClient;
import dev.pugirc.network.SecureApiClient.ApiResponse;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;

public class IrcRelay {

    private static final Path LAST_TS_FILE = Paths.get("config", "pugirc", "irc_lastts.txt");
    private static final Path BLOCKED_USERS_FILE = Paths.get("config", "pugirc", "irc_blocked.txt");
    private static final int MAX_PENDING_MESSAGES = 100;
    private static final long PENDING_STALE_MS = 60_000L;
    private static final int POLL_DELAY_TICKS = 10;
    private static final int USER_POLL_DELAY_TICKS = 100;
    private static final int DM_POLL_DELAY_TICKS = 20;
    private static final int KEEPALIVE_DELAY_TICKS = 600;
    private static final int MAX_HISTORY = 200;
    private static final int NAME_COLORS_REFRESH_TICKS = 200;
    private static final int IRC_SETTINGS_REFRESH_TICKS = 200;

    private static IrcRelay instance;

    private final Minecraft mc = Minecraft.getInstance();
    private final List<PendingMessage> pendingSentMessages = Collections.synchronizedList(new ArrayList<>());
    private final AtomicBoolean pollInFlight = new AtomicBoolean(false);
    private final AtomicBoolean userPollInFlight = new AtomicBoolean(false);
    private final AtomicBoolean dmPollInFlight = new AtomicBoolean(false);

    private final List<HistoryMessage> messageHistory = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, List<HistoryMessage>> dmHistory = Collections.synchronizedMap(new HashMap<>());
    private final Map<String, Set<String>> dmSeenKeys = Collections.synchronizedMap(new HashMap<>());

    private long lastTimestamp = System.currentTimeMillis();
    private long lastDmTimestamp = System.currentTimeMillis();
    private boolean ircMode = false;
    private boolean enabled = false;
    private int ticksSincePoll = 0;
    private int ticksSinceUserPoll = 0;
    private int ticksSinceDmPoll = 0;
    private int ticksSinceKeepalive = 0;
    private int ticksSinceNameColors = NAME_COLORS_REFRESH_TICKS;
    private int ticksSinceIrcSettings = IRC_SETTINGS_REFRESH_TICKS;

    private volatile String defaultNameColor = "\u00a7b";
    private final Map<String, String> nameColorOverrides = new ConcurrentHashMap<>();

    private final List<String> onlineUsers = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, String> displayNameMap = new ConcurrentHashMap<>();
    private final Map<String, IrcUserSettings> ircUserSettings = new ConcurrentHashMap<>();

    private volatile boolean firstUserPoll = true;
    private final Map<String, Long> userLastSeenTime = new ConcurrentHashMap<>();
    private static final long LEAVE_GRACE_MS = 30_000;

    private boolean announceJoin = true;
    private boolean enableDmNotifications = true;
    private boolean enableMentionDing = true;

    private final Set<String> blockedUsers = Collections.synchronizedSet(new HashSet<>());

    public IrcRelay() {
        instance = this;
    }

    public static IrcRelay getInstance() {
        return instance;
    }

    public void enable() {
        enabled = true;
        lastTimestamp = loadLastTimestamp();
        loadBlockedUsers();
        ticksSincePoll = 0;
        pollInFlight.set(false);
        firstUserPoll = true;
        userLastSeenTime.clear();
        initDiscordBridge();
        sendClientMessage("\u00a75IRC\u00a77 >> IRC relay ready");
    }

    public void disable() {
        logoutFromIrc();
        enabled = false;
        ircMode = false;
        pendingSentMessages.clear();
        pollInFlight.set(false);
        messageHistory.clear();
        dmHistory.clear();
        dmSeenKeys.clear();
        seenPollMessageKeys.clear();
        recentContentKeys.clear();
        firstUserPoll = true;
        userLastSeenTime.clear();
        displayNameMap.clear();
        ircUserSettings.clear();
        DiscordIRCBridge.getInstance().shutdown();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isIrcMode() {
        return ircMode;
    }

    private void logoutFromIrc() {
        String myUsername = getPlayerName();
        if (myUsername != null && !myUsername.isEmpty()) {
            SecureApiClient.ircLogout(myUsername);
        }
    }

    public void onTick() {
        if (!enabled) return;

        boolean maintainConnection = shouldMaintainConnection();
        if (maintainConnection) initDiscordBridge();

        if (!maintainConnection) {
            ticksSincePoll = ticksSinceUserPoll = ticksSinceDmPoll = ticksSinceKeepalive = ticksSinceNameColors = 0;
            return;
        }

        ticksSincePoll++;
        if (ticksSincePoll >= POLL_DELAY_TICKS) {
            ticksSincePoll = 0;
            pollIrc();
        }

        ticksSinceUserPoll++;
        if (ticksSinceUserPoll >= USER_POLL_DELAY_TICKS) {
            ticksSinceUserPoll = 0;
            pollUsers();
        }

        ticksSinceDmPoll++;
        if (ticksSinceDmPoll >= DM_POLL_DELAY_TICKS) {
            ticksSinceDmPoll = 0;
            pollDms();
        }

        ticksSinceKeepalive++;
        if (ticksSinceKeepalive >= KEEPALIVE_DELAY_TICKS) {
            ticksSinceKeepalive = 0;
            sendKeepalive();
        }

        ticksSinceNameColors++;
        if (ticksSinceNameColors >= NAME_COLORS_REFRESH_TICKS) {
            ticksSinceNameColors = 0;
            refreshNameColors();
        }

        ticksSinceIrcSettings++;
        if (ticksSinceIrcSettings >= IRC_SETTINGS_REFRESH_TICKS) {
            ticksSinceIrcSettings = 0;
            refreshIrcSettings();
        }
    }

    private boolean shouldMaintainConnection() {
        return ircMode || DiscordIRCBridge.getInstance().isLinked();
    }

    private void initDiscordBridge() {
        String nick = getPlayerName();
        if (nick != null) DiscordIRCBridge.getInstance().init(nick);
    }

    public void toggleIrcMode() {
        ircMode = !ircMode;
        sendClientMessage("\u00a75IRC\u00a77 >> \u00a7rIRC-Mode " + (ircMode ? "\u00a7aEnabled" : "\u00a7cDisabled"));
    }

    public void sendMessage(String message) {
        IrcUserSettings mySettings = getSettings(getPlayerName());
        if (mySettings != null && mySettings.banned) {
            sendClientMessage("\u00a75IRC\u00a77 >> \u00a7cYou are banned from IRC.");
            return;
        }
        if (mySettings != null && mySettings.mutedUntil > System.currentTimeMillis()) {
            long remainingMs = mySettings.mutedUntil - System.currentTimeMillis();
            long remainingMin = (remainingMs + 59999) / 60000;
            sendClientMessage("\u00a75IRC\u00a77 >> \u00a7cYou are muted for " + remainingMin + " minute(s).");
            return;
        }
        if (message == null || message.isEmpty()) {
            sendClientMessage("\u00a75IRC\u00a77 >> \u00a7cMessage cannot be empty");
            return;
        }
        sendIrcMessage(message, getPlayerName());
    }

    public boolean handleOutgoingChat(String message) {
        if (!ircMode || message.startsWith("/")) return false;
        IrcUserSettings mySettings = getSettings(getPlayerName());
        if (mySettings != null && mySettings.mutedUntil > System.currentTimeMillis()) {
            long remainingMs = mySettings.mutedUntil - System.currentTimeMillis();
            long remainingMin = (remainingMs + 59999) / 60000;
            sendClientMessage("\u00a75IRC\u00a77 >> \u00a7cYou are muted for " + remainingMin + " minute(s).");
            return true;
        }
        sendIrcMessage(message, getPlayerName());
        return true;
    }

    private void sendIrcMessage(String message, String user) {
        if (message == null || message.isEmpty()) return;

        addPendingMessage(message);

        String displayUser = user;
        DiscordIRCBridge bridge = DiscordIRCBridge.getInstance();
        if (bridge != null && bridge.isLinked()) {
            String discordName = bridge.getDiscordDisplayName();
            if (discordName != null && !discordName.isEmpty()) displayUser = discordName;
        }
        displayUser = resolveDisplayAlias(user, displayUser);
        String nameColor = getNameColor(user, true);

        sendClientMessage("\u00a75IRC\u00a77 >> " + nameColor + displayUser + "\u00a77: \u00a7f" + message);

        long now = System.currentTimeMillis();
        storeInHistory(displayUser, message, now, true);

        SecureApiClient.ircSend(user, message, getLocalOffsetMinutes())
                .thenAccept(result -> {
                    if (!result.isSuccess() || !result.getOk()) {
                        removePendingMessage(message);
                        sendClientMessage("\u00a75IRC\u00a77 >> \u00a7cError: " + result.getErrorMessage());
                    }
                }).exceptionally(throwable -> {
                    removePendingMessage(message);
                    sendClientMessage("\u00a75IRC\u00a77 >> \u00a7cSend failed: " + throwable.getMessage());
                    return null;
                });
    }

    // --- Polling ---

    private void pollIrc() {
        if (!pollInFlight.compareAndSet(false, true)) return;
        purgeStalePending();

        SecureApiClient.ircPoll(lastTimestamp)
                .thenAccept(this::handlePollResponse)
                .exceptionally(throwable -> null)
                .whenComplete((ignored, error) -> pollInFlight.set(false));
    }

    private final java.util.LinkedHashSet<String> seenPollMessageKeys = new java.util.LinkedHashSet<>() {
        @Override
        public boolean add(String e) {
            boolean added = super.add(e);
            while (size() > 200) {
                var it = iterator();
                it.next();
                it.remove();
            }
            return added;
        }
    };

    private static final long DEDUP_WINDOW_MS = 5_000L;
    private final java.util.LinkedHashMap<String, Long> recentContentKeys =
            new java.util.LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Long> eldest) {
                    return size() > 200;
                }
            };

    private void handlePollResponse(ApiResponse result) {
        if (!result.isSuccess()) return;

        JsonObject json = result.getJsonObject();
        if (json != null && json.has("now") && json.get("now").isJsonPrimitive()) {
            updateTimestamp(json.get("now").getAsLong());
        }

        JsonArray lines = json != null && json.has("lines") && json.get("lines").isJsonArray()
                ? json.getAsJsonArray("lines") : null;
        if (lines == null) return;

        for (JsonElement element : lines) {
            if (!element.isJsonObject()) continue;
            JsonObject line = element.getAsJsonObject();

            String text = line.has("text") ? line.get("text").getAsString() : "";
            String from = line.has("from") ? line.get("from").getAsString() : "Unknown";
            String displayFrom = line.has("displayFrom") && !line.get("displayFrom").isJsonNull()
                    ? line.get("displayFrom").getAsString() : null;

            if (displayFrom != null && !from.startsWith("[Discord]")) {
                displayNameMap.put(from.toLowerCase(), displayFrom);
            }
            long ts = line.has("ts") && line.get("ts").isJsonPrimitive() ? line.get("ts").getAsLong() : 0L;

            if (ts > 0) updateTimestamp(ts);

            String dedupKey = from + ":" + ts + ":" + text;
            if (!seenPollMessageKeys.add(dedupKey)) continue;

            String contentKey = from + ":" + text;
            Long prevTs = recentContentKeys.get(contentKey);
            if (prevTs != null && Math.abs(ts - prevTs) < DEDUP_WINDOW_MS) continue;
            recentContentKeys.put(contentKey, ts);

            final String safeText = text;
            final String sender = from;
            final String displaySender = displayFrom != null ? displayFrom : from;
            final long timestamp = ts;

            Minecraft.getInstance().execute(() -> {
                if (mc.player == null) return;

                boolean isMe = sender.equalsIgnoreCase(mc.player.getName().getString());
                boolean skipEcho = isMe && removePendingMessage(safeText);
                if (skipEcho) return;

                // Skip messages from blocked users
                if (!isMe && isBlocked(sender)) return;

                boolean shouldDing = false;

                if (sender.startsWith("[Discord] ")) {
                    String discordPart = sender.substring(10);
                    int arrowIdx = discordPart.indexOf(" -> ");
                    String name = arrowIdx >= 0 ? discordPart.substring(0, arrowIdx) : discordPart;
                    String reply = arrowIdx >= 0 ? discordPart.substring(arrowIdx + 4) : null;
                    String msg = "\u00a75IRC\u00a77 >> \u00a77[\u00a79Discord\u00a77] " + getNameColor(name, false) + name;
                    if (reply != null) msg += " \u00a77-> " + getNameColor(reply, false) + reply;
                    sendClientMessage(msg + "\u00a77: \u00a7f" + safeText);

                    if (reply != null && isMentioningMe(reply)) shouldDing = true;
                } else {
                    sendClientMessage("\u00a75IRC\u00a77 >> " + getNameColor(sender, isMe) +
                            resolveDisplayAlias(sender, displaySender) + "\u00a77: \u00a7f" + safeText);
                }

                if (!isMe && !shouldDing && isMentioningMe(safeText)) shouldDing = true;

                if (shouldDing && enableMentionDing) {
                    mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.NOTE_BLOCK_PLING.value(), 1.8f, 0.8f));
                }

                storeInHistory(displaySender, safeText, timestamp, isMe);
            });
        }
    }

    private void storeInHistory(String sender, String text, long timestamp, boolean isMe) {
        synchronized (messageHistory) {
            if (messageHistory.size() >= MAX_HISTORY) messageHistory.remove(0);
            messageHistory.add(new HistoryMessage(sender, text, timestamp, isMe));
        }
    }

    private boolean storeDmInHistory(String otherUser, String sender, String text, long timestamp, boolean isMe) {
        String convKey = otherUser.toLowerCase();
        String dedupKey = sender.toLowerCase() + ":" + timestamp;

        synchronized (dmSeenKeys) {
            Set<String> seen = dmSeenKeys.computeIfAbsent(convKey, k -> new HashSet<>());
            if (!seen.add(dedupKey)) return false;
        }

        synchronized (dmHistory) {
            List<HistoryMessage> conv = dmHistory.computeIfAbsent(convKey,
                    k -> Collections.synchronizedList(new ArrayList<>()));
            if (conv.size() >= 200) conv.remove(0);
            conv.add(new HistoryMessage(sender, text, timestamp, isMe));
        }
        return true;
    }

    // --- Users ---

    private void pollUsers() {
        if (!userPollInFlight.compareAndSet(false, true)) return;

        SecureApiClient.ircUsers()
                .thenAccept(this::handleUsersResponse)
                .exceptionally(throwable -> null)
                .whenComplete((ignored, error) -> userPollInFlight.set(false));
    }

    private void handleUsersResponse(ApiResponse result) {
        if (!result.isSuccess()) return;
        JsonObject json = result.getJsonObject();
        if (json == null) return;

        JsonArray users = json.has("users") && json.get("users").isJsonArray()
                ? json.getAsJsonArray("users") : null;
        if (users == null) return;

        String myUsername = getPlayerName();

        if (json.has("displayNames") && json.get("displayNames").isJsonObject()) {
            JsonObject displayNames = json.getAsJsonObject("displayNames");
            for (Map.Entry<String, JsonElement> entry : displayNames.entrySet()) {
                if (entry.getValue().isJsonPrimitive()) {
                    displayNameMap.put(entry.getKey().toLowerCase(), entry.getValue().getAsString());
                }
            }
        }

        synchronized (onlineUsers) {
            Set<String> currentUsers = new HashSet<>(onlineUsers);
            onlineUsers.clear();

            for (JsonElement element : users) {
                if (element.isJsonPrimitive()) {
                    String username = element.getAsString();
                    if (myUsername == null || !username.equalsIgnoreCase(myUsername)) {
                        onlineUsers.add(username);
                    }
                }
            }

            long now = System.currentTimeMillis();

            if (announceJoin) {
                if (firstUserPoll) {
                    firstUserPoll = false;
                } else {
                    announceJoinsAndLeaves(new ArrayList<>(currentUsers), new ArrayList<>(onlineUsers), now);
                }
            }

            for (String user : onlineUsers) {
                userLastSeenTime.put(user, now);
            }
        }
    }

    private void announceJoinsAndLeaves(List<String> previousUsers, List<String> currentUsers, long now) {
        String myUsername = getPlayerName();

        for (String user : currentUsers) {
            if (!previousUsers.contains(user) && (myUsername == null || !user.equalsIgnoreCase(myUsername))) {
                Long lastSeen = userLastSeenTime.get(user);
                if (lastSeen != null && (now - lastSeen) < LEAVE_GRACE_MS) continue;
                sendClientMessage("\u00a75IRC\u00a77 >> " + user + " \u00a7ajoined");
            }
        }

        for (String user : previousUsers) {
            if (!currentUsers.contains(user) && (myUsername == null || !user.equalsIgnoreCase(myUsername))) {
                Long lastSeen = userLastSeenTime.get(user);
                if (lastSeen != null && (now - lastSeen) < LEAVE_GRACE_MS) continue;
                sendClientMessage("\u00a75IRC\u00a77 >> \u00a7f" + user + " \u00a7cleft");
                userLastSeenTime.remove(user);
            }
        }
    }

    public List<String> getOnlineUsers() {
        synchronized (onlineUsers) {
            return new ArrayList<>(onlineUsers);
        }
    }

    public List<HistoryMessage> getMessageHistory() {
        synchronized (messageHistory) {
            return new ArrayList<>(messageHistory);
        }
    }

    public List<HistoryMessage> getDmHistory(String otherUser) {
        String convKey = otherUser.toLowerCase();
        synchronized (dmHistory) {
            List<HistoryMessage> conv = dmHistory.get(convKey);
            if (conv == null || conv.isEmpty()) return new ArrayList<>();
            List<HistoryMessage> snapshot = new ArrayList<>(conv);
            snapshot.sort((a, b) -> Long.compare(a.timestamp, b.timestamp));
            return snapshot;
        }
    }

    public void loadConversation(String withUser, java.util.function.Consumer<List<HistoryMessage>> callback) {
        if (withUser == null || withUser.isEmpty()) return;
        SecureApiClient.ircConversation(withUser)
                .thenAccept(result -> {
                    JsonObject json = result.getJsonObject();
                    if (!result.isSuccess() || json == null) {
                        Minecraft.getInstance().execute(() -> callback.accept(getDmHistory(withUser)));
                        return;
                    }
                    JsonArray messages = json.has("messages") && json.get("messages").isJsonArray()
                            ? json.getAsJsonArray("messages") : null;
                    if (messages == null) {
                        Minecraft.getInstance().execute(() -> callback.accept(getDmHistory(withUser)));
                        return;
                    }
                    String myName = getPlayerName();
                    Set<String> seenInMerge = new HashSet<>();
                    List<HistoryMessage> merged = new ArrayList<>();
                    for (JsonElement element : messages) {
                        if (!element.isJsonObject()) continue;
                        JsonObject msg = element.getAsJsonObject();
                        String from = msg.has("from") ? msg.get("from").getAsString() : "Unknown";
                        String to = msg.has("to") ? msg.get("to").getAsString() : "";
                        boolean involvesMe = from.equalsIgnoreCase(myName) || to.equalsIgnoreCase(myName);
                        if (!involvesMe) continue;
                        String text = "";
                        if (msg.has("text")) text = msg.get("text").getAsString();
                        else if (msg.has("message")) text = msg.get("message").getAsString();
                        long ts = msg.has("ts") && msg.get("ts").isJsonPrimitive() ? msg.get("ts").getAsLong() : System.currentTimeMillis();
                        String dedupKey = from.toLowerCase() + ":" + ts;
                        if (seenInMerge.add(dedupKey)) {
                            String displayFrom = getDisplayName(from);
                            boolean isMe = from.equalsIgnoreCase(myName);
                            merged.add(new HistoryMessage(displayFrom, text, ts, isMe));
                            String otherUser = isMe ? to : from;
                            storeDmInHistory(otherUser, displayFrom, text, ts, isMe);
                        }
                    }
                    List<HistoryMessage> localBuffer = getDmHistory(withUser);
                    for (HistoryMessage local : localBuffer) {
                        String dedupKey = local.sender.toLowerCase() + ":" + local.timestamp;
                        if (seenInMerge.add(dedupKey)) merged.add(local);
                    }
                    merged.sort((a, b) -> Long.compare(a.timestamp, b.timestamp));
                    Minecraft.getInstance().execute(() -> callback.accept(merged));
                })
                .exceptionally(throwable -> {
                    Minecraft.getInstance().execute(() -> callback.accept(getDmHistory(withUser)));
                    return null;
                });
    }

    public String getNameColorFor(String username, boolean isMe) {
        return getNameColor(username, isMe);
    }

    public String getMyName() {
        return getPlayerName();
    }

    // --- DMs ---

    public void sendDm(String toUser, String message) {
        if (message == null || message.isEmpty() || toUser == null || toUser.isEmpty()) return;

        String myUsername = getPlayerName();
        String myDisplayName = getDisplayName(myUsername);
        long now = System.currentTimeMillis();

        storeDmInHistory(toUser, myDisplayName, message, now, true);

        SecureApiClient.ircDmSend(myUsername, toUser, message)
                .thenAccept(result -> {
                    if (!result.isSuccess() || !result.getOk()) {
                        sendClientMessage("\u00a75IRC\u00a77 >> \u00a7cDM failed: " + result.getErrorMessage());
                    }
                }).exceptionally(throwable -> {
                    sendClientMessage("\u00a75IRC\u00a77 >> \u00a7cDM send failed: " + throwable.getMessage());
                    return null;
                });
    }

    private void pollDms() {
        if (!dmPollInFlight.compareAndSet(false, true)) return;

        String myUsername = getPlayerName();
        SecureApiClient.ircDmPoll(myUsername, lastDmTimestamp)
                .thenAccept(this::handleDmPollResponse)
                .exceptionally(throwable -> null)
                .whenComplete((ignored, error) -> dmPollInFlight.set(false));
    }

    private void handleDmPollResponse(ApiResponse result) {
        if (!result.isSuccess()) return;
        JsonObject json = result.getJsonObject();
        if (json != null && json.has("now") && json.get("now").isJsonPrimitive()) {
            long serverNow = json.get("now").getAsLong();
            if (serverNow > lastDmTimestamp) lastDmTimestamp = serverNow;
        }

        JsonArray dms = json != null && json.has("dms") && json.get("dms").isJsonArray()
                ? json.getAsJsonArray("dms") : null;
        if (dms == null) return;

        for (JsonElement element : dms) {
            if (!element.isJsonObject()) continue;
            JsonObject dm = element.getAsJsonObject();

            String from = dm.has("from") ? dm.get("from").getAsString() : "Unknown";
            String message = dm.has("message") ? dm.get("message").getAsString()
                    : dm.has("text") ? dm.get("text").getAsString() : "";
            long ts = dm.has("ts") && dm.get("ts").isJsonPrimitive() ? dm.get("ts").getAsLong() : System.currentTimeMillis();
            if (ts > lastDmTimestamp) lastDmTimestamp = ts;

            final String sender = from;
            final String content = message;
            final long timestamp = ts;

            Minecraft.getInstance().execute(() -> {
                if (mc.player == null) return;
                String myName = mc.player.getName().getString();
                boolean isMe = sender.equalsIgnoreCase(myName);
                if (isMe) return;

                // Skip DMs from blocked users
                if (isBlocked(sender)) return;

                String displaySender = getDisplayName(sender);
                boolean isNew = storeDmInHistory(sender, displaySender, content, timestamp, false);
                if (!isNew) return;

                if (enableDmNotifications) {
                    sendClientMessage("\u00a75IRC\u00a77 >> \u00a7dDM from " + displaySender + "\u00a77: \u00a7f" + content);
                    mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 1.0f));
                }
            });
        }
    }

    // --- Keepalive & refresh ---

    private void sendKeepalive() {
        String myUsername = getPlayerName();
        if (myUsername == null) return;
        SecureApiClient.ircSend(myUsername, "", getLocalOffsetMinutes())
                .exceptionally(throwable -> null);
    }

    private void refreshNameColors() {
        SecureApiClient.fetchNameColors()
                .thenAccept(result -> {
                    if (!result.isSuccess()) return;
                    JsonObject json = result.getJsonObject();
                    if (json == null) return;
                    if (json.has("defaultColor") && json.get("defaultColor").isJsonPrimitive()) {
                        defaultNameColor = json.get("defaultColor").getAsString();
                    }
                    if (json.has("players") && json.get("players").isJsonObject()) {
                        nameColorOverrides.clear();
                        for (Map.Entry<String, JsonElement> entry : json.getAsJsonObject("players").entrySet()) {
                            if (entry.getValue().isJsonPrimitive()) {
                                nameColorOverrides.put(entry.getKey().toLowerCase(), entry.getValue().getAsString());
                            }
                        }
                    }
                })
                .exceptionally(throwable -> null);
    }

    private void refreshIrcSettings() {
        SecureApiClient.fetchIrcSettings()
                .thenAccept(result -> {
                    if (!result.isSuccess()) return;
                    JsonObject json = result.getJsonObject();
                    if (json == null || !json.has("settings") || !json.get("settings").isJsonObject()) return;
                    JsonObject settings = json.getAsJsonObject("settings");
                    ircUserSettings.clear();
                    for (Map.Entry<String, JsonElement> entry : settings.entrySet()) {
                        if (!entry.getValue().isJsonObject()) continue;
                        JsonObject s = entry.getValue().getAsJsonObject();
                        String alias = s.has("alias") && !s.get("alias").isJsonNull()
                                ? s.get("alias").getAsString() : null;
                        String color = s.has("color") && !s.get("color").isJsonNull()
                                ? s.get("color").getAsString() : null;
                        boolean banned = s.has("banned") && s.get("banned").getAsBoolean();
                        long mutedUntil = s.has("muted_until") && !s.get("muted_until").isJsonNull()
                                ? s.get("muted_until").getAsLong() : 0L;
                        ircUserSettings.put(entry.getKey().toLowerCase(), new IrcUserSettings(alias, color, banned, mutedUntil));
                    }
                })
                .exceptionally(throwable -> null);
    }

    // --- Settings toggles ---

    public boolean isAnnounceJoin() { return announceJoin; }
    public void setAnnounceJoin(boolean val) { announceJoin = val; }
    public boolean isDmNotificationsEnabled() { return enableDmNotifications; }
    public void setDmNotifications(boolean val) { enableDmNotifications = val; }
    public boolean isMentionDingEnabled() { return enableMentionDing; }
    public void setMentionDing(boolean val) { enableMentionDing = val; }

    // --- Block / Unblock ---

    public boolean isBlocked(String username) {
        return username != null && blockedUsers.contains(username.toLowerCase());
    }

    public void blockUser(String username) {
        if (username == null || username.isEmpty()) return;
        if (blockedUsers.add(username.toLowerCase())) {
            saveBlockedUsers();
            sendClientMessage("\u00a75IRC\u00a77 >> \u00a7c" + username + " has been blocked");
        } else {
            sendClientMessage("\u00a75IRC\u00a77 >> \u00a7e" + username + " is already blocked");
        }
    }

    public void unblockUser(String username) {
        if (username == null || username.isEmpty()) return;
        if (blockedUsers.remove(username.toLowerCase())) {
            saveBlockedUsers();
            sendClientMessage("\u00a75IRC\u00a77 >> \u00a7a" + username + " has been unblocked");
        } else {
            sendClientMessage("\u00a75IRC\u00a77 >> \u00a7e" + username + " is not blocked");
        }
    }

    public List<String> getBlockedUsers() {
        synchronized (blockedUsers) {
            return new ArrayList<>(blockedUsers);
        }
    }

    private void loadBlockedUsers() {
        blockedUsers.clear();
        try {
            if (Files.exists(BLOCKED_USERS_FILE)) {
                List<String> lines = Files.readAllLines(BLOCKED_USERS_FILE, StandardCharsets.UTF_8);
                for (String line : lines) {
                    String trimmed = line.trim().toLowerCase();
                    if (!trimmed.isEmpty()) blockedUsers.add(trimmed);
                }
            }
        } catch (Exception ignored) {}
    }

    private void saveBlockedUsers() {
        try {
            Path parent = BLOCKED_USERS_FILE.getParent();
            if (parent != null) Files.createDirectories(parent);
            List<String> sorted;
            synchronized (blockedUsers) {
                sorted = new ArrayList<>(blockedUsers);
            }
            Collections.sort(sorted);
            Files.write(BLOCKED_USERS_FILE, sorted, StandardCharsets.UTF_8);
        } catch (Exception ignored) {}
    }

    // --- Helpers ---

    private IrcUserSettings getSettings(String username) {
        return username != null ? ircUserSettings.get(username.toLowerCase()) : null;
    }

    private String getNameColor(String username, boolean isMe) {
        IrcUserSettings s = getSettings(username);
        if (s != null && s.color != null && !s.color.isEmpty()) return s.color;
        // Try reverse lookup: match by alias or display name
        if (s == null && username != null) {
            String lower = username.toLowerCase();
            for (Map.Entry<String, IrcUserSettings> entry : ircUserSettings.entrySet()) {
                IrcUserSettings us = entry.getValue();
                if (us.alias != null && us.alias.toLowerCase().equals(lower)) {
                    if (us.color != null && !us.color.isEmpty()) return us.color;
                }
            }
            // Check display name map: displayNameMap maps ign→displayName
            for (Map.Entry<String, String> entry : displayNameMap.entrySet()) {
                if (entry.getValue().toLowerCase().equals(lower)) {
                    IrcUserSettings ds = ircUserSettings.get(entry.getKey());
                    if (ds != null && ds.color != null && !ds.color.isEmpty()) return ds.color;
                }
            }
        }
        String override = nameColorOverrides.get(username != null ? username.toLowerCase() : "");
        return override != null ? override : isMe ? "\u00a7a" : defaultNameColor;
    }

    private String resolveDisplayAlias(String username, String displayName) {
        IrcUserSettings s = getSettings(username);
        if (s != null && s.alias != null && !s.alias.isEmpty()) return s.alias;
        return displayName != null ? displayName : username;
    }

    public String getDisplayName(String ign) {
        IrcUserSettings s = getSettings(ign);
        if (s != null && s.alias != null && !s.alias.isEmpty()) return s.alias;
        String display = ign != null ? displayNameMap.get(ign.toLowerCase()) : null;
        return display != null ? display : ign;
    }

    private void addPendingMessage(String text) {
        synchronized (pendingSentMessages) {
            if (pendingSentMessages.size() >= MAX_PENDING_MESSAGES) pendingSentMessages.remove(0);
            pendingSentMessages.add(new PendingMessage(text, System.currentTimeMillis()));
        }
    }

    private boolean removePendingMessage(String text) {
        synchronized (pendingSentMessages) {
            for (int i = 0; i < pendingSentMessages.size(); i++) {
                if (Objects.equals(pendingSentMessages.get(i).text, text)) {
                    pendingSentMessages.remove(i);
                    return true;
                }
            }
        }
        return false;
    }

    private void purgeStalePending() {
        long now = System.currentTimeMillis();
        synchronized (pendingSentMessages) {
            pendingSentMessages.removeIf(msg -> now - msg.created > PENDING_STALE_MS);
        }
    }

    private void updateTimestamp(long ts) {
        if (ts <= 0) return;
        if (ts > lastTimestamp) {
            lastTimestamp = ts;
            saveLastTimestamp(ts);
        }
    }

    private long loadLastTimestamp() {
        try {
            if (Files.exists(LAST_TS_FILE)) {
                String raw = Files.readString(LAST_TS_FILE, StandardCharsets.UTF_8).trim();
                if (!raw.isEmpty()) return Long.parseLong(raw);
            }
        } catch (Exception ignored) {}
        long now = System.currentTimeMillis();
        saveLastTimestamp(now);
        return now;
    }

    private void saveLastTimestamp(long ts) {
        try {
            Path parent = LAST_TS_FILE.getParent();
            if (parent != null) Files.createDirectories(parent);
            try (BufferedWriter writer = Files.newBufferedWriter(LAST_TS_FILE, StandardCharsets.UTF_8)) {
                writer.write(Long.toString(ts));
            }
        } catch (Exception ignored) {}
    }

    private int getLocalOffsetMinutes() {
        ZoneOffset offset = ZonedDateTime.now().getOffset();
        return offset.getTotalSeconds() / 60;
    }

    private void sendClientMessage(String message) {
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.displayClientMessage(Component.literal(message), false);
            }
        });
    }

    private String getPlayerName() {
        if (mc.player != null) return mc.player.getName().getString();
        if (mc.getUser() != null) return mc.getUser().getName();
        return null;
    }

    private boolean isMentioningMe(String text) {
        if (text == null || text.isEmpty()) return false;
        String lower = text.toLowerCase();

        String myName = getPlayerName();
        if (myName != null && lower.contains(myName.toLowerCase())) return true;

        IrcUserSettings mySettings = myName != null ? getSettings(myName) : null;
        if (mySettings != null && mySettings.alias != null && !mySettings.alias.isEmpty()
                && lower.contains(mySettings.alias.toLowerCase())) return true;

        DiscordIRCBridge bridge = DiscordIRCBridge.getInstance();
        if (bridge != null && bridge.isLinked()) {
            String discordName = bridge.getDiscordDisplayName();
            if (discordName != null && !discordName.isEmpty() && lower.contains(discordName.toLowerCase())) return true;
        }

        return false;
    }

    // --- Inner classes ---

    private static class PendingMessage {
        final String text;
        final long created;
        PendingMessage(String text, long created) {
            this.text = text;
            this.created = created;
        }
    }

    public static class HistoryMessage {
        public final String sender;
        public final String text;
        public final long timestamp;
        public final boolean isMe;
        public HistoryMessage(String sender, String text, long timestamp, boolean isMe) {
            this.sender = sender;
            this.text = text;
            this.timestamp = timestamp;
            this.isMe = isMe;
        }
    }

    private static class IrcUserSettings {
        final String alias;
        final String color;
        final boolean banned;
        final long mutedUntil;
        IrcUserSettings(String alias, String color, boolean banned, long mutedUntil) {
            this.alias = alias;
            this.color = color;
            this.banned = banned;
            this.mutedUntil = mutedUntil;
        }
    }
}
