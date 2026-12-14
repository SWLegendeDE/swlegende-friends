package de.swlegende.friends.service;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.util.GameProfile;
import de.swlegende.friends.config.FriendConfig;
import de.swlegende.friends.database.FriendRepository;
import de.swlegende.friends.model.FriendModels.FriendProfile;
import de.swlegende.friends.model.FriendModels.FriendRequestEntry;
import de.swlegende.friends.model.FriendModels.FriendSettings;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

public class FriendService {

    public static final MinecraftChannelIdentifier FRIENDS_CHANNEL =
            MinecraftChannelIdentifier.create("swlegende", "friends");

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
    private static final int PAGE_SIZE = 27;

    private final ProxyServer server;
    private final FriendConfig config;
    private final FriendRepository repo;
    private final ExecutorService executor;
    private final Logger logger;
    private final MiniMessage mm = MiniMessage.miniMessage();

    private final Map<UUID, Long> requestCooldowns = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> lastMessagePartner = new ConcurrentHashMap<>();

    public FriendService(
            ProxyServer server,
            FriendConfig config,
            FriendRepository repo,
            ExecutorService executor,
            Logger logger
    ) {
        this.server = server;
        this.config = config;
        this.repo = repo;
        this.executor = executor;
        this.logger = logger;
    }

    public Component prefixed(String body) {
        return mm.deserialize(config.getPrefix() + body);
    }

    public Component parse(String raw) {
        return mm.deserialize(raw);
    }

    // -------------------------------------------------------------------------
    // Join / Disconnect Handling
    // -------------------------------------------------------------------------

    public void onPlayerJoin(Player player) {
        executor.execute(() -> {
            try {
                String textures = "";
                String signature = "";
                for (GameProfile.Property prop : player.getGameProfileProperties()) {
                    if ("textures".equals(prop.getName())) {
                        textures = prop.getValue() != null ? prop.getValue() : "";
                        signature = prop.getSignature() != null ? prop.getSignature() : "";
                        break;
                    }
                }
                repo.upsertPlayer(player.getUniqueId(), player.getUsername(), System.currentTimeMillis(), textures, signature);

                List<FriendProfile> friends = repo.listFriends(player.getUniqueId());
                List<String> onlineNames = new ArrayList<>();
                for (FriendProfile f : friends) {
                    Optional<Player> onlineOpt = server.getPlayer(f.uuid());
                    if (onlineOpt.isPresent()) {
                        Player friendPlayer = onlineOpt.get();
                        onlineNames.add(friendPlayer.getUsername());
                        FriendSettings friendSettings = repo.getSettings(friendPlayer.getUniqueId());
                        if (friendSettings.allowNotify()) {
                            friendPlayer.sendMessage(prefixed(
                                    "<light_purple>" + esc(player.getUsername()) + " <gray>ist jetzt <green>online<gray>."
                            ));
                        }
                    }
                }

                // Join-Übersicht wie im Referenz-Screenshot ("Aktuell sind X und Y online")
                if (!onlineNames.isEmpty()) {
                    String joined = formatOnlineList(onlineNames);
                    player.sendMessage(prefixed("<gray>Aktuell sind " + joined + " <gray>online."));
                }

                List<FriendRequestEntry> incoming = repo.listIncomingRequests(player.getUniqueId());
                if (!incoming.isEmpty()) {
                    Component reqMsg = prefixed("<gray>Du hast <yellow><bold>" + incoming.size()
                            + "</bold> <gray>offene " + (incoming.size() == 1 ? "Freundschaftsanfrage" : "Freundschaftsanfragen") + ". ")
                            .append(parse("<light_purple>[Anzeigen]")
                                    .hoverEvent(HoverEvent.showText(parse("<light_purple>Klicke, um deine Anfragen anzuzeigen")))
                                    .clickEvent(ClickEvent.runCommand("/friend requests")));
                    player.sendMessage(reqMsg);
                }
            } catch (SQLException ex) {
                logger.warn("Fehler beim Friends-Join-Sync für {}: {}", player.getUsername(), ex.getMessage());
            }
        });
    }

    public void onPlayerDisconnect(Player player) {
        UUID uuid = player.getUniqueId();
        lastMessagePartner.remove(uuid);
        executor.execute(() -> {
            try {
                repo.updateLastSeen(uuid, System.currentTimeMillis());
                List<FriendProfile> friends = repo.listFriends(uuid);
                for (FriendProfile f : friends) {
                    server.getPlayer(f.uuid()).ifPresent(friendPlayer -> {
                        try {
                            FriendSettings fs = repo.getSettings(friendPlayer.getUniqueId());
                            if (fs.allowNotify()) {
                                friendPlayer.sendMessage(prefixed(
                                        "<light_purple>" + esc(player.getUsername()) + " <gray>ist jetzt <red>offline<gray>."
                                ));
                            }
                        } catch (SQLException ignored) {
                        }
                    });
                }
            } catch (SQLException ex) {
                logger.debug("Fehler beim Friends-Disconnect-Sync: {}", ex.getMessage());
            }
        });
    }

    // -------------------------------------------------------------------------
    // Core Friend Actions
    // -------------------------------------------------------------------------

