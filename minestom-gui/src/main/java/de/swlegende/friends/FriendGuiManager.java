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
import net.minestom.server.event.player.PlayerPacketEvent;
import net.minestom.server.event.player.PlayerPluginMessageEvent;
import net.minestom.server.event.player.PlayerSpawnEvent;
import net.minestom.server.event.player.PlayerUseItemEvent;
import net.minestom.server.event.player.PlayerUseItemOnBlockEvent;
import net.minestom.server.inventory.Inventory;
import net.minestom.server.inventory.InventoryType;
import net.minestom.server.inventory.click.Click;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.network.packet.client.play.ClientNameItemPacket;
import net.minestom.server.network.player.ResolvableProfile;
import net.minestom.server.tag.Tag;
import net.minestom.server.timer.TaskSchedule;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Minestom 26.3 Lobby Friend-System UI:
 * - Hotbar-Slot 8 (ganz rechts): Eigener Spielerkopf im SWLegende-Stil ("» ꜰʀɪᴇɴᴅs")
 * - Rechtsklick auf Kopf -> 54-Slot Freundemenü (Tabs, Köpfe, Sortierung, Amboss-Status-Editor & Einstellungen)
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
    private static final Map<UUID, AnvilSession> ACTIVE_ANVILS = new ConcurrentHashMap<>();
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
            String ownStatusEncoded,
            int maxStatusLines,
            Map<Integer, EntryData> slotEntries,
            EntryData selectedFriend
    ) {
    }

    private static final class AnvilSession {
        final Inventory inventory;
        final int lineNumber;
        volatile String currentText;

        AnvilSession(Inventory inventory, int lineNumber, String initialText) {
            this.inventory = inventory;
            this.lineNumber = lineNumber;
            this.currentText = initialText != null ? initialText : "";
        }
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

        // 7. Amboss-Texteingabe (Status-Editor) live empfangen
        events.addListener(PlayerPacketEvent.class, event -> {
            if (!(event.getPacket() instanceof ClientNameItemPacket packet)) {
                return;
            }
            Player player = event.getPlayer();
            AnvilSession anvil = ACTIVE_ANVILS.get(player.getUuid());
            if (anvil == null) {
                return;
            }
            String typed = packet.itemName() != null ? packet.itemName() : "";
            anvil.currentText = typed;
            updateAnvilResultItem(anvil);
        });

        // 8. Klicks im Freundemenü, Amboss-Status-Editor & Schutz vor Verschieben des Hotbar-Items
        events.addListener(InventoryPreClickEvent.class, event -> {
            Player player = event.getPlayer();
            if (isFriendsHead(event.getClickedItem())) {
                event.setCancelled(true);
                return;
            }

            AnvilSession anvil = ACTIVE_ANVILS.get(player.getUuid());
            if (anvil != null && event.getInventory() == anvil.inventory) {
                event.setCancelled(true);
                if (event.getSlot() == 2) {
                    ACTIVE_ANVILS.remove(player.getUuid());
                    player.closeInventory();
                    resyncExperience(player);
                    String safeText = anvil.currentText != null ? anvil.currentText.replace("|", " ").trim() : "";
                    sendToVelocity(player, "FRIEND:SET_STATUS_LINE|" + anvil.lineNumber + "|" + safeText);
                }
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
            UUID u = event.getPlayer().getUuid();
            MenuSession session = ACTIVE_MENUS.get(u);
            if (session != null && event.getInventory() == session.inventory()) {
                ACTIVE_MENUS.remove(u);
            }
            AnvilSession anvil = ACTIVE_ANVILS.get(u);
            if (anvil != null && event.getInventory() == anvil.inventory) {
                ACTIVE_ANVILS.remove(u);
                resyncExperience(event.getPlayer());
            }
        });

        events.addListener(PlayerDisconnectEvent.class, event -> {
            UUID u = event.getPlayer().getUuid();
            ACTIVE_MENUS.remove(u);
            ACTIVE_ANVILS.remove(u);
            LAST_OPEN_CLICK.remove(u);
            LAST_HIT_ADD.remove(u);
        });

        PlayerHiderManager.register();
        DoubleJumpManager.register();
        System.out.println("[SWLegende FriendsGUI] Minestom Freundemenü, Hotbar-Spielerkopf, Amboss-Status & Hit-to-Add aktiviert!");
    }

    private static void giveFriendsHead(Player player) {
        ItemStack head = buildPlayerHead(player.getSkin())
                .withCustomName(parseNoItalic("<dark_gray>» </dark_gray><gradient:#A855F7:#EC4899>ꜰʀɪᴇɴᴅs</gradient>"))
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

    /**
     * Der Minecraft-Client zieht beim Amboss-Umbenennen lokal 1 XP-Level ab.
     * Da serverseitig noch 2026 steht, würde ein einfaches setLevel(2026) kein Paket senden.
     * Durch kurzes Umschalten + verzögerten Resync bleibt das XP-Level dauerhaft synchron auf 2026.
     */
    private static void resyncExperience(Player player) {
        Runnable sync = () -> {
            if (!player.isOnline()) {
                return;
            }
            int level = player.getLevel();
            float exp = player.getExp();
            player.setLevel(Math.max(0, level - 1));
            player.setLevel(level);
            player.setExp(exp);
        };
        sync.run();
        MinecraftServer.getSchedulerManager().scheduleTask(
                sync,
                TaskSchedule.tick(2),
                TaskSchedule.stop()
        );
    }

    // -------------------------------------------------------------------------
    // Render 54-Slot Freundemenü / Anfragen / Einstellungen
    // -------------------------------------------------------------------------

    private static void handleMenuData(Player player, String payload) {
        // FRIEND:MENU_DATA|tab|page|totalPages|sort|onlineCount|totalFriends|openRequests|ownStatusEncoded|settingsBits|maxStatusLines|entriesEncoded
        String[] p = payload.split("\\|", 12);
        if (p.length < 11) {
            return;
        }
        String tab = p[1].trim().toUpperCase(Locale.ROOT);
        int page = parseInt(p[2], 0);
        int totalPages = Math.max(1, parseInt(p[3], 1));
        String sort = p[4].trim().toUpperCase(Locale.ROOT);
        int onlineCount = parseInt(p[5], 0);
        int totalFriends = parseInt(p[6], 0);
        int openRequests = parseInt(p[7], 0);
        String ownStatusEncoded = p[8].trim();
        String settingsBits = p[9].trim();
        int maxStatusLines = Math.max(1, Math.min(3, parseInt(p[10], 1)));
        String entriesEncoded = p.length >= 12 ? p[11] : "";

        String titleText = switch (tab) {
            case "REQUESTS" -> "<gradient:#A855F7:#EC4899><bold>Freundschaftsanfragen</bold></gradient>";
            case "SETTINGS" -> "<gradient:#A855F7:#EC4899><bold>Einstellungen</bold></gradient>";
            case "STATUS" -> "<gradient:#A855F7:#EC4899><bold>Status bearbeiten</bold></gradient>";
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
        appendStatusLore(selfLore, ownStatusEncoded, "Dein Status");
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
        } else if ("STATUS".equals(tab)) {
            renderStatusTab(inv, player, ownStatusEncoded, maxStatusLines);
        } else {
            renderEntries(inv, tab, entriesEncoded, slotEntries);
        }

        // Bottom Navigation Bar (Slots 45-53)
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

        // Slot 47: Eisenbrustplatte -> Status ändern (öffnet Status-Zeilen-Menü + Amboss!)
        List<Component> statusBtnLore = new ArrayList<>();
        statusBtnLore.add(parseNoItalic("<gray>Freigeschaltete Zeilen: <yellow>" + maxStatusLines + "<dark_gray>/<yellow>3"));
        appendStatusLore(statusBtnLore, ownStatusEncoded, "Aktueller Status");
        statusBtnLore.add(Component.empty());
        statusBtnLore.add(parseNoItalic("<dark_gray>» <green>Klicke zum Bearbeiten"));
        inv.setItemStack(47, navItem(
                Material.IRON_CHESTPLATE,
                "<aqua><bold>Status ändern</bold>",
                statusBtnLore,
                "STATUS".equals(tab)
        ));

        // Slot 48: Feuerwerksrakete -> Online-Freunde Filter
        inv.setItemStack(48, navItem(
                Material.FIREWORK_ROCKET,
                "<green><bold>Online-Freunde</bold>",
                List.of(parseNoItalic("<gray>Zeigt nur aktuell <green>online <gray>Freunde an")),
                "ONLINE".equals(tab)
        ));

        // Slot 49: Redstone-Verstärker -> Einstellungen
        inv.setItemStack(49, navItem(
                Material.REPEATER,
                "<red><bold>Einstellungen</bold>",
                List.of(parseNoItalic("<gray>Hier gelangst du zu den Einstellungen")),
                "SETTINGS".equals(tab)
        ));

        // Slot 52 & 53: Seitenwechsel (Custom Resource Pack Pfeile)
        if (page > 0) {
            inv.setItemStack(52, ItemStack.of(Material.PAPER)
                    .with(DataComponents.ITEM_MODEL, "swlegende:back_arrow")
                    .withCustomName(parseNoItalic("<light_purple><bold>← Vorherige Seite</bold>"))
                    .withLore(List.of(parseNoItalic("<gray>Seite <aqua>" + page + "<dark_gray>/<aqua>" + totalPages))));
        }
        if (page + 1 < totalPages) {
            inv.setItemStack(53, ItemStack.of(Material.PAPER)
                    .with(DataComponents.ITEM_MODEL, "swlegende:next_arrow")
                    .withCustomName(parseNoItalic("<light_purple><bold>Nächste Seite →</bold>"))
                    .withLore(List.of(parseNoItalic("<gray>Seite <aqua>" + (page + 2) + "<dark_gray>/<aqua>" + totalPages))));
        }

        ACTIVE_MENUS.put(player.getUuid(), new MenuSession(
                inv, "MAIN", tab, page, totalPages, sort, ownStatusEncoded, maxStatusLines, slotEntries, null
        ));
        player.openInventory(inv);
    }

    private static void renderStatusTab(Inventory inv, Player player, String ownStatusEncoded, int maxStatusLines) {
        String[] lines = decodeStatusLines(ownStatusEncoded);

        // Zeile 1 (Slot 11) - immer freigeschaltet
        inv.setItemStack(11, buildStatusLineItem(1, lines[0], true, ""));

        // Zeile 2 (Slot 13) - ab Monster-Rang
        inv.setItemStack(13, buildStatusLineItem(2, lines[1], maxStatusLines >= 2, "<gradient:#39ff14:#127500>Monster</gradient>"));

        // Zeile 3 (Slot 15) - ab Monster+-Rang
        inv.setItemStack(15, buildStatusLineItem(3, lines[2], maxStatusLines >= 3, "<gradient:#39ff14:#00e5ff>Monster+</gradient>"));

        // Slot 29: Farbcodes-Hilfe
        inv.setItemStack(29, ItemStack.of(Material.BOOK)
                .withCustomName(parseNoItalic("<yellow><bold>Farbcodes</bold>"))
                .withLore(List.of(
                        parseNoItalic("<gray>Nutze <yellow>& <gray>im Amboss für Farben:"),
                        parseNoItalic("<dark_red>&4 Dunkelrot  <red>&c Rot  <gold>&6 Gold"),
                        parseNoItalic("<yellow>&e Gelb  <green>&a Grün  <aqua>&b Aqua"),
                        parseNoItalic("<light_purple>&d Lila  <dark_purple>&5 Dunkellila  <blue>&9 Blau"),
                        parseNoItalic("<gray><bold>&l Fett</bold>  <italic>&o Kursiv</italic>  <underlined>&n Unterstrichen</underlined>"),
                        Component.empty(),
                        parseNoItalic("<gray>Beispiel: <dark_red><bold>&4&lSWLegende")
                )));

        // Slot 31: Live-Vorschau des eigenen Status
        List<Component> previewLore = new ArrayList<>();
        boolean anySet = false;
        for (int i = 0; i < 3; i++) {
            if (!lines[i].isBlank()) {
                previewLore.add(parseNoItalic(legacyToMiniMessage(lines[i])));
                anySet = true;
            }
        }
        if (!anySet) {
            previewLore.add(parseNoItalic("<dark_gray>Kein Status gesetzt"));
        }
        inv.setItemStack(31, buildPlayerHead(player.getSkin())
                .withCustomName(parseNoItalic("<light_purple><bold>Status-Vorschau</bold>"))
                .withLore(previewLore));

        // Slot 33: Kompletten Status zurücksetzen
        inv.setItemStack(33, ItemStack.of(Material.BARRIER)
                .withCustomName(parseNoItalic("<red><bold>Status zurücksetzen</bold>"))
                .withLore(List.of(
                        parseNoItalic("<gray>Löscht alle deine Status-Zeilen"),
                        Component.empty(),
                        parseNoItalic("<dark_gray>» <red>Klicke zum Löschen")
                )));
    }

    private static ItemStack buildStatusLineItem(int lineNum, String currentRaw, boolean unlocked, String requiredRankMm) {
        if (!unlocked) {
            return ItemStack.of(Material.GRAY_DYE)
                    .withCustomName(parseNoItalic("<red><bold>Zeile " + lineNum + "</bold> <dark_gray>(Gesperrt)"))
                    .withLore(List.of(
                            parseNoItalic("<gray>Diese Status-Zeile ist gesperrt."),
                            parseNoItalic("<gray>Benötigt den " + requiredRankMm + "<gray>-Rang!")
                    ));
        }

        List<Component> lore = new ArrayList<>();
        if (currentRaw == null || currentRaw.isBlank()) {
            lore.add(parseNoItalic("<gray>Aktuell: <dark_gray>Nicht gesetzt"));
        } else {
            lore.add(parseNoItalic("<gray>Aktuell: " + legacyToMiniMessage(currentRaw)));
        }
        lore.add(Component.empty());
        lore.add(parseNoItalic("<green>Linksklick: <gray>Im Amboss bearbeiten"));
        lore.add(parseNoItalic("<red>Rechtsklick: <gray>Zeile löschen"));
        lore.add(parseNoItalic("<dark_gray>Farbcodes erlaubt (z.B. <yellow>&4&lText<dark_gray>)"));

        ItemStack item = ItemStack.of(Material.PAPER)
                .withCustomName(parseNoItalic("<light_purple><bold>Zeile " + lineNum + "</bold>"))
                .withLore(lore);
        if (currentRaw != null && !currentRaw.isBlank()) {
            item = item.with(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        return item;
    }

    private static void openStatusAnvil(Player player, int lineNumber, String currentRaw) {
        Inventory anvilInv = new Inventory(
                InventoryType.ANVIL,
                parseNoItalic("<gradient:#A855F7:#EC4899><bold>Status Zeile " + lineNumber + "</bold></gradient>")
        );
        String initial = (currentRaw != null && !currentRaw.isBlank()) ? currentRaw : "";
        ItemStack inputPaper = ItemStack.of(Material.PAPER)
                .withCustomName(Component.text(initial.isEmpty() ? " " : initial))
                .withLore(List.of(
                        parseNoItalic("<gray>Benenne dieses Papier oben um!"),
                        parseNoItalic("<gray>Farbcodes: <yellow>&4&lBeispiel"),
                        parseNoItalic("<green>Klicke danach rechts auf das Papier!")
                ));
        anvilInv.setItemStack(0, inputPaper);

        AnvilSession session = new AnvilSession(anvilInv, lineNumber, initial);
        updateAnvilResultItem(session);

        ACTIVE_MENUS.remove(player.getUuid());
        ACTIVE_ANVILS.put(player.getUuid(), session);
        player.openInventory(anvilInv);
    }

    private static void updateAnvilResultItem(AnvilSession anvil) {
        String raw = anvil.currentText != null ? anvil.currentText.trim() : "";
        List<Component> lore = new ArrayList<>();
        if (raw.isEmpty()) {
            lore.add(parseNoItalic("<gray>Vorschau: <dark_gray>Leer (löscht Zeile)"));
        } else {
            lore.add(parseNoItalic("<gray>Vorschau: " + legacyToMiniMessage(raw)));
        }
        lore.add(Component.empty());
        lore.add(parseNoItalic("<green><bold>» Klicke zum Speichern!</bold>"));

        ItemStack resultPaper = ItemStack.of(Material.PAPER)
                .withCustomName(raw.isEmpty()
                        ? parseNoItalic("<yellow><bold>Zeile " + anvil.lineNumber + " speichern</bold>")
                        : parseNoItalic(legacyToMiniMessage(raw)))
                .withLore(lore)
                .with(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        anvil.inventory.setItemStack(2, resultPaper);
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
                appendStatusLore(lore, statusText, "Status");
                lore.add(Component.empty());
                lore.add(parseNoItalic("<dark_gray>» <aqua>Klicke für Optionen"));

                item = buildHeadFromTextures(skinTex, skinSig)
                        .withCustomName(parseNoItalic("<green>● <light_purple><bold>" + esc(name) + "</bold>"))
                        .withLore(lore);
            } else {
                List<Component> lore = new ArrayList<>();
                lore.add(parseNoItalic("<red>Offline"));
                lore.add(parseNoItalic("<gray>Zuletzt online: <yellow>" + esc(serverOrSeen)));
                appendStatusLore(lore, statusText, "Status");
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
        List<Component> headLore = new ArrayList<>();
        headLore.add(parseNoItalic(friend.online()
                ? "<green>Online <gray>auf <yellow>" + esc(friend.serverOrLastSeen())
                : "<red>Offline <dark_gray>(" + esc(friend.serverOrLastSeen()) + ")"));
        appendStatusLore(headLore, friend.statusText(), "Status");
        inv.setItemStack(4, (friend.online() ? buildHeadFromTextures(friend.skinTextures(), friend.skinSignature()) : ItemStack.of(Material.SKELETON_SKULL))
                .withCustomName(parseNoItalic((friend.online() ? "<green>● <light_purple>" : "<red>● <gray>") + "<bold>" + esc(friend.name()) + "</bold>"))
                .withLore(headLore));

        // Slot 11: Nachspringen
        inv.setItemStack(11, ItemStack.of(Material.ENDER_PEARL)
                .withCustomName(parseNoItalic("<aqua><bold>Nachspringen</bold>"))
                .withLore(List.of(parseNoItalic(friend.online()
                        ? "<gray>Springe direkt auf <yellow>" + esc(friend.serverOrLastSeen())
                        : "<red>Spieler ist derzeit offline"))));

        // Slot 15: Freund entfernen
        inv.setItemStack(15, ItemStack.of(Material.BARRIER)
                .withCustomName(parseNoItalic("<red><bold>Freund entfernen</bold>"))
                .withLore(List.of(parseNoItalic("<gray>Entfernt <light_purple>" + esc(friend.name()) + " <gray>aus deiner Freundesliste"))));

        // Slot 22: Zurück (Custom Resource Pack Pfeil)
        inv.setItemStack(22, ItemStack.of(Material.PAPER)
                .with(DataComponents.ITEM_MODEL, "swlegende:back_arrow")
                .withCustomName(parseNoItalic("<light_purple><bold>← Zurück zum Freundemenü</bold>")));

        ACTIVE_MENUS.put(player.getUuid(), new MenuSession(
                inv, "FRIEND_OPTIONS", parent.tab(), parent.page(), parent.totalPages(), parent.sort(),
                parent.ownStatusEncoded(), parent.maxStatusLines(), Map.of(), friend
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
            sendToVelocity(player, "FRIEND:OPEN_MENU|STATUS|0|" + session.sort());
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

        // Status-Tab Klicks (Zeile 1, Zeile 2, Zeile 3, Löschen)
        if ("STATUS".equals(session.tab())) {
            String[] lines = decodeStatusLines(session.ownStatusEncoded());
            boolean isRightClick = click instanceof Click.Right;
            if (slot == 11) {
                if (isRightClick) {
                    sendToVelocity(player, "FRIEND:SET_STATUS_LINE|1|");
                } else {
                    openStatusAnvil(player, 1, lines[0]);
                }
            } else if (slot == 13) {
                if (session.maxStatusLines() >= 2) {
                    if (isRightClick) {
                        sendToVelocity(player, "FRIEND:SET_STATUS_LINE|2|");
                    } else {
                        openStatusAnvil(player, 2, lines[1]);
                    }
                }
            } else if (slot == 15) {
                if (session.maxStatusLines() >= 3) {
                    if (isRightClick) {
                        sendToVelocity(player, "FRIEND:SET_STATUS_LINE|3|");
                    } else {
                        openStatusAnvil(player, 3, lines[2]);
                    }
                }
            } else if (slot == 33) {
                sendToVelocity(player, "FRIEND:CLEAR_STATUS");
            }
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

    private static void appendStatusLore(List<Component> lore, String encodedStatus, String header) {
        String[] lines = decodeStatusLines(encodedStatus);
        List<String> nonEmpty = new ArrayList<>();
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                nonEmpty.add(line);
            }
        }
        if (nonEmpty.isEmpty()) {
            return;
        }
        lore.add(Component.empty());
        if (nonEmpty.size() == 1) {
            lore.add(parseNoItalic("<gray>" + header + ": " + legacyToMiniMessage(nonEmpty.get(0))));
        } else {
            lore.add(parseNoItalic("<gray>" + header + ":"));
            for (String line : nonEmpty) {
                lore.add(parseNoItalic(" <dark_gray>» " + legacyToMiniMessage(line)));
            }
        }
    }

    private static String[] decodeStatusLines(String encoded) {
        String[] res = new String[]{"", "", ""};
        if (encoded == null || encoded.isBlank()) {
            return res;
        }
        String[] parts = encoded.split("%%NL%%", -1);
        for (int i = 0; i < Math.min(3, parts.length); i++) {
            res[i] = parts[i] != null ? parts[i] : "";
        }
        return res;
    }

    private static String legacyToMiniMessage(String input) {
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
