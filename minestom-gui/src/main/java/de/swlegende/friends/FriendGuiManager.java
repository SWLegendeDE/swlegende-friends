package de.swlegende.friends;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.minestom.server.MinecraftServer;
import net.minestom.server.component.DataComponents;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.PlayerSkin;
import net.minestom.server.event.GlobalEventHandler;
import net.minestom.server.event.entity.EntityAttackEvent;
import net.minestom.server.event.inventory.InventoryCloseEvent;
import net.minestom.server.event.inventory.InventoryPreClickEvent;
import net.minestom.server.event.item.ItemDropEvent;
import net.minestom.server.event.player.PlayerBlockPlaceEvent;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.event.player.PlayerPluginMessageEvent;
import net.minestom.server.event.player.PlayerSpawnEvent;
import net.minestom.server.event.player.PlayerUseItemEvent;
import net.minestom.server.event.player.PlayerUseItemOnBlockEvent;
import net.minestom.server.inventory.Inventory;
import net.minestom.server.inventory.InventoryType;
import net.minestom.server.inventory.click.Click;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.network.player.ResolvableProfile;
import net.minestom.server.tag.Tag;
import net.minestom.server.timer.TaskSchedule;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Minestom 26.3 Lobby Friend-System UI:
 * - Hotbar-Slot 8 (ganz rechts): Eigener Spielerkopf mit lila Namen "Friends"
 * - Rechtsklick auf Kopf -> 54-Slot Freundemenü (GommeHD-Stil mit Tabs, Köpfen, Sortierung & Einstellungen)
 * - Linksklick / Anhitten eines Spielers mit dem Friends-Kopf -> Sendet Freundschaftsanfrage!
 */
public final class FriendGuiManager {

    private static final String CHANNEL = "swlegende:friends";
    private static final int HOTBAR_SLOT = 8;
    private static final Tag<Byte> FRIEND_HEAD_TAG = Tag.Byte("swlegende_friends_item");
    private static final long INTERACT_COOLDOWN_MS = 600L;
    private static final long HIT_ADD_COOLDOWN_MS = 1500L;
    private static final MiniMessage MM = MiniMessage.miniMessage();

    private static final Map<UUID, MenuSession> ACTIVE_MENUS = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> LAST_OPEN_CLICK = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> LAST_HIT_ADD = new ConcurrentHashMap<>();

    private record EntryData(
            String uuid,
            String name,
            boolean online,
            String serverOrLastSeen,
            String statusText,
            String skinTextures,
            String skinSignature
    ) {
    }

    private record MenuSession(
            Inventory inventory,
            String viewType, // "MAIN" oder "FRIEND_OPTIONS"
            String tab,
            int page,
            int totalPages,
            String sort,
            Map<Integer, EntryData> slotEntries,
            EntryData selectedFriend
    ) {
    }

    private FriendGuiManager() {
    }