    public void sendFriendRequestAsync(Player sender, String targetInput) {
        if (targetInput == null || targetInput.isBlank()) {
            sender.sendMessage(prefixed("<gray>Nutze: <light_purple>/friend add <Spieler>"));
            return;
        }
        executor.execute(() -> {
            try {
                Optional<FriendProfile> targetOpt = resolvePlayer(targetInput);
                if (targetOpt.isEmpty()) {
                    sender.sendMessage(prefixed("<red>Der Spieler <yellow>" + esc(targetInput) + " <red>wurde nicht gefunden."));
                    return;
                }
                FriendProfile target = targetOpt.get();
                if (target.uuid().equals(sender.getUniqueId())) {
                    sender.sendMessage(prefixed("<red>Du kannst dich nicht selbst als Freund hinzufügen."));
                    return;
                }

                // Cooldown prüfen
                int cd = config.getRequestCooldownSeconds();
                if (cd > 0) {
                    Long last = requestCooldowns.get(sender.getUniqueId());
                    long now = System.currentTimeMillis();
                    if (last != null && (now - last) < cd * 1000L) {
                        return;
                    }
                    requestCooldowns.put(sender.getUniqueId(), now);
                }

                if (repo.areFriends(sender.getUniqueId(), target.uuid())) {
                    sender.sendMessage(prefixed("<yellow>Du bist bereits mit <light_purple>" + esc(target.username()) + " <yellow>befreundet."));
                    return;
                }

                // Falls der andere bereits eine Anfrage geschickt hat -> direkt annehmen!
                if (repo.hasRequest(target.uuid(), sender.getUniqueId())) {
                    acceptRequestInternal(sender, target);
                    return;
                }

                if (repo.hasRequest(sender.getUniqueId(), target.uuid())) {
                    sender.sendMessage(prefixed("<yellow>Du hast <light_purple>" + esc(target.username()) + " <yellow>bereits eine Anfrage gesendet."));
                    return;
                }

                FriendSettings targetSettings = repo.getSettings(target.uuid());
                if (!targetSettings.allowRequests()) {
                    sender.sendMessage(prefixed("<red>" + esc(target.username()) + " <gray>nimmt derzeit <red>keine Freundschaftsanfragen <gray>an."));
                    return;
                }

                if (repo.countFriends(sender.getUniqueId()) >= config.getMaxFriends()) {
                    sender.sendMessage(prefixed("<red>Du hast das Limit von <yellow>" + config.getMaxFriends() + " Freunden <red>erreicht."));
                    return;
                }

                repo.createRequest(sender.getUniqueId(), target.uuid(), System.currentTimeMillis());
                sender.sendMessage(prefixed("<gray>Du hast <light_purple>" + esc(target.username()) + " <gray>eine <green>Freundschaftsanfrage <gray>gesendet."));

                server.getPlayer(target.uuid()).ifPresent(targetPlayer -> {
                    Component msg = prefixed("<light_purple>" + esc(sender.getUsername()) + " <gray>möchte dein Freund sein! ")
                            .append(parse("<green><bold>[✓ Annehmen]</bold>")
                                    .hoverEvent(HoverEvent.showText(parse("<green>Anfrage von " + esc(sender.getUsername()) + " annehmen")))
                                    .clickEvent(ClickEvent.runCommand("/friend accept " + sender.getUsername())))
                            .append(parse(" "))
                            .append(parse("<red><bold>[✕ Ablehnen]</bold>")
                                    .hoverEvent(HoverEvent.showText(parse("<red>Anfrage von " + esc(sender.getUsername()) + " ablehnen")))
                                    .clickEvent(ClickEvent.runCommand("/friend deny " + sender.getUsername())));
                    targetPlayer.sendMessage(msg);
                });
            } catch (SQLException ex) {
                logger.error("Fehler bei /friend add", ex);
                sender.sendMessage(prefixed("<red>Datenbankfehler beim Senden der Anfrage."));
            }
        });
    }

    public void acceptRequestAsync(Player player, String senderInput) {
        executor.execute(() -> {
            try {
                Optional<FriendProfile> senderOpt = resolvePlayer(senderInput);
                if (senderOpt.isEmpty()) {
                    player.sendMessage(prefixed("<red>Der Spieler <yellow>" + esc(senderInput) + " <red>wurde nicht gefunden."));
                    return;
                }
                FriendProfile sender = senderOpt.get();
                if (!repo.hasRequest(sender.uuid(), player.getUniqueId())) {
                    player.sendMessage(prefixed("<red>Du hast keine offene Anfrage von <yellow>" + esc(sender.username()) + "<red>."));
                    return;
                }
                acceptRequestInternal(player, sender);
            } catch (SQLException ex) {
                logger.error("Fehler bei /friend accept", ex);
                player.sendMessage(prefixed("<red>Datenbankfehler beim Annehmen der Anfrage."));
            }
        });
    }

    private void acceptRequestInternal(Player accepter, FriendProfile requester) throws SQLException {
        if (repo.countFriends(accepter.getUniqueId()) >= config.getMaxFriends()) {
            accepter.sendMessage(prefixed("<red>Du hast das Limit von <yellow>" + config.getMaxFriends() + " Freunden <red>erreicht."));
            return;
        }
        repo.deleteRequest(requester.uuid(), accepter.getUniqueId());
        repo.deleteRequest(accepter.getUniqueId(), requester.uuid());
        repo.addFriendship(accepter.getUniqueId(), requester.uuid(), System.currentTimeMillis());

        accepter.sendMessage(prefixed("<green>Du bist jetzt mit <light_purple>" + esc(requester.username()) + " <green>befreundet!"));
        server.getPlayer(requester.uuid()).ifPresent(reqPlayer ->
                reqPlayer.sendMessage(prefixed("<light_purple>" + esc(accepter.getUsername()) + " <green>hat deine Freundschaftsanfrage angenommen!"))
        );
    }

    public void denyRequestAsync(Player player, String senderInput) {
        executor.execute(() -> {
            try {
                Optional<FriendProfile> senderOpt = resolvePlayer(senderInput);
                if (senderOpt.isEmpty()) {
                    player.sendMessage(prefixed("<red>Der Spieler <yellow>" + esc(senderInput) + " <red>wurde nicht gefunden."));
                    return;
                }
                FriendProfile sender = senderOpt.get();
                boolean removed = repo.deleteRequest(sender.uuid(), player.getUniqueId());
                if (!removed) {
                    player.sendMessage(prefixed("<red>Du hast keine offene Anfrage von <yellow>" + esc(sender.username()) + "<red>."));
                    return;
                }
                player.sendMessage(prefixed("<gray>Du hast die Anfrage von <light_purple>" + esc(sender.username()) + " <red>abgelehnt<gray>."));
                server.getPlayer(sender.uuid()).ifPresent(reqPlayer ->
                        reqPlayer.sendMessage(prefixed("<light_purple>" + esc(player.getUsername()) + " <gray>hat deine Freundschaftsanfrage <red>abgelehnt<gray>."))
                );
            } catch (SQLException ex) {
                logger.error("Fehler bei /friend deny", ex);
                player.sendMessage(prefixed("<red>Datenbankfehler beim Ablehnen der Anfrage."));
            }
        });
    }

