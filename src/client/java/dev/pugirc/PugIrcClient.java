package dev.pugirc;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.network.chat.Component;

import java.util.List;

public class PugIrcClient implements ClientModInitializer {

    private IrcRelay relay;

    @Override
    public void onInitializeClient() {
        relay = new IrcRelay();
        relay.enable();

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player != null) {
                relay.onTick();
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {

            // /irc - toggle irc mode, /irc <message> - send message
            dispatcher.register(ClientCommandManager.literal("irc")
                    .executes(context -> {
                        relay.toggleIrcMode();
                        return 1;
                    })
                    .then(ClientCommandManager.argument("message", StringArgumentType.greedyString())
                            .executes(context -> {
                                String message = StringArgumentType.getString(context, "message");
                                relay.sendMessage(message);
                                return 1;
                            })
                    )
            );

            // /irctoggle <setting> - toggle IRC settings
            dispatcher.register(ClientCommandManager.literal("irctoggle")
                    .executes(context -> {
                        context.getSource().sendFeedback(Component.literal(
                                "\u00a75IRC\u00a77 >> \u00a7eAvailable toggles: announce, dm, mentions"));
                        return 1;
                    })
                    .then(ClientCommandManager.literal("announce")
                            .executes(context -> {
                                boolean newVal = !relay.isAnnounceJoin();
                                relay.setAnnounceJoin(newVal);
                                context.getSource().sendFeedback(Component.literal(
                                        "\u00a75IRC\u00a77 >> Join/leave announcements: " +
                                        (newVal ? "\u00a7aEnabled" : "\u00a7cDisabled")));
                                return 1;
                            })
                    )
                    .then(ClientCommandManager.literal("dm")
                            .executes(context -> {
                                boolean newVal = !relay.isDmNotificationsEnabled();
                                relay.setDmNotifications(newVal);
                                context.getSource().sendFeedback(Component.literal(
                                        "\u00a75IRC\u00a77 >> DM notifications: " +
                                        (newVal ? "\u00a7aEnabled" : "\u00a7cDisabled")));
                                return 1;
                            })
                    )
                    .then(ClientCommandManager.literal("mentions")
                            .executes(context -> {
                                boolean newVal = !relay.isMentionDingEnabled();
                                relay.setMentionDing(newVal);
                                context.getSource().sendFeedback(Component.literal(
                                        "\u00a75IRC\u00a77 >> Mention ding: " +
                                        (newVal ? "\u00a7aEnabled" : "\u00a7cDisabled")));
                                return 1;
                            })
                    )
            );

            // /ircusers - list online users
            dispatcher.register(ClientCommandManager.literal("ircusers")
                    .executes(context -> {
                        List<String> users = relay.getOnlineUsers();
                        if (users.isEmpty()) {
                            context.getSource().sendFeedback(Component.literal(
                                    "\u00a75IRC\u00a77 >> No other users online"));
                        } else {
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < users.size(); i++) {
                                if (i > 0) sb.append("\u00a77, ");
                                String u = users.get(i);
                                sb.append("\u00a7f").append(u);
                            }
                            context.getSource().sendFeedback(Component.literal(
                                    "\u00a75IRC\u00a77 >> Online (\u00a7a" + users.size() + "\u00a77): " + sb));
                        }
                        return 1;
                    })
            );

            // /ircdm <user> <message> - send a DM
            dispatcher.register(ClientCommandManager.literal("ircdm")
                    .then(ClientCommandManager.argument("user", StringArgumentType.word())
                            .then(ClientCommandManager.argument("message", StringArgumentType.greedyString())
                                    .executes(context -> {
                                        String user = StringArgumentType.getString(context, "user");
                                        String message = StringArgumentType.getString(context, "message");
                                        relay.sendDm(user, message);
                                        context.getSource().sendFeedback(Component.literal(
                                                "\u00a75IRC\u00a77 >> \u00a7dDM to " + user + "\u00a77: \u00a7f" + message));
                                        return 1;
                                    })
                            )
                    )
            );

            // /ircstatus - show connection status
            dispatcher.register(ClientCommandManager.literal("ircstatus")
                    .executes(context -> {
                        String ircStatus = relay.isEnabled() ? "\u00a7aEnabled" : "\u00a7cDisabled";
                        String modeStatus = relay.isIrcMode() ? "\u00a7aOn" : "\u00a77Off";
                        context.getSource().sendFeedback(Component.literal(
                                "\u00a75IRC\u00a77 >> IRC: " + ircStatus +
                                " \u00a77| Mode: " + modeStatus));
                        return 1;
                    })
            );

            // /ircblock <user> - block a player from IRC
            dispatcher.register(ClientCommandManager.literal("ircblock")
                    .executes(context -> {
                        List<String> blocked = relay.getBlockedUsers();
                        if (blocked.isEmpty()) {
                            context.getSource().sendFeedback(Component.literal(
                                    "\u00a75IRC\u00a77 >> \u00a7eNo blocked users. Usage: /ircblock <username>"));
                        } else {
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < blocked.size(); i++) {
                                if (i > 0) sb.append("\u00a77, ");
                                sb.append("\u00a7c").append(blocked.get(i));
                            }
                            context.getSource().sendFeedback(Component.literal(
                                    "\u00a75IRC\u00a77 >> Blocked (\u00a7c" + blocked.size() + "\u00a77): " + sb));
                        }
                        return 1;
                    })
                    .then(ClientCommandManager.argument("user", StringArgumentType.word())
                            .executes(context -> {
                                String user = StringArgumentType.getString(context, "user");
                                relay.blockUser(user);
                                return 1;
                            })
                    )
            );

            // /ircunblock <user> - unblock a player from IRC
            dispatcher.register(ClientCommandManager.literal("ircunblock")
                    .then(ClientCommandManager.argument("user", StringArgumentType.word())
                            .executes(context -> {
                                String user = StringArgumentType.getString(context, "user");
                                relay.unblockUser(user);
                                return 1;
                            })
                    )
            );

        });
    }
}