    public static void register() {
        GlobalEventHandler events = MinecraftServer.getGlobalEventHandler();

        // 1. Beim Join/Spawn den eigenen Spielerkopf ("Friends" in Lila) in Hotbar-Slot 8 geben
        events.addListener(PlayerSpawnEvent.class, event -> {
            Player player = event.getPlayer();
            giveFriendsHead(player);
            // Nach 1s erneut setzen, falls der Skin erst nach Join geladen wurde
            MinecraftServer.getSchedulerManager().scheduleTask(
                    () -> {
                        if (player.isOnline()) {
                            giveFriendsHead(player);
                        }
                    },
                    TaskSchedule.millis(1000L),
                    TaskSchedule.stop()
            );
        });

        // 2. Rechtsklick in die Luft mit dem Friends-Kopf -> Freundemenü öffnen
        events.addListener(PlayerUseItemEvent.class, event -> {
            if (!isFriendsHead(event.getItemStack())) {
                return;
            }
            event.setCancelled(true);
            requestOpenMenu(event.getPlayer(), "FRIENDS", 0, "ONLINE");
        });

        // 3. Rechtsklick auf Block mit dem Friends-Kopf -> Freundemenü öffnen
        events.addListener(PlayerUseItemOnBlockEvent.class, event -> {
            if (!isFriendsHead(event.getItemStack())) {
                return;
            }
            requestOpenMenu(event.getPlayer(), "FRIENDS", 0, "ONLINE");
        });

        // 3b. Platzieren des Friends-Kopfes verhindern
        events.addListener(PlayerBlockPlaceEvent.class, event -> {
            if (isFriendsHead(event.getPlayer().getItemInHand(event.getHand()))) {
                event.setCancelled(true);
            }
        });

        // 4. Spieler mit dem Friends-Kopf anhitten -> Freundschaftsanfrage senden!
        events.addListener(EntityAttackEvent.class, event -> {
            if (!(event.getEntity() instanceof Player attacker) || !(event.getTarget() instanceof Player target)) {
                return;
            }
            if (!isFriendsHead(attacker.getItemInMainHand())) {
                return;
            }
            long now = System.currentTimeMillis();
            Long last = LAST_HIT_ADD.get(attacker.getUuid());
            if (last != null && (now - last) < HIT_ADD_COOLDOWN_MS) {
                return;
            }
            LAST_HIT_ADD.put(attacker.getUuid(), now);

            String payload = "FRIEND:ADD|" + target.getUuid() + "|" + target.getUsername();
            attacker.sendPluginMessage(CHANNEL, payload.getBytes(StandardCharsets.UTF_8));
        });

        // 5. Drop-Schutz für das Friends-Item
        events.addListener(ItemDropEvent.class, event -> {
            if (isFriendsHead(event.getItemStack())) {
                event.setCancelled(true);
            }
        });

        // 6. Eingehende Menü-Daten von Velocity empfangen und GUI öffnen/aktualisieren
        events.addListener(PlayerPluginMessageEvent.class, event -> {
            String id = event.getIdentifier();
            if (id == null || !id.equalsIgnoreCase(CHANNEL)) {
                return;
            }
            String payload = event.getMessageString();
            if (payload != null && payload.startsWith("FRIEND:MENU_DATA|")) {
                handleMenuData(event.getPlayer(), payload);
            }
        });

        // 7. Klicks im Freundemenü & Schutz vor Verschieben des Hotbar-Items
        events.addListener(InventoryPreClickEvent.class, event -> {
            Player player = event.getPlayer();
            if (isFriendsHead(event.getClickedItem())) {
                event.setCancelled(true);
                return;
            }

            MenuSession session = ACTIVE_MENUS.get(player.getUuid());
            if (session == null || event.getInventory() != session.inventory()) {
                return;
            }
            event.setCancelled(true);
            handleMenuClick(player, session, event.getSlot(), event.getClick());
        });

        events.addListener(InventoryCloseEvent.class, event -> {
            MenuSession session = ACTIVE_MENUS.get(event.getPlayer().getUuid());
            if (session != null && event.getInventory() == session.inventory()) {
                ACTIVE_MENUS.remove(event.getPlayer().getUuid());
            }
        });

        events.addListener(PlayerDisconnectEvent.class, event -> {
            UUID u = event.getPlayer().getUuid();
            ACTIVE_MENUS.remove(u);
            LAST_OPEN_CLICK.remove(u);
            LAST_HIT_ADD.remove(u);
        });

        System.out.println("[SWLegende FriendsGUI] Minestom Freundemenü, Hotbar-Spielerkopf & Hit-to-Add aktiviert!");
    }

