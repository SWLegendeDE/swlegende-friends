package de.swlegende.friends;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.minestom.server.MinecraftServer;
import net.minestom.server.component.DataComponents;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.Player;
import net.minestom.server.event.GlobalEventHandler;
import net.minestom.server.event.inventory.InventoryPreClickEvent;
import net.minestom.server.event.item.ItemDropEvent;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.event.player.PlayerSpawnEvent;
import net.minestom.server.event.player.PlayerUseItemEvent;
import net.minestom.server.event.player.PlayerUseItemOnBlockEvent;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.scoreboard.Team;
import net.minestom.server.tag.Tag;
import net.minestom.server.timer.TaskSchedule;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Minestom 26.3 Lobby Player-Hider ("Hide All") in Hotbar-Slot 2 (0-basiert: Slot 1):
 * - ALL  (swlegende:hide_all_visible): Person normal (grün)  -> Alle Spieler sichtbar
 * - VIPS (swlegende:hide_all_vips):    Person lila + Krone   -> Nur VIPs / Monster / Team sichtbar
 * - NONE (swlegende:hide_all_none):    Person rot + Strich   -> Keine Spieler sichtbar
 */
public final class PlayerHiderManager {

    private static final int HOTBAR_SLOT = 1; // 2. Hotbar-Slot
    private static final Tag<Byte> HIDER_TAG = Tag.Byte("swlegende_hider_item");
    private static final long COOLDOWN_MS = 500L;
    private static final MiniMessage MM = MiniMessage.miniMessage();

    private enum HideMode {
        ALL,
        VIPS,
        NONE;

        HideMode next() {
            return switch (this) {
                case ALL -> VIPS;
                case VIPS -> NONE;
                case NONE -> ALL;
            };
        }
    }

    private static final Map<UUID, HideMode> MODES = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> LAST_CLICK = new ConcurrentHashMap<>();

    private PlayerHiderManager() {
    }

    public static void register() {
        GlobalEventHandler events = MinecraftServer.getGlobalEventHandler();

        events.addListener(PlayerSpawnEvent.class, event -> {
            Player player = event.getPlayer();
            HideMode mode = MODES.computeIfAbsent(player.getUuid(), ignored -> HideMode.ALL);
            giveHiderItem(player, mode);
            applyViewerRule(player, mode);
            // Kurz nach Spawn nochmal sichern, falls Lobby-Init die Hotbar überschreibt
            MinecraftServer.getSchedulerManager().scheduleTask(
                    () -> {
                        if (player.isOnline()) {
                            HideMode cur = MODES.getOrDefault(player.getUuid(), HideMode.ALL);
                            giveHiderItem(player, cur);
                            applyViewerRule(player, cur);
                        }
                    },
                    TaskSchedule.millis(750L),
                    TaskSchedule.stop()
            );
        });

        events.addListener(PlayerUseItemEvent.class, event -> {
            if (!isHiderItem(event.getItemStack())) {
                return;
            }
            event.setCancelled(true);
            cycleMode(event.getPlayer());
        });

        events.addListener(PlayerUseItemOnBlockEvent.class, event -> {
            if (!isHiderItem(event.getItemStack())) {
                return;
            }
            cycleMode(event.getPlayer());
        });

        events.addListener(ItemDropEvent.class, event -> {
            if (isHiderItem(event.getItemStack())) {
                event.setCancelled(true);
            }
        });

        events.addListener(InventoryPreClickEvent.class, event -> {
            if (isHiderItem(event.getClickedItem())) {
                event.setCancelled(true);
            }
        });

        events.addListener(PlayerDisconnectEvent.class, event -> {
            UUID u = event.getPlayer().getUuid();
            MODES.remove(u);
            LAST_CLICK.remove(u);
        });

        System.out.println("[SWLegende PlayerHider] Hide-All Item (Slot 2) mit Custom Resource Pack Icons aktiviert!");
    }