    public void removeFriendAsync(Player player, String targetInput) {
        executor.execute(() -> {
            try {
                Optional<FriendProfile> targetOpt = resolvePlayer(targetInput);
                if (targetOpt.isEmpty()) {
                    player.sendMessage(prefixed("<red>Der Spieler <yellow>" + esc(targetInput) + " <red>wurde nicht gefunden."));
                    return;
                }
                FriendProfile target = targetOpt.get();
                boolean removed = repo.removeFriendship(player.getUniqueId(), target.uuid());
                if (!removed) {
                    player.sendMessage(prefixed("<red>Du bist nicht mit <yellow>" + esc(target.username()) + " <red>befreundet."));
                    return;
                }
                player.sendMessage(prefixed("<gray>Du hast <light_purple>" + esc(target.username()) + " <gray>aus deiner Freundesliste <red>entfernt<gray>."));
                server.getPlayer(target.uuid()).ifPresent(tp ->
                        tp.sendMessage(prefixed("<light_purple>" + esc(player.getUsername()) + " <gray>hat dich aus seiner Freundesliste <red>entfernt<gray>."))
                );
            } catch (SQLException ex) {
                logger.error("Fehler bei /friend remove", ex);
                player.sendMessage(prefixed("<red>Datenbankfehler beim Entfernen des Freundes."));
            }
        });
    }

    public void jumpToFriendAsync(Player player, String targetInput) {
        executor.execute(() -> {
            try {
                Optional<Player> targetOpt = server.getPlayer(targetInput);
                if (targetOpt.isEmpty()) {
                    player.sendMessage(prefixed("<red>Der Spieler <yellow>" + esc(targetInput) + " <red>ist derzeit offline."));
                    return;
                }
                Player target = targetOpt.get();
                if (!repo.areFriends(player.getUniqueId(), target.getUniqueId())) {
                    player.sendMessage(prefixed("<red>Du bist nicht mit <yellow>" + esc(target.getUsername()) + " <red>befreundet."));
                    return;
                }
                FriendSettings targetSettings = repo.getSettings(target.getUniqueId());
                if (!targetSettings.allowJump()) {
                    player.sendMessage(prefixed("<red>" + esc(target.getUsername()) + " <gray>hat <yellow>Nachspringen <red>deaktiviert<gray>."));
                    return;
                }
                target.getCurrentServer().ifPresentOrElse(targetConn -> {
                    String serverName = targetConn.getServerInfo().getName();
                    boolean sameServer = player.getCurrentServer()
                            .map(c -> c.getServerInfo().getName().equalsIgnoreCase(serverName))
                            .orElse(false);
                    if (sameServer) {
                        player.sendMessage(prefixed("<yellow>Du befindest dich bereits auf <aqua>" + esc(serverName) + "<yellow>."));
                        return;
                    }
                    player.sendMessage(prefixed("<gray>Springe zu <light_purple>" + esc(target.getUsername())
                            + " <gray>auf <aqua>" + esc(serverName) + "<gray>..."));
                    player.createConnectionRequest(targetConn.getServer()).fireAndForget();
                }, () -> player.sendMessage(prefixed("<red>Konnte den Server von <yellow>" + esc(target.getUsername()) + " <red>nicht ermitteln.")));
            } catch (SQLException ex) {
                logger.error("Fehler bei /friend jump", ex);
                player.sendMessage(prefixed("<red>Fehler beim Nachspringen."));
            }
        });
    }

    public void sendPrivateMessageAsync(Player sender, String targetInput, String message) {
        if (message == null || message.isBlank()) {
            sender.sendMessage(prefixed("<gray>Nutze: <light_purple>/msg <Spieler> <Nachricht>"));
            return;
        }
        executor.execute(() -> {
            try {
                Optional<Player> targetOpt = server.getPlayer(targetInput);
                if (targetOpt.isEmpty()) {
                    sender.sendMessage(prefixed("<red>Der Spieler <yellow>" + esc(targetInput) + " <red>ist derzeit offline."));
                    return;
                }
                Player target = targetOpt.get();
                if (target.getUniqueId().equals(sender.getUniqueId())) {
                    sender.sendMessage(prefixed("<red>Du kannst dir nicht selbst schreiben."));
                    return;
                }
                if (!repo.areFriends(sender.getUniqueId(), target.getUniqueId())) {
                    sender.sendMessage(prefixed("<red>Du kannst nur Freunden private Nachrichten senden."));
                    return;
                }
                FriendSettings targetSettings = repo.getSettings(target.getUniqueId());
                if (!targetSettings.allowMsg()) {
                    sender.sendMessage(prefixed("<red>" + esc(target.getUsername()) + " <gray>hat <yellow>Private Nachrichten <red>deaktiviert<gray>."));
                    return;
                }

                lastMessagePartner.put(sender.getUniqueId(), target.getUniqueId());
                lastMessagePartner.put(target.getUniqueId(), sender.getUniqueId());

                sender.sendMessage(prefixed("<gray>Du <dark_gray>➜ <light_purple>" + esc(target.getUsername())
                        + " <dark_gray>» <aqua>" + esc(message)));
                target.sendMessage(prefixed("<light_purple>" + esc(sender.getUsername())
                        + " <dark_gray>➜ <gray>Dir <dark_gray>» <aqua>" + esc(message))
                        .clickEvent(ClickEvent.suggestCommand("/r ")));
            } catch (SQLException ex) {
                logger.error("Fehler bei /msg", ex);
                sender.sendMessage(prefixed("<red>Fehler beim Senden der Nachricht."));
            }
        });
    }