    private static void giveFriendsHead(Player player) {
        ItemStack head = buildPlayerHead(player.getSkin())
                .withCustomName(parseNoItalic("<gradient:#A855F7:#EC4899><bold>Friends</bold></gradient>"))
                .withLore(List.of(
                        parseNoItalic("<gray>Rechtsklick: <light_purple>Freundemenü öffnen"),
                        parseNoItalic("<gray>Spieler schlagen: <green>Freundschaftsanfrage senden")
                ))
                .withTag(FRIEND_HEAD_TAG, (byte) 1);
        player.getInventory().setItemStack(HOTBAR_SLOT, head);
    }

    private static boolean isFriendsHead(ItemStack item) {
        return item != null && !item.isAir() && item.hasTag(FRIEND_HEAD_TAG);
    }

    private static void requestOpenMenu(Player player, String tab, int page, String sort) {
        long now = System.currentTimeMillis();
        Long last = LAST_OPEN_CLICK.get(player.getUuid());
        if (last != null && (now - last) < INTERACT_COOLDOWN_MS) {
            return;
        }
        LAST_OPEN_CLICK.put(player.getUuid(), now);
        sendToVelocity(player, "FRIEND:OPEN_MENU|" + tab + "|" + page + "|" + sort);
    }

    private static void sendToVelocity(Player player, String payload) {
        player.sendPluginMessage(CHANNEL, payload.getBytes(StandardCharsets.UTF_8));
    }

    // -------------------------------------------------------------------------
    // Render 54-Slot Freundemenü / Anfragen / Einstellungen
    // -------------------------------------------------------------------------