    private static void cycleMode(Player player) {
        long now = System.currentTimeMillis();
        Long last = LAST_CLICK.get(player.getUuid());
        if (last != null && (now - last) < COOLDOWN_MS) {
            return;
        }
        LAST_CLICK.put(player.getUuid(), now);

        HideMode next = MODES.getOrDefault(player.getUuid(), HideMode.ALL).next();
        MODES.put(player.getUuid(), next);
        giveHiderItem(player, next);
        applyViewerRule(player, next);

        switch (next) {
            case ALL -> player.sendMessage(MM.deserialize(
                    "<gradient:#22C55E:#4ADE80><bold>Sichtbarkeit</bold></gradient> <dark_gray>» <gray>Es werden nun <green><bold>alle Spieler</bold> <gray>angezeigt."
            ));
            case VIPS -> player.sendMessage(MM.deserialize(
                    "<gradient:#A855F7:#FACC15><bold>Sichtbarkeit</bold></gradient> <dark_gray>» <gray>Es werden nun <light_purple><bold>nur VIPs & Team</bold> <gray>angezeigt."
            ));
            case NONE -> player.sendMessage(MM.deserialize(
                    "<gradient:#EF4444:#F87171><bold>Sichtbarkeit</bold></gradient> <dark_gray>» <gray>Es werden nun <red><bold>keine Spieler</bold> <gray>mehr angezeigt."
            ));
        }
    }

    private static void applyViewerRule(Player viewer, HideMode mode) {
        viewer.updateViewerRule(entity -> canSee(viewer, entity, mode));
    }

    private static boolean canSee(Player viewer, Entity target, HideMode mode) {
        if (target == viewer) {
            return true;
        }
        Player targetPlayer = null;
        if (target instanceof Player p) {
            targetPlayer = p;
        } else if (target.getVehicle() instanceof Player vehiclePlayer) {
            // Auch Nametag-TextDisplays von versteckten Spielern ausblenden
            targetPlayer = vehiclePlayer;
        }
        if (targetPlayer == null || targetPlayer == viewer) {
            return true;
        }
        return switch (mode) {
            case ALL -> true;
            case NONE -> false;
            case VIPS -> isVipOrStaff(targetPlayer);
        };
    }

    /**
     * Erkennt VIP-, Monster-, Monster+- und Team-Spieler anhand ihres Tablist-Team-Sortierpräfixes
     * (Standardspieler nutzen 9998/9999; höhere Ränge haben kleinere Nummern < 9990).
     */
    private static boolean isVipOrStaff(Player other) {
        Team team = other.getTeam();
        if (team != null) {
            String teamName = team.getTeamName();
            if (teamName != null && teamName.length() >= 4) {
                try {
                    int sortWeight = Integer.parseInt(teamName.substring(0, 4));
                    if (sortWeight < 9990) {
                        return true;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return other.getPermissionLevel() > 0;
    }

    private static void giveHiderItem(Player player, HideMode mode) {
        String modelId;
        String displayName;
        List<Component> lore;

        switch (mode) {
            case ALL -> {
                modelId = "swlegende:hide_all_visible";
                displayName = "<dark_gray>» </dark_gray><gradient:#22C55E:#4ADE80>sᴘɪᴇʟᴇʀ sɪᴄʜᴛʙᴀʀ</gradient>";
                lore = List.of(
                        parseNoItalic("<gray>Aktuell: <green><bold>Alle Spieler"),
                        parseNoItalic("<dark_gray>» <yellow>Rechtsklick zum Wechseln")
                );
            }
            case VIPS -> {
                modelId = "swlegende:hide_all_vips";
                displayName = "<dark_gray>» </dark_gray><gradient:#A855F7:#FACC15>ɴᴜʀ ᴠɪᴘs</gradient>";
                lore = List.of(
                        parseNoItalic("<gray>Aktuell: <light_purple><bold>Nur VIPs & Team"),
                        parseNoItalic("<dark_gray>» <yellow>Rechtsklick zum Wechseln")
                );
            }
            case NONE -> {
                modelId = "swlegende:hide_all_none";
                displayName = "<dark_gray>» </dark_gray><gradient:#EF4444:#F87171>ᴋᴇɪɴᴇ sᴘɪᴇʟᴇʀ</gradient>";
                lore = List.of(
                        parseNoItalic("<gray>Aktuell: <red><bold>Keine Spieler"),
                        parseNoItalic("<dark_gray>» <yellow>Rechtsklick zum Wechseln")
                );
            }
            default -> throw new IllegalStateException();
        }

        ItemStack item = ItemStack.of(Material.PAPER)
                .with(DataComponents.ITEM_MODEL, modelId)
                .withCustomName(parseNoItalic(displayName))
                .withLore(lore)
                .withTag(HIDER_TAG, (byte) 1);
        player.getInventory().setItemStack(HOTBAR_SLOT, item);
    }

    private static boolean isHiderItem(ItemStack item) {
        return item != null && !item.isAir() && item.hasTag(HIDER_TAG);
    }

    private static Component parseNoItalic(String mmStr) {
        return MM.deserialize(mmStr).decoration(TextDecoration.ITALIC, false);
    }
}