    public void replyPrivateMessageAsync(Player sender, String message) {
        UUID partnerUuid = lastMessagePartner.get(sender.getUniqueId());
        if (partnerUuid == null) {
            sender.sendMessage(prefixed("<red>Du hast aktuell niemanden, dem du antworten kannst."));
            return;
        }
        Optional<Player> partnerOpt = server.getPlayer(partnerUuid);
        if (partnerOpt.isEmpty()) {
            sender.sendMessage(prefixed("<red>Dein letzter Chatpartner ist nicht mehr online."));
            return;
        }
        sendPrivateMessageAsync(sender, partnerOpt.get().getUsername(), message);
    }

    public void setStatusLineAsync(Player player, int lineNumber, String rawLine, boolean refreshStatusGui, String guiSort) {
        executor.execute(() -> {
            try {
                int maxLines = getMaxStatusLines(player);
                if (lineNumber < 1 || lineNumber > 3) {
                    return;
                }
                if (lineNumber > maxLines) {
                    String neededRank = lineNumber == 2
                            ? "<gradient:#39ff14:#127500>Monster</gradient>"
                            : "<gradient:#39ff14:#00e5ff>Monster+</gradient>";
                    player.sendMessage(prefixed("<red>Für Status-Zeile <yellow>" + lineNumber + " <red>benötigst du den " + neededRank + "<red>-Rang!"));
                    return;
                }

                Optional<FriendProfile> existing = repo.findPlayerByUuid(player.getUniqueId());
                String[] lines = splitStatusLines(existing.map(FriendProfile::statusText).orElse(""));

                String cleaned = rawLine == null ? "" : rawLine.replace("\r", "").replace("\n", " ").trim();
                if (cleaned.equalsIgnoreCase("clear") || cleaned.equalsIgnoreCase("reset") || cleaned.equalsIgnoreCase("-")) {
                    cleaned = "";
                }
                if (cleaned.length() > 50) {
                    cleaned = cleaned.substring(0, 50);
                }

                if (!cleaned.isEmpty() && StatusContentFilter.isBlocked(cleaned)) {
                    logger.warn("[StatusFilter] Unzulässiger Status von {} blockiert: {}", player.getUsername(), cleaned);
                    player.sendMessage(prefixed("<red>Dieser Status enthält unzulässige, hasserfüllte oder diskriminierende Inhalte und wurde blockiert."));
                    if (refreshStatusGui) {
                        sendMenuDataToBackend(player, "STATUS", 0, guiSort != null ? guiSort : "ONLINE");
                    }
                    return;
                }

                lines[lineNumber - 1] = cleaned;
                // Trim lines beyond player's rank
                for (int i = maxLines; i < 3; i++) {
                    lines[i] = "";
                }

                String combined = joinStatusLines(lines);
                if (!combined.isEmpty() && StatusContentFilter.isBlocked(combined.replace('\n', ' '))) {
                    logger.warn("[StatusFilter] Unzulässiger mehrzeiliger Status von {} blockiert.", player.getUsername());
                    player.sendMessage(prefixed("<red>Dieser Status enthält unzulässige, hasserfüllte oder diskriminierende Inhalte und wurde blockiert."));
                    if (refreshStatusGui) {
                        sendMenuDataToBackend(player, "STATUS", 0, guiSort != null ? guiSort : "ONLINE");
                    }
                    return;
                }

                repo.updateStatus(player.getUniqueId(), combined.isEmpty() ? null : combined, System.currentTimeMillis());

                if (cleaned.isEmpty()) {
                    player.sendMessage(prefixed("<gray>Status-Zeile <yellow>" + lineNumber + " <gray>wurde <red>gelöscht<gray>."));
                } else {
                    player.sendMessage(prefixed("<gray>Status-Zeile <yellow>" + lineNumber + " <gray>gesetzt: " + legacyToMiniMessage(cleaned)));
                }

                if (refreshStatusGui) {
                    sendMenuDataToBackend(player, "STATUS", 0, guiSort != null ? guiSort : "ONLINE");
                }
            } catch (SQLException ex) {
                logger.error("Fehler beim Setzen von Status-Zeile {}", lineNumber, ex);
                player.sendMessage(prefixed("<red>Fehler beim Speichern deines Status."));
            }
        });
    }

    public void clearStatusAsync(Player player, boolean refreshStatusGui, String guiSort) {
        executor.execute(() -> {
            try {
                repo.updateStatus(player.getUniqueId(), null, System.currentTimeMillis());
                player.sendMessage(prefixed("<gray>Dein kompletter Status wurde <yellow>zurückgesetzt<gray>."));
                if (refreshStatusGui) {
                    sendMenuDataToBackend(player, "STATUS", 0, guiSort != null ? guiSort : "ONLINE");
                }
            } catch (SQLException ex) {
                logger.error("Fehler beim Löschen des Status", ex);
                player.sendMessage(prefixed("<red>Fehler beim Zurücksetzen deines Status."));
            }
        });
    }

    public int getMaxStatusLines(Player player) {
        // 3 Zeilen: Monster+ oder Team-Ränge oder explizite Permission
        if (player.hasPermission("friends.status.lines.3")
                || player.hasPermission("group.monster+")
                || player.hasPermission("group.monsterplus")
                || player.hasPermission("group.monster_plus")
                || player.hasPermission("group.admin")
                || player.hasPermission("group.owner")
                || player.hasPermission("group.developer")
                || player.hasPermission("group.dev")
                || player.hasPermission("group.srdev")
                || player.hasPermission("group.moderator")
                || player.hasPermission("group.mod")
                || player.hasPermission("group.srmod")
                || player.hasPermission("group.supporter")
                || player.hasPermission("group.sup")
                || player.hasPermission("group.builder")
                || player.hasPermission("group.content")
                || player.hasPermission("group.team")
                || player.hasPermission("moderation.report.see")) {
            return 3;
        }
        int lpLines = resolveLuckPermsStatusLines(player.getUniqueId());
        if (lpLines >= 3) {
            return 3;
        }
        // 2 Zeilen: Monster-Rang oder explizite Permission
        if (lpLines == 2
                || player.hasPermission("friends.status.lines.2")
                || player.hasPermission("group.monster")) {
            return 2;
        }
        return 1;
    }