    private static void handleMenuData(Player player, String payload) {
        // FRIEND:MENU_DATA|tab|page|totalPages|sort|onlineCount|totalFriends|openRequests|ownStatus|settingsBits|entriesEncoded
        String[] p = payload.split("\\|", 11);
        if (p.length < 10) {
            return;
        }
        String tab = p[1].trim().toUpperCase(Locale.ROOT);
        int page = parseInt(p[2], 0);
        int totalPages = Math.max(1, parseInt(p[3], 1));
        String sort = p[4].trim().toUpperCase(Locale.ROOT);
        int onlineCount = parseInt(p[5], 0);
        int totalFriends = parseInt(p[6], 0);
        int openRequests = parseInt(p[7], 0);
        String ownStatus = p[8].trim();
        String settingsBits = p[9].trim();
        String entriesEncoded = p.length >= 11 ? p[10] : "";

        String titleText = switch (tab) {
            case "REQUESTS" -> "<gradient:#A855F7:#EC4899><bold>Freundschaftsanfragen</bold></gradient>";
            case "SETTINGS" -> "<gradient:#A855F7:#EC4899><bold>Einstellungen</bold></gradient>";
            case "ONLINE" -> "<gradient:#A855F7:#EC4899><bold>Online-Freunde</bold></gradient>";
            default -> "<gradient:#A855F7:#EC4899><bold>Freundemenü</bold></gradient>";
        };

        Inventory inv = new Inventory(InventoryType.CHEST_6_ROW, parseNoItalic(titleText));

        // Top-Bar (Slots 0-8) & Divider (Slots 36-44)
        ItemStack glass = ItemStack.of(Material.GRAY_STAINED_GLASS_PANE).withCustomName(Component.empty());
        for (int i = 0; i < 9; i++) {
            inv.setItemStack(i, glass);
        }
        for (int i = 36; i < 45; i++) {
            inv.setItemStack(i, glass);
        }

        // Slot 4: Eigenes Profil (wie im Screenshot oben mittig)
        List<Component> selfLore = new ArrayList<>();
        selfLore.add(parseNoItalic("<gray>Online-Freunde: <green>" + onlineCount + "<dark_gray>/<yellow>" + totalFriends));
        selfLore.add(parseNoItalic("<gray>Offene Anfragen: <yellow>" + openRequests));
        if (!ownStatus.isEmpty()) {
            selfLore.add(Component.empty());
            selfLore.add(parseNoItalic("<gray>Dein Status: <light_purple>" + esc(ownStatus)));
        }
        inv.setItemStack(4, buildPlayerHead(player.getSkin())
                .withCustomName(parseNoItalic("<light_purple><bold>" + esc(player.getUsername()) + "</bold>"))
                .withLore(selfLore));

        // Slot 6: Trichter (Sortierung wechseln)
        String sortLabel = switch (sort) {
            case "ALPHA" -> "Alphabetisch (A-Z)";
            case "RECENT" -> "Zuletzt gesehen";
            default -> "Online zuerst";
        };
        inv.setItemStack(6, ItemStack.of(Material.HOPPER)
                .withCustomName(parseNoItalic("<yellow><bold>Sortierung</bold>"))
                .withLore(List.of(
                        parseNoItalic("<gray>Aktuell: <aqua>" + sortLabel),
                        Component.empty(),
                        parseNoItalic("<dark_gray>» <green>Klicke zum Wechseln")
                )));

        // Slot 7: Buch & Feder (Offene Anfragen)
        ItemStack reqBook = ItemStack.of(Material.WRITABLE_BOOK)
                .withCustomName(parseNoItalic("<gold><bold>Freundschaftsanfragen</bold> <dark_gray>(<yellow>" + openRequests + "<dark_gray>)"))
                .withLore(List.of(
                        parseNoItalic("<gray>Zeigt alle offenen Anfragen an"),
                        Component.empty(),
                        parseNoItalic("<dark_gray>» <green>Klicke zum Öffnen")
                ));
        if (openRequests > 0) {
            reqBook = reqBook.with(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        inv.setItemStack(7, reqBook);

        Map<Integer, EntryData> slotEntries = new HashMap<>();

        if ("SETTINGS".equals(tab)) {
            renderSettings(inv, settingsBits);
        } else {
            renderEntries(inv, tab, entriesEncoded, slotEntries);
        }

        // Bottom Navigation Bar (Slots 45-53 — wie in Screenshots 1, 3, 4!)
        for (int i = 45; i < 54; i++) {
            inv.setItemStack(i, glass);
        }

        // Slot 45: Eichenschild -> Freunde
        inv.setItemStack(45, navItem(
                Material.OAK_SIGN,
                "<light_purple><bold>Freunde</bold>",
                List.of(parseNoItalic("<gray>Alle Freunde anzeigen <dark_gray>(<green>" + onlineCount + "<dark_gray>/<yellow>" + totalFriends + "<dark_gray>)")),
                "FRIENDS".equals(tab)
        ));

        // Slot 46: Goldhelm -> Anfragen
        inv.setItemStack(46, navItem(
                Material.GOLDEN_HELMET,
                "<gold><bold>Anfragen</bold> <dark_gray>(<yellow>" + openRequests + "<dark_gray>)",
                List.of(parseNoItalic("<gray>Offene Freundschaftsanfragen verwalten")),
                "REQUESTS".equals(tab)
        ));

        // Slot 47: Eisenbrustplatte -> Status ändern
        inv.setItemStack(47, navItem(
                Material.IRON_CHESTPLATE,
                "<aqua><bold>Status ändern</bold>",
                List.of(
                        parseNoItalic("<gray>Aktuell: " + (ownStatus.isEmpty() ? "<dark_gray>Kein Status" : "<light_purple>" + esc(ownStatus))),
                        Component.empty(),
                        parseNoItalic("<dark_gray>» <green>Klicke für /friend status")
                ),
                false
        ));

        // Slot 48: Feuerwerksrakete -> Online-Freunde Filter
        inv.setItemStack(48, navItem(
                Material.FIREWORK_ROCKET,
                "<green><bold>Online-Freunde</bold>",
                List.of(parseNoItalic("<gray>Zeigt nur aktuell <green>online <gray>Freunde an")),
                "ONLINE".equals(tab)
        ));

        // Slot 49: Redstone-Verstärker -> Einstellungen (exakt wie Screenshot 3!)
        inv.setItemStack(49, navItem(
                Material.REPEATER,
                "<red><bold>Einstellungen</bold>",
                List.of(parseNoItalic("<gray>Hier gelangst du zu den Einstellungen")),
                "SETTINGS".equals(tab)
        ));

        // Slot 52 & 53: Seitenwechsel
        if (page > 0) {
            inv.setItemStack(52, ItemStack.of(Material.ARROW)
                    .withCustomName(parseNoItalic("<yellow><bold>← Vorherige Seite</bold>"))
                    .withLore(List.of(parseNoItalic("<gray>Seite <aqua>" + page + "<dark_gray>/<aqua>" + totalPages))));
        }
        if (page + 1 < totalPages) {
            inv.setItemStack(53, ItemStack.of(Material.ARROW)
                    .withCustomName(parseNoItalic("<yellow><bold>Nächste Seite →</bold>"))
                    .withLore(List.of(parseNoItalic("<gray>Seite <aqua>" + (page + 2) + "<dark_gray>/<aqua>" + totalPages))));
        }

        ACTIVE_MENUS.put(player.getUuid(), new MenuSession(inv, "MAIN", tab, page, totalPages, sort, slotEntries, null));
        player.openInventory(inv);
    }

    private static void renderEntries(Inventory inv, String tab, String entriesEncoded, Map<Integer, EntryData> slotEntries) {
        if (entriesEncoded == null || entriesEncoded.isBlank()) {
            String emptyTitle = "REQUESTS".equals(tab)
                    ? "<yellow><bold>Keine offenen Anfragen</bold>"
                    : "<yellow><bold>Keine Freunde gefunden</bold>";
            String emptySub = "REQUESTS".equals(tab)
                    ? "<gray>Aktuell hast du keine offenen Freundschaftsanfragen."
                    : "<gray>Hitte Spieler mit dem <light_purple>Friends-Kopf <gray>oder nutze <light_purple>/friend add <Spieler>";
            inv.setItemStack(22, ItemStack.of(Material.BARRIER)
                    .withCustomName(parseNoItalic(emptyTitle))
                    .withLore(List.of(parseNoItalic(emptySub))));
            return;
        }

        String[] rawEntries = entriesEncoded.split(";;");
        int slot = 9;
        for (String raw : rawEntries) {
            if (raw.isBlank() || slot >= 36) {
                continue;
            }
            String[] f = raw.split("~", 8);
            if (f.length < 4) {
                continue;
            }
            String uuid = f[0].trim();
            String name = f[1].trim();
            boolean online = "1".equals(f[2].trim());
            String serverOrSeen = f[3].trim();
            String statusText = f.length >= 6 ? f[5].trim() : "";
            String skinTex = f.length >= 7 ? f[6].trim() : "";
            String skinSig = f.length >= 8 ? f[7].trim() : "";

            EntryData entry = new EntryData(uuid, name, online, serverOrSeen, statusText, skinTex, skinSig);
            ItemStack item;

            if ("REQUESTS".equals(tab)) {
                item = buildHeadFromTextures(skinTex, skinSig)
                        .withCustomName(parseNoItalic("<light_purple><bold>" + esc(name) + "</bold>"))
                        .withLore(List.of(
                                parseNoItalic("<gray>Gesendet am: <yellow>" + esc(serverOrSeen)),
                                Component.empty(),
                                parseNoItalic("<green>Linksklick: <bold>Annehmen</bold>"),
                                parseNoItalic("<red>Rechtsklick: <bold>Ablehnen</bold>")
                        ));
            } else if (online) {
                List<Component> lore = new ArrayList<>();
                lore.add(parseNoItalic("<green>Online <gray>auf <yellow>" + esc(serverOrSeen)));
                if (!statusText.isEmpty()) {
                    lore.add(Component.empty());
                    lore.add(parseNoItalic("<gray>Status: <light_purple>" + esc(statusText)));
                }
                lore.add(Component.empty());
                lore.add(parseNoItalic("<dark_gray>» <aqua>Klicke für Optionen"));

                item = buildHeadFromTextures(skinTex, skinSig)
                        .withCustomName(parseNoItalic("<green>● <light_purple><bold>" + esc(name) + "</bold>"))
                        .withLore(lore);
            } else {
                List<Component> lore = new ArrayList<>();
                lore.add(parseNoItalic("<red>Offline"));
                lore.add(parseNoItalic("<gray>Zuletzt online: <yellow>" + esc(serverOrSeen)));
                if (!statusText.isEmpty()) {
                    lore.add(Component.empty());
                    lore.add(parseNoItalic("<gray>Status: <light_purple>" + esc(statusText)));
                }
                lore.add(Component.empty());
                lore.add(parseNoItalic("<dark_gray>» <aqua>Klicke für Optionen"));

                item = ItemStack.of(Material.SKELETON_SKULL)
                        .withCustomName(parseNoItalic("<red>● <gray>" + esc(name)))
                        .withLore(lore);
            }

            inv.setItemStack(slot, item);
            slotEntries.put(slot, entry);
            slot++;
        }
    }

    private static void renderSettings(Inventory inv, String bits) {
        boolean allowReq = bits.length() > 0 && bits.charAt(0) == '1';
        boolean allowJump = bits.length() > 1 && bits.charAt(1) == '1';
        boolean allowNotify = bits.length() > 2 && bits.charAt(2) == '1';
        boolean allowMsg = bits.length() > 3 && bits.charAt(3) == '1';

        placeSetting(inv, 10, Material.PAPER, "Freundschaftsanfragen", "Erlaubt anderen Spielern, dir Anfragen zu senden.", allowReq);
        placeSetting(inv, 12, Material.ENDER_PEARL, "Nachspringen erlauben", "Erlaubt Freunden, auf deinen Server nachzuspringen.", allowJump);
        placeSetting(inv, 14, Material.REDSTONE_TORCH, "Online-/Offline-Meldungen", "Zeigt Benachrichtigungen an, wenn Freunde joinen/leaven.", allowNotify);
        placeSetting(inv, 16, Material.WRITABLE_BOOK, "Private Nachrichten", "Erlaubt Freunden, dir per /msg zu schreiben.", allowMsg);
    }

    private static void placeSetting(Inventory inv, int topSlot, Material icon, String title, String desc, boolean enabled) {
        ItemStack iconItem = ItemStack.of(icon)
                .withCustomName(parseNoItalic("<gold><bold>" + title + "</bold>"))
                .withLore(List.of(
                        parseNoItalic("<gray>" + desc),
                        Component.empty(),
                        parseNoItalic("<gray>Status: " + (enabled ? "<green><bold>Aktiviert</bold>" : "<red><bold>Deaktiviert</bold>"))
                ));
        if (enabled) {
            iconItem = iconItem.with(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        inv.setItemStack(topSlot, iconItem);

        ItemStack toggleDye = ItemStack.of(enabled ? Material.LIME_DYE : Material.GRAY_DYE)
                .withCustomName(parseNoItalic(enabled ? "<green><bold>Aktiviert</bold>" : "<red><bold>Deaktiviert</bold>"))
                .withLore(List.of(parseNoItalic("<dark_gray>» <yellow>Klicke zum Umschalten")));
        inv.setItemStack(topSlot + 9, toggleDye);
    }

    private static void openFriendOptionsMenu(Player player, MenuSession parent, EntryData friend) {
        Inventory inv = new Inventory(
                InventoryType.CHEST_3_ROW,
                parseNoItalic("<gradient:#A855F7:#EC4899><bold>Freund</bold></gradient> <dark_gray>» <light_purple>" + esc(friend.name()))
        );
        ItemStack glass = ItemStack.of(Material.GRAY_STAINED_GLASS_PANE).withCustomName(Component.empty());
        for (int i = 0; i < 27; i++) {
            inv.setItemStack(i, glass);
        }

        // Slot 4: Kopf des Freundes
        inv.setItemStack(4, (friend.online() ? buildHeadFromTextures(friend.skinTextures(), friend.skinSignature()) : ItemStack.of(Material.SKELETON_SKULL))
                .withCustomName(parseNoItalic((friend.online() ? "<green>● <light_purple>" : "<red>● <gray>") + "<bold>" + esc(friend.name()) + "</bold>"))
                .withLore(List.of(parseNoItalic(friend.online()
                        ? "<green>Online <gray>auf <yellow>" + esc(friend.serverOrLastSeen())
                        : "<red>Offline <dark_gray>(" + esc(friend.serverOrLastSeen()) + ")"))));

        // Slot 11: Nachspringen
        inv.setItemStack(11, ItemStack.of(Material.ENDER_PEARL)
                .withCustomName(parseNoItalic("<aqua><bold>Nachspringen</bold>"))
                .withLore(List.of(parseNoItalic(friend.online()
                        ? "<gray>Springe direkt auf <yellow>" + esc(friend.serverOrLastSeen())
                        : "<red>Spieler ist derzeit offline"))));

        // Slot 13: Private Nachricht
        inv.setItemStack(13, ItemStack.of(Material.PAPER)
                .withCustomName(parseNoItalic("<green><bold>Nachricht schreiben</bold>"))
                .withLore(List.of(parseNoItalic("<gray>Bereitet <aqua>/msg " + esc(friend.name()) + " <gray>im Chat vor"))));

        // Slot 15: Freund entfernen
        inv.setItemStack(15, ItemStack.of(Material.BARRIER)
                .withCustomName(parseNoItalic("<red><bold>Freund entfernen</bold>"))
                .withLore(List.of(parseNoItalic("<gray>Entfernt <light_purple>" + esc(friend.name()) + " <gray>aus deiner Freundesliste"))));

        // Slot 22: Zurück
        inv.setItemStack(22, ItemStack.of(Material.ARROW)
                .withCustomName(parseNoItalic("<yellow><bold>← Zurück zum Freundemenü</bold>")));

        ACTIVE_MENUS.put(player.getUuid(), new MenuSession(
                inv, "FRIEND_OPTIONS", parent.tab(), parent.page(), parent.totalPages(), parent.sort(), Map.of(), friend
        ));
        player.openInventory(inv);
    }

    private static void handleMenuClick(Player player, MenuSession session, int slot, Click click) {
        if ("FRIEND_OPTIONS".equals(session.viewType())) {
            EntryData f = session.selectedFriend();
            if (f == null) {
                return;
            }
            if (slot == 11) {
                player.closeInventory();
                sendToVelocity(player, "FRIEND:JUMP|" + f.uuid() + "|" + f.name());
            } else if (slot == 13) {
                player.closeInventory();
                sendToVelocity(player, "FRIEND:MSG_HINT|" + f.name());
            } else if (slot == 15) {
                sendToVelocity(player, "FRIEND:REMOVE|" + f.uuid() + "|" + f.name());
            } else if (slot == 22) {
                sendToVelocity(player, "FRIEND:OPEN_MENU|" + session.tab() + "|" + session.page() + "|" + session.sort());
            }
            return;
        }

        // Top-Bar Aktionen
        if (slot == 6) {
            String nextSort = switch (session.sort()) {
                case "ONLINE" -> "ALPHA";
                case "ALPHA" -> "RECENT";
                default -> "ONLINE";
            };
            sendToVelocity(player, "FRIEND:OPEN_MENU|" + session.tab() + "|0|" + nextSort);
            return;
        }
        if (slot == 7) {
            sendToVelocity(player, "FRIEND:OPEN_MENU|REQUESTS|0|" + session.sort());
            return;
        }

        // Bottom Navigation Bar
        if (slot == 45) {
            sendToVelocity(player, "FRIEND:OPEN_MENU|FRIENDS|0|" + session.sort());
            return;
        }
        if (slot == 46) {
            sendToVelocity(player, "FRIEND:OPEN_MENU|REQUESTS|0|" + session.sort());
            return;
        }
        if (slot == 47) {
            player.closeInventory();
            sendToVelocity(player, "FRIEND:STATUS_HINT");
            return;
        }
        if (slot == 48) {
            sendToVelocity(player, "FRIEND:OPEN_MENU|ONLINE|0|" + session.sort());
            return;
        }
        if (slot == 49) {
            sendToVelocity(player, "FRIEND:OPEN_MENU|SETTINGS|0|" + session.sort());
            return;
        }
        if (slot == 52 && session.page() > 0) {
            sendToVelocity(player, "FRIEND:OPEN_MENU|" + session.tab() + "|" + (session.page() - 1) + "|" + session.sort());
            return;
        }
        if (slot == 53 && session.page() + 1 < session.totalPages()) {
            sendToVelocity(player, "FRIEND:OPEN_MENU|" + session.tab() + "|" + (session.page() + 1) + "|" + session.sort());
            return;
        }

        // Einstellungen-Klicks
        if ("SETTINGS".equals(session.tab())) {
            if (slot == 10 || slot == 19) {
                sendToVelocity(player, "FRIEND:TOGGLE|requests|" + session.sort());
            } else if (slot == 12 || slot == 21) {
                sendToVelocity(player, "FRIEND:TOGGLE|jump|" + session.sort());
            } else if (slot == 14 || slot == 23) {
                sendToVelocity(player, "FRIEND:TOGGLE|notify|" + session.sort());
            } else if (slot == 16 || slot == 25) {
                sendToVelocity(player, "FRIEND:TOGGLE|msg|" + session.sort());
            }
            return;
        }

        // Klick auf Freund oder Anfrage (Slots 9-35)
        EntryData clicked = session.slotEntries().get(slot);
        if (clicked == null) {
            return;
        }
        if ("REQUESTS".equals(session.tab())) {
            boolean isRightClick = click instanceof Click.Right;
            if (isRightClick) {
                sendToVelocity(player, "FRIEND:DENY|" + clicked.uuid() + "|" + clicked.name() + "|" + session.sort());
            } else {
                sendToVelocity(player, "FRIEND:ACCEPT|" + clicked.uuid() + "|" + clicked.name() + "|" + session.sort());
            }
        } else {
            openFriendOptionsMenu(player, session, clicked);
        }
    }

    // -------------------------------------------------------------------------
    // Item & Component Helpers
    // -------------------------------------------------------------------------

    private static ItemStack navItem(Material mat, String title, List<Component> lore, boolean active) {
        ItemStack item = ItemStack.of(mat)
                .withCustomName(parseNoItalic(title))
                .withLore(lore);
        if (active) {
            item = item.with(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        return item;
    }

    private static ItemStack buildPlayerHead(PlayerSkin skin) {
        ItemStack base = ItemStack.of(Material.PLAYER_HEAD);
        if (skin != null) {
            return base.with(DataComponents.PROFILE, new ResolvableProfile(skin));
        }
        return base;
    }

    private static ItemStack buildHeadFromTextures(String textures, String signature) {
        if (textures != null && !textures.isBlank()) {
            return buildPlayerHead(new PlayerSkin(textures, signature != null ? signature : ""));
        }
        return ItemStack.of(Material.PLAYER_HEAD);
    }

    private static Component parseNoItalic(String mmStr) {
        return MM.deserialize(mmStr).decoration(TextDecoration.ITALIC, false);
    }

    private static int parseInt(String raw, int def) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (Exception ex) {
            return def;
        }
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("<", "\\<");
    }
}