    private int resolveLuckPermsStatusLines(UUID uuid) {
        try {
            Class<?> providerClass = Class.forName("net.luckperms.api.LuckPermsProvider");
            Object api = providerClass.getMethod("get").invoke(null);
            Object userManager = api.getClass().getMethod("getUserManager").invoke(api);
            Object user = userManager.getClass().getMethod("getUser", UUID.class).invoke(userManager, uuid);
            if (user == null) {
                return 1;
            }
            int best = 1;
            Object primaryObj = user.getClass().getMethod("getPrimaryGroup").invoke(user);
            if (primaryObj instanceof String primary) {
                best = Math.max(best, rankNameToLines(primary));
            }
            Class<?> queryOptsClass = Class.forName("net.luckperms.api.query.QueryOptions");
            Object defaultOpts = queryOptsClass.getMethod("defaultContextualOptions").invoke(null);
            Object groupsObj = user.getClass().getMethod("getInheritedGroups", queryOptsClass).invoke(user, defaultOpts);
            if (groupsObj instanceof Collection<?> groups) {
                for (Object g : groups) {
                    Object nameObj = g.getClass().getMethod("getName").invoke(g);
                    if (nameObj instanceof String gName) {
                        best = Math.max(best, rankNameToLines(gName));
                    }
                }
            }
            return best;
        } catch (Throwable ignored) {
            return 1;
        }
    }

    private static int rankNameToLines(String groupName) {
        if (groupName == null) {
            return 1;
        }
        String g = groupName.toLowerCase(Locale.ROOT).trim();
        if (g.equals("monster+") || g.equals("monsterplus") || g.equals("monster_plus")
                || g.equals("admin") || g.equals("owner") || g.equals("dev") || g.equals("developer")
                || g.equals("srdev") || g.equals("mod") || g.equals("moderator") || g.equals("srmod")
                || g.equals("sup") || g.equals("supporter") || g.equals("builder") || g.equals("content")
                || g.equals("team")) {
            return 3;
        }
        if (g.equals("monster")) {
            return 2;
        }
        return 1;
    }

    private static String[] splitStatusLines(String status) {
        String[] result = new String[]{"", "", ""};
        if (status == null || status.isEmpty()) {
            return result;
        }
        String[] raw = status.split("\n", -1);
        for (int i = 0; i < Math.min(3, raw.length); i++) {
            result[i] = raw[i] != null ? raw[i] : "";
        }
        return result;
    }

    private static String joinStatusLines(String[] lines) {
        int lastNonEmpty = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i] != null && !lines[i].isBlank()) {
                lastNonEmpty = i;
            }
        }
        if (lastNonEmpty < 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i <= lastNonEmpty; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(lines[i] != null ? lines[i] : "");
        }
        return sb.toString();
    }

    public static String legacyToMiniMessage(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("<light_purple>");
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if ((c == '&' || c == '§') && i + 1 < input.length()) {
                char code = Character.toLowerCase(input.charAt(i + 1));
                String tag = switch (code) {
                    case '0' -> "<black>";
                    case '1' -> "<dark_blue>";
                    case '2' -> "<dark_green>";
                    case '3' -> "<dark_aqua>";
                    case '4' -> "<dark_red>";
                    case '5' -> "<dark_purple>";
                    case '6' -> "<gold>";
                    case '7' -> "<gray>";
                    case '8' -> "<dark_gray>";
                    case '9' -> "<blue>";
                    case 'a' -> "<green>";
                    case 'b' -> "<aqua>";
                    case 'c' -> "<red>";
                    case 'd' -> "<light_purple>";
                    case 'e' -> "<yellow>";
                    case 'f' -> "<gray>";
                    case 'l' -> "<bold>";
                    case 'o' -> "<italic>";
                    case 'n' -> "<underlined>";
                    case 'm' -> "<strikethrough>";
                    case 'k' -> "<obfuscated>";
                    case 'r' -> "<reset><light_purple>";
                    default -> null;
                };
                if (tag != null) {
                    out.append(tag);
                    i++;
                    continue;
                }
            }
            if (c == '\\') {
                out.append("\\\\");
            } else if (c == '<') {
                out.append("\\<");
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    public void toggleSettingAsync(Player player, String key, boolean refreshGui, String guiSort) {
        executor.execute(() -> {
            try {
                FriendSettings cur = repo.getSettings(player.getUniqueId());
                FriendSettings updated;
                String label;
                boolean newVal;
                switch (key.toLowerCase(Locale.ROOT)) {
                    case "requests", "anfragen" -> {
                        newVal = !cur.allowRequests();
                        updated = new FriendSettings(cur.uuid(), newVal, cur.allowJump(), cur.allowNotify(), cur.allowMsg());
                        label = "Freundschaftsanfragen";
                    }
                    case "jump", "nachspringen" -> {
                        newVal = !cur.allowJump();
                        updated = new FriendSettings(cur.uuid(), cur.allowRequests(), newVal, cur.allowNotify(), cur.allowMsg());
                        label = "Nachspringen";
                    }
                    case "notify", "benachrichtigungen" -> {
                        newVal = !cur.allowNotify();
                        updated = new FriendSettings(cur.uuid(), cur.allowRequests(), cur.allowJump(), newVal, cur.allowMsg());
                        label = "Online-/Offline-Meldungen";
                    }
                    case "msg", "nachrichten" -> {
                        newVal = !cur.allowMsg();
                        updated = new FriendSettings(cur.uuid(), cur.allowRequests(), cur.allowJump(), cur.allowNotify(), newVal);
                        label = "Private Nachrichten";
                    }
                    default -> {
                        player.sendMessage(prefixed("<gray>Nutze: <light_purple>/friend toggle <requests|jump|notify|msg>"));
                        return;
                    }
                }
                repo.saveSettings(updated);
                player.sendMessage(prefixed("<gray>" + label + ": " + (newVal ? "<green><bold>Aktiviert</bold>" : "<red><bold>Deaktiviert</bold>")));
                if (refreshGui) {
                    sendMenuDataToBackend(player, "SETTINGS", 0, guiSort != null ? guiSort : "ONLINE");
                }
            } catch (SQLException ex) {
                logger.error("Fehler bei /friend toggle", ex);
                player.sendMessage(prefixed("<red>Fehler beim Speichern der Einstellung."));
            }
        });
    }

    public void listFriendsChatAsync(Player player) {
        executor.execute(() -> {
            try {
                List<FriendProfile> friends = repo.listFriends(player.getUniqueId());
                player.sendMessage(parse("<dark_gray><strikethrough>                                        </strikethrough>"));
                player.sendMessage(prefixed("<light_purple><bold>Deine Freunde</bold> <dark_gray>(<yellow>" + friends.size() + "<dark_gray>)"));
                if (friends.isEmpty()) {
                    player.sendMessage(parse("<gray>Du hast noch keine Freunde. Nutze <light_purple>/friend add <Spieler> <gray>oder hitte Spieler mit dem <light_purple>Friends-Kopf<gray>!"));
                } else {
                    List<FriendProfile> sorted = sortFriends(friends, "ONLINE");
                    for (FriendProfile f : sorted) {
                        Optional<Player> online = server.getPlayer(f.uuid());
                        if (online.isPresent()) {
                            String srv = online.get().getCurrentServer().map(c -> c.getServerInfo().getName()).orElse("Lobby");
                            Component line = parse("<gray>↳ <green>● <light_purple>" + esc(f.username()) + " <dark_gray>[<aqua>" + esc(srv) + "<dark_gray>] ")
                                    .append(parse("<yellow>[Springen]").clickEvent(ClickEvent.runCommand("/friend jump " + f.username())));
                            player.sendMessage(line);
                        } else {
                            player.sendMessage(parse("<gray>↳ <red>● <gray>" + esc(f.username()) + " <dark_gray>(Offline — " + formatDate(f.lastSeen()) + ")"));
                        }
                    }
                }
                player.sendMessage(parse("<dark_gray><strikethrough>                                        </strikethrough>"));
            } catch (SQLException ex) {
                logger.error("Fehler bei /friend list", ex);
            }
        });
    }

    public void listRequestsChatAsync(Player player) {
        executor.execute(() -> {
            try {
                List<FriendRequestEntry> requests = repo.listIncomingRequests(player.getUniqueId());
                player.sendMessage(parse("<dark_gray><strikethrough>                                        </strikethrough>"));
                player.sendMessage(prefixed("<light_purple><bold>Offene Anfragen</bold> <dark_gray>(<yellow>" + requests.size() + "<dark_gray>)"));
                if (requests.isEmpty()) {
                    player.sendMessage(parse("<gray>Du hast aktuell keine offenen Freundschaftsanfragen."));
                } else {
                    for (FriendRequestEntry r : requests) {
                        Component line = parse("<gray>↳ <light_purple>" + esc(r.senderName()) + " ")
                                .append(parse("<green><bold>[✓ Annehmen]</bold>").clickEvent(ClickEvent.runCommand("/friend accept " + r.senderName())))
                                .append(parse(" "))
                                .append(parse("<red><bold>[✕ Ablehnen]</bold>").clickEvent(ClickEvent.runCommand("/friend deny " + r.senderName())));
                        player.sendMessage(line);
                    }
                }
                player.sendMessage(parse("<dark_gray><strikethrough>                                        </strikethrough>"));
            } catch (SQLException ex) {
                logger.error("Fehler bei /friend requests", ex);
            }
        });
    }

    public void sendHelp(Player player) {
        player.sendMessage(parse("<dark_gray><strikethrough>                                        </strikethrough>"));
        player.sendMessage(prefixed("<light_purple><bold>Freunde-Befehle</bold>"));
        player.sendMessage(parse("<gray>↳ <light_purple>/friend <dark_gray>» <gray>Öffnet das Freundemenü"));
        player.sendMessage(parse("<gray>↳ <light_purple>/friend add <Spieler> <dark_gray>» <gray>Freundschaftsanfrage senden"));
        player.sendMessage(parse("<gray>↳ <light_purple>/friend accept <Spieler> <dark_gray>» <gray>Anfrage annehmen"));
        player.sendMessage(parse("<gray>↳ <light_purple>/friend deny <Spieler> <dark_gray>» <gray>Anfrage ablehnen"));
        player.sendMessage(parse("<gray>↳ <light_purple>/friend remove <Spieler> <dark_gray>» <gray>Freund entfernen"));
        player.sendMessage(parse("<gray>↳ <light_purple>/friend list <dark_gray>» <gray>Alle Freunde anzeigen"));
        player.sendMessage(parse("<gray>↳ <light_purple>/friend requests <dark_gray>» <gray>Offene Anfragen anzeigen"));
        player.sendMessage(parse("<gray>↳ <light_purple>/friend jump <Spieler> <dark_gray>» <gray>Zu einem Freund springen"));
        player.sendMessage(parse("<gray>↳ <light_purple>/friend status <dark_gray>» <gray>Status-Menü öffnen"));
        player.sendMessage(parse("<gray>↳ <light_purple>/friend toggle <requests|jump|notify|msg> <dark_gray>» <gray>Einstellungen ändern"));
        player.sendMessage(parse("<dark_gray><strikethrough>                                        </strikethrough>"));
    }

    // -------------------------------------------------------------------------
    // Backend Minestom GUI Bridge (swlegende:friends)
    // -------------------------------------------------------------------------

    public void openMenuAsync(Player player, String tab, int page, String sort) {
        executor.execute(() -> {
            try {
                sendMenuDataToBackend(player, tab, page, sort);
            } catch (SQLException ex) {
                logger.error("Fehler beim Laden des Freundemenüs für {}", player.getUsername(), ex);
                player.sendMessage(prefixed("<red>Fehler beim Öffnen des Freundemenüs."));
            }
        });
    }

    public void handleBackendMessage(Player player, String payload) {
        if (payload == null || payload.isBlank()) {
            return;
        }
        String[] parts = payload.split("\\|", 5);
        String action = parts[0].trim().toUpperCase(Locale.ROOT);

        switch (action) {
            case "FRIEND:OPEN_MENU" -> {
                String tab = parts.length > 1 ? parts[1].trim().toUpperCase(Locale.ROOT) : "FRIENDS";
                int page = parts.length > 2 ? parseInt(parts[2].trim(), 0) : 0;
                String sort = parts.length > 3 ? parts[3].trim().toUpperCase(Locale.ROOT) : "ONLINE";
                openMenuAsync(player, tab, page, sort);
            }
            case "FRIEND:ADD" -> {
                if (parts.length >= 3) {
                    sendFriendRequestAsync(player, parts[2].trim());
                }
            }
            case "FRIEND:ACCEPT" -> {
                if (parts.length >= 3) {
                    String name = parts[2].trim();
                    String sort = parts.length >= 4 ? parts[3].trim() : "ONLINE";
                    executor.execute(() -> {
                        try {
                            Optional<FriendProfile> sOpt = resolvePlayer(name);
                            if (sOpt.isPresent() && repo.hasRequest(sOpt.get().uuid(), player.getUniqueId())) {
                                acceptRequestInternal(player, sOpt.get());
                            }
                            sendMenuDataToBackend(player, "REQUESTS", 0, sort);
                        } catch (SQLException ex) {
                            logger.error("Fehler bei GUI FRIEND:ACCEPT", ex);
                        }
                    });
                }
            }
            case "FRIEND:DENY" -> {
                if (parts.length >= 3) {
                    String name = parts[2].trim();
                    String sort = parts.length >= 4 ? parts[3].trim() : "ONLINE";
                    executor.execute(() -> {
                        try {
                            Optional<FriendProfile> sOpt = resolvePlayer(name);
                            if (sOpt.isPresent()) {
                                repo.deleteRequest(sOpt.get().uuid(), player.getUniqueId());
                                player.sendMessage(prefixed("<gray>Anfrage von <light_purple>" + esc(sOpt.get().username()) + " <red>abgelehnt<gray>."));
                            }
                            sendMenuDataToBackend(player, "REQUESTS", 0, sort);
                        } catch (SQLException ex) {
                            logger.error("Fehler bei GUI FRIEND:DENY", ex);
                        }
                    });
                }
            }
            case "FRIEND:REMOVE" -> {
                if (parts.length >= 3) {
                    String name = parts[2].trim();
                    executor.execute(() -> {
                        try {
                            Optional<FriendProfile> tOpt = resolvePlayer(name);
                            if (tOpt.isPresent() && repo.removeFriendship(player.getUniqueId(), tOpt.get().uuid())) {
                                player.sendMessage(prefixed("<gray>Du hast <light_purple>" + esc(tOpt.get().username()) + " <gray>als Freund <red>entfernt<gray>."));
                                server.getPlayer(tOpt.get().uuid()).ifPresent(tp ->
                                        tp.sendMessage(prefixed("<light_purple>" + esc(player.getUsername()) + " <gray>hat dich als Freund <red>entfernt<gray>."))
                                );
                            }
                            sendMenuDataToBackend(player, "FRIENDS", 0, "ONLINE");
                        } catch (SQLException ex) {
                            logger.error("Fehler bei GUI FRIEND:REMOVE", ex);
                        }
                    });
                }
            }
            case "FRIEND:JUMP" -> {
                if (parts.length >= 3) {
                    jumpToFriendAsync(player, parts[2].trim());
                }
            }
            case "FRIEND:TOGGLE" -> {
                if (parts.length >= 2) {
                    String settingKey = parts[1].trim();
                    String sort = parts.length >= 3 ? parts[2].trim() : "ONLINE";
                    toggleSettingAsync(player, settingKey, true, sort);
                }
            }
            case "FRIEND:SET_STATUS_LINE" -> {
                if (parts.length >= 2) {
                    int lineNum = parseInt(parts[1].trim(), 1);
                    String text = parts.length >= 3 ? parts[2] : "";
                    setStatusLineAsync(player, lineNum, text, true, "ONLINE");
                }
            }
            case "FRIEND:CLEAR_STATUS" -> clearStatusAsync(player, true, "ONLINE");
            default -> {
            }
        }
    }

    private void sendMenuDataToBackend(Player player, String tab, int page, String sort) throws SQLException {
        UUID uuid = player.getUniqueId();
        List<FriendProfile> allFriends = repo.listFriends(uuid);
        List<FriendRequestEntry> requests = repo.listIncomingRequests(uuid);
        FriendSettings settings = repo.getSettings(uuid);
        Optional<FriendProfile> ownProfile = repo.findPlayerByUuid(uuid);
        String ownStatus = ownProfile.map(FriendProfile::statusText).orElse("");
        if (ownStatus == null) {
            ownStatus = "";
        }
        int maxStatusLines = getMaxStatusLines(player);

        int onlineCount = 0;
        for (FriendProfile f : allFriends) {
            if (server.getPlayer(f.uuid()).isPresent()) {
                onlineCount++;
            }
        }

        StringBuilder entriesEncoded = new StringBuilder();
        int totalItems;
        int safePage = Math.max(0, page);

        if ("REQUESTS".equals(tab)) {
            totalItems = requests.size();
            int maxPage = Math.max(0, (totalItems - 1) / PAGE_SIZE);
            safePage = Math.min(safePage, maxPage);
            int start = safePage * PAGE_SIZE;
            int end = Math.min(totalItems, start + PAGE_SIZE);
            for (int i = start; i < end; i++) {
                FriendRequestEntry r = requests.get(i);
                if (!entriesEncoded.isEmpty()) {
                    entriesEncoded.append(";;");
                }
                boolean isOnline = server.getPlayer(r.senderUuid()).isPresent();
                entriesEncoded.append(r.senderUuid()).append('~')
                        .append(clean(r.senderName())).append('~')
                        .append(isOnline ? "1" : "0").append('~')
                        .append(formatDate(r.createdAt())).append('~')
                        .append(r.createdAt()).append('~')
                        .append("").append('~')
                        .append(clean(r.skinTextures())).append('~')
                        .append(clean(r.skinSignature()));
            }
        } else if ("SETTINGS".equals(tab) || "STATUS".equals(tab)) {
            totalItems = 0;
        } else {
            List<FriendProfile> list = new ArrayList<>(allFriends);
            if ("ONLINE".equals(tab)) {
                list.removeIf(f -> server.getPlayer(f.uuid()).isEmpty());
            }
            list = sortFriends(list, sort);
            totalItems = list.size();
            int maxPage = Math.max(0, (totalItems - 1) / PAGE_SIZE);
            safePage = Math.min(safePage, maxPage);
            int start = safePage * PAGE_SIZE;
            int end = Math.min(totalItems, start + PAGE_SIZE);
            for (int i = start; i < end; i++) {
                FriendProfile f = list.get(i);
                Optional<Player> onlineOpt = server.getPlayer(f.uuid());
                boolean isOnline = onlineOpt.isPresent();
                String srv = onlineOpt.flatMap(Player::getCurrentServer)
                        .map(c -> c.getServerInfo().getName())
                        .orElse("Lobby");
                if (!entriesEncoded.isEmpty()) {
                    entriesEncoded.append(";;");
                }
                entriesEncoded.append(f.uuid()).append('~')
                        .append(clean(f.username())).append('~')
                        .append(isOnline ? "1" : "0").append('~')
                        .append(clean(isOnline ? srv : formatDate(f.lastSeen()))).append('~')
                        .append(f.lastSeen()).append('~')
                        .append(encodeStatus(f.statusText())).append('~')
                        .append(isOnline ? clean(f.skinTextures()) : "").append('~')
                        .append(isOnline ? clean(f.skinSignature()) : "");
            }
        }

        int totalPages = Math.max(1, (totalItems + PAGE_SIZE - 1) / PAGE_SIZE);
        String payload = "FRIEND:MENU_DATA|"
                + tab + "|"
                + safePage + "|"
                + totalPages + "|"
                + sort + "|"
                + onlineCount + "|"
                + allFriends.size() + "|"
                + requests.size() + "|"
                + encodeStatus(ownStatus) + "|"
                + settings.toBitString() + "|"
                + maxStatusLines + "|"
                + entriesEncoded;

        player.getCurrentServer().ifPresent(conn ->
                conn.sendPluginMessage(FRIENDS_CHANNEL, payload.getBytes(StandardCharsets.UTF_8))
        );
    }

    private static String encodeStatus(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        return value.replace("|", " ")
                .replace("~", "-")
                .replace(";;", ";")
                .replace("\r", "")
                .replace("\n", "%%NL%%");
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private List<FriendProfile> sortFriends(List<FriendProfile> friends, String sortMode) {
        List<FriendProfile> sorted = new ArrayList<>(friends);
        sorted.sort((a, b) -> {
            boolean aOn = server.getPlayer(a.uuid()).isPresent();
            boolean bOn = server.getPlayer(b.uuid()).isPresent();
            if ("ALPHA".equalsIgnoreCase(sortMode)) {
                return a.username().compareToIgnoreCase(b.username());
            }
            if ("RECENT".equalsIgnoreCase(sortMode)) {
                if (aOn != bOn) return aOn ? -1 : 1;
                return Long.compare(b.lastSeen(), a.lastSeen());
            }
            // ONLINE (default): Online zuerst, dann alphabetisch
            if (aOn != bOn) return aOn ? -1 : 1;
            return a.username().compareToIgnoreCase(b.username());
        });
        return sorted;
    }

    private Optional<FriendProfile> resolvePlayer(String input) throws SQLException {
        Optional<Player> online = server.getPlayer(input);
        if (online.isPresent()) {
            Player p = online.get();
            Optional<FriendProfile> stored = repo.findPlayerByUuid(p.getUniqueId());
            return Optional.of(stored.orElse(new FriendProfile(
                    p.getUniqueId(), p.getUsername(), System.currentTimeMillis(), null, 0L, "", ""
            )));
        }
        return repo.findPlayerByName(input);
    }

    private String formatOnlineList(List<String> names) {
        if (names.size() == 1) {
            return "<light_purple>" + esc(names.get(0));
        }
        if (names.size() == 2) {
            return "<light_purple>" + esc(names.get(0)) + " <gray>und <light_purple>" + esc(names.get(1));
        }
        int limit = Math.min(names.size(), 5);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append(i == limit - 1 && names.size() <= 5 ? " <gray>und " : "<dark_gray>, ");
            }
            sb.append("<light_purple>").append(esc(names.get(i)));
        }
        if (names.size() > 5) {
            sb.append(" <gray>und <yellow>").append(names.size() - 5).append(" weitere");
        }
        return sb.toString();
    }

    private String formatDate(long epochMillis) {
        if (epochMillis <= 0L) {
            return "Unbekannt";
        }
        return Instant.ofEpochMilli(epochMillis).atZone(config.getZoneId()).format(DATE_FMT);
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ex) {
            return def;
        }
    }

    private static String clean(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("|", " ").replace("~", "-").replace(";;", ";").replace("\n", " ");
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("<", "\\<");
    }
}
