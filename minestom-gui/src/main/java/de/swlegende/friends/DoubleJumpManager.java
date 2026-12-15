package de.swlegende.friends;

import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.minestom.server.MinecraftServer;
import net.minestom.server.component.DataComponents;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.GameMode;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.PlayerSkin;
import net.minestom.server.event.GlobalEventHandler;
import net.minestom.server.event.inventory.InventoryPreClickEvent;
import net.minestom.server.event.item.ItemDropEvent;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.event.player.PlayerGameModeChangeEvent;
import net.minestom.server.event.player.PlayerMoveEvent;
import net.minestom.server.event.player.PlayerSpawnEvent;
import net.minestom.server.event.player.PlayerStartFlyingEvent;
import net.minestom.server.event.player.PlayerSwapItemEvent;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.network.packet.server.play.ParticlePacket;
import net.minestom.server.network.player.ResolvableProfile;
import net.minestom.server.particle.Particle;
import net.minestom.server.scoreboard.Team;
import net.minestom.server.scoreboard.TeamManager;
import net.minestom.server.sound.SoundEvent;
import net.minestom.server.timer.TaskSchedule;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lobby-Features & Schutz:
 * 1. Inventar-Schutz: Im eigenen Inventar/Hotbar können Items gar nicht verschoben, per Zahlentaste (1-9) getauscht,
 *    mit F in die Offhand gelegt oder mit Q gedroppt werden (außer Creative).
 * 2. Lobby-Fliegen ab Monster+-Rang (Team-Sortiergewicht <= 9907 oder Rang-Keyword): Spieler können normal in der Lobby fliegen.
 * 3. Double-Jump für Spieler unter Monster+: Doppel-Leertaste startet Sprung mit weißen Wolken-Partikeln (CLOUD) an den Füßen.
 * 4. Rang-Glow ab Media-Rang (Team-Sortiergewicht <= 9906 oder Rang-Keyword): Spieler leuchten in der Farbe ihres Scoreboard-Teams/Rangs.
 */
public final class DoubleJumpManager {

    /**
     * Team-Sortiergewichte in SWLegende (9999 - LuckPerms-Weight):
     * - Default:  9999 / 9998
     * - Monster:  9908 (Weight 91)
     * - Monster+: 9907 (Weight 92) -> Lobby-Fliegen ab hier
     * - Media:    9906 (Weight 93) -> Rang-Glow ab hier
     * - Famous+:  <= 9905
     */
    private static final int MONSTER_PLUS_MAX_SORT = 9907;
    private static final int MEDIA_MAX_SORT = 9906;

    private static final long COOLDOWN_MS = 350L;
    private static final Map<UUID, Long> LAST_JUMP = new ConcurrentHashMap<>();

    private DoubleJumpManager() {
    }

    public static void register() {
        GlobalEventHandler events = MinecraftServer.getGlobalEventHandler();

        // 1. Inventar-Schutz: Items im eigenen Inventar/Hotbar komplett sperren (inkl. Zahlentasten 1-9, Shift, Drag)
        events.addListener(InventoryPreClickEvent.class, event -> {
            Player player = event.getPlayer();
            if (player.getGameMode() == GameMode.CREATIVE) {
                return;
            }
            if (event.getInventory() == null || event.getInventory() == player.getInventory()) {
                event.setCancelled(true);
                player.getInventory().update();
                // 1 Tick später nochmal synchronisieren, damit Client-Prediction bei Hotbar-Swaps (Tasten 1-9) sofort zurückspringt
                MinecraftServer.getSchedulerManager().scheduleTask(
                        () -> {
                            if (player.isOnline()) {
                                player.getInventory().update();
                            }
                        },
                        TaskSchedule.nextTick(),
                        TaskSchedule.stop()
                );
            }
        });

        events.addListener(PlayerSwapItemEvent.class, event -> {
            if (event.getPlayer().getGameMode() != GameMode.CREATIVE) {
                event.setCancelled(true);
            }
        });

        events.addListener(ItemDropEvent.class, event -> {
            if (event.getPlayer().getGameMode() != GameMode.CREATIVE) {
                event.setCancelled(true);
            }
        });

        // 2. Spawn & GameMode: Fliegen / Double-Jump + Rang-Glow initialisieren
        events.addListener(PlayerSpawnEvent.class, event -> {
            Player player = event.getPlayer();
            applyLobbyPerks(player);
            MinecraftServer.getSchedulerManager().scheduleTask(
                    () -> {
                        if (player.isOnline()) {
                            applyLobbyPerks(player);
                            Team t = resolveTeam(player);
                            System.out.println("[SWLegende LobbyPerks] " + player.getUsername()
                                    + " team=" + (t != null ? t.getTeamName() : "null")
                                    + " color=" + (t != null ? t.getTeamColor() : "null")
                                    + " fly=" + canFreelyFly(player)
                                    + " glow=" + hasMediaOrHigher(player));
                        }
                    },
                    TaskSchedule.millis(1200L),
                    TaskSchedule.stop()
            );
        });

        events.addListener(PlayerGameModeChangeEvent.class, event -> {
            Player player = event.getPlayer();
            GameMode newMode = event.getNewGameMode();
            if (newMode == GameMode.SURVIVAL || newMode == GameMode.ADVENTURE) {
                MinecraftServer.getSchedulerManager().scheduleTask(
                        () -> {
                            if (player.isOnline()) {
                                applyLobbyPerks(player);
                            }
                        },
                        TaskSchedule.tick(2),
                        TaskSchedule.stop()
                );
            }
        });

        // 3. Double-Jump (für Spieler unter Monster+) vs. echtes Fliegen (ab Monster+)
        events.addListener(PlayerStartFlyingEvent.class, event -> {
            Player player = event.getPlayer();
            if (canFreelyFly(player)) {
                return;
            }

            player.setFlying(false);
            player.setAllowFlying(false);

            long now = System.currentTimeMillis();
            Long last = LAST_JUMP.get(player.getUuid());
            if (last != null && now - last < COOLDOWN_MS) {
                return;
            }
            LAST_JUMP.put(player.getUuid(), now);

            Vec dir = player.getPosition().direction();
            Vec launch = new Vec(dir.x() * 13.5, 10.5, dir.z() * 13.5);
            player.setVelocity(launch);

            spawnCloudBurst(player, 14, 0.35f, 0.08f);
            player.playSound(Sound.sound(SoundEvent.ENTITY_ENDER_DRAGON_FLAP, Sound.Source.PLAYER, 0.55f, 1.35f));

            scheduleTrail(player, 100L);
            scheduleTrail(player, 200L);
        });

        events.addListener(PlayerMoveEvent.class, event -> {
            Player player = event.getPlayer();
            if (canFreelyFly(player)) {
                return;
            }
            if (player.isOnGround() && !player.isAllowFlying()) {
                player.setAllowFlying(true);
            }
        });

        events.addListener(PlayerDisconnectEvent.class, event ->
                LAST_JUMP.remove(event.getPlayer().getUuid())
        );

        // 4. Periodischer Sync (1s) für Rang-Glow (ab Media) & Monster+-Flugrecht
        MinecraftServer.getSchedulerManager().scheduleTask(
                DoubleJumpManager::syncAllOnlinePlayers,
                TaskSchedule.seconds(1),
                TaskSchedule.seconds(1)
        );

        System.out.println("[SWLegende DoubleJump] Lobby-Inventarschutz, Double-Jump, Monster+-Fly & Media+-Glow aktiviert!");
    }

    private static void syncAllOnlinePlayers() {
        try {
            for (Player player : MinecraftServer.getConnectionManager().getOnlinePlayers()) {
                if (!player.isOnline()) {
                    continue;
                }
                applyGlow(player);
                stripHotbarLore(player);
                if (canFreelyFly(player) && !player.isAllowFlying()) {
                    player.setAllowFlying(true);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void stripHotbarLore(Player player) {
        if (player.getGameMode() == GameMode.CREATIVE) {
            return;
        }
        for (int slot = 0; slot < 9; slot++) {
            ItemStack item = player.getInventory().getItemStack(slot);
            if (item == null || item.isAir()) {
                continue;
            }
            var lore = item.get(DataComponents.LORE);
            if (lore != null && !lore.isEmpty()) {
                player.getInventory().setItemStack(slot, item.without(DataComponents.LORE));
            }
        }
    }

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final String YOUTUBE_HEAD_B64 =
            "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvZDJmNmMwN2EzMjZkZWY5ODRlNzJmNzcyZWQ2NDU0NDlmNWVjOTZjNmNhMjU2NDk5YjVkMmI4NGE4ZGNlIn19fQ==";
    private static final String DISCORD_HEAD_B64 =
            "eyJ0ZXh0dXJlcyI6eyJTS0lOIjp7InVybCI6Imh0dHA6Ly90ZXh0dXJlcy5taW5lY3JhZnQubmV0L3RleHR1cmUvNzg3M2MxMmJmZmI1MjUxYTBiODhkNWFlNzVjNzI0N2NiMzlhNzVmZjFhODFjYmU0YzhhMzliMzExZGRlZGEifX19";

    private static void fillSocialInventory(Player player) {
        if (player.getGameMode() == GameMode.CREATIVE) {
            return;
        }
        ItemStack glass = ItemStack.of(Material.LIGHT_BLUE_STAINED_GLASS_PANE)
                .withCustomName(Component.text(" ").decoration(TextDecoration.ITALIC, false));

        ItemStack tiktok = ItemStack.of(Material.PAPER)
                .with(DataComponents.ITEM_MODEL, "swlegende:tiktok_head")
                .withCustomName(MM.deserialize("<gradient:#00F2EA:#FF0050><bold>TikTok</bold></gradient> <dark_gray>» <gradient:#00F2EA:#FF0050>SWLegende</gradient>")
                        .decoration(TextDecoration.ITALIC, false));

        ItemStack youtube = ItemStack.of(Material.PLAYER_HEAD)
                .with(DataComponents.PROFILE, new ResolvableProfile(new PlayerSkin(YOUTUBE_HEAD_B64, "")))
                .withCustomName(MM.deserialize("<gradient:#FF0000:#FF5252><bold>YouTube</bold></gradient> <dark_gray>» <gradient:#FF0000:#FF5252>SWLegende</gradient>")
                        .decoration(TextDecoration.ITALIC, false));

        ItemStack discord = ItemStack.of(Material.PLAYER_HEAD)
                .with(DataComponents.PROFILE, new ResolvableProfile(new PlayerSkin(DISCORD_HEAD_B64, "")))
                .withCustomName(MM.deserialize("<gradient:#5865F2:#8EA1E1><bold>Discord</bold></gradient> <dark_gray>» <gradient:#5865F2:#8EA1E1>discord.gg/swlegende</gradient>")
                        .decoration(TextDecoration.ITALIC, false));

        for (int slot = 9; slot < 36; slot++) {
            if (slot == 19) {
                player.getInventory().setItemStack(slot, tiktok);
            } else if (slot == 22) {
                player.getInventory().setItemStack(slot, youtube);
            } else if (slot == 25) {
                player.getInventory().setItemStack(slot, discord);
            } else {
                player.getInventory().setItemStack(slot, glass);
            }
        }
    }

    private static void applyLobbyPerks(Player player) {
        applyGlow(player);
        stripHotbarLore(player);
        fillSocialInventory(player);
        if (canFreelyFly(player)) {
            player.setAllowFlying(true);
        } else {
            player.setFlying(false);
            player.setAllowFlying(true);
        }
    }

    private static void applyGlow(Player player) {
        boolean shouldGlow = hasMediaOrHigher(player);
        if (player.isGlowing() != shouldGlow) {
            player.setGlowing(shouldGlow);
        }
    }

    private static boolean canFreelyFly(Player player) {
        GameMode gm = player.getGameMode();
        if (gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR) {
            return true;
        }
        return hasMonsterPlusOrHigher(player);
    }

    private static boolean hasMonsterPlusOrHigher(Player player) {
        Team team = resolveTeam(player);
        if (team != null) {
            String name = team.getTeamName();
            int sortWeight = parseLeadingNumber(name);
            if (sortWeight >= 0) {
                return sortWeight <= MONSTER_PLUS_MAX_SORT;
            }
            if (matchesMediaOrHigherKeyword(name) || matchesMonsterPlusKeyword(name)) {
                return true;
            }
        }
        return player.getPermissionLevel() > 0;
    }

    private static boolean hasMediaOrHigher(Player player) {
        Team team = resolveTeam(player);
        if (team != null) {
            String name = team.getTeamName();
            int sortWeight = parseLeadingNumber(name);
            if (sortWeight >= 0) {
                return sortWeight <= MEDIA_MAX_SORT;
            }
            if (matchesMediaOrHigherKeyword(name)) {
                return true;
            }
        }
        return player.getPermissionLevel() > 0;
    }

    private static Team resolveTeam(Player player) {
        Team team = player.getTeam();
        if (team != null) {
            return team;
        }
        TeamManager tm = MinecraftServer.getTeamManager();
        if (tm != null) {
            String username = player.getUsername();
            for (Team candidate : tm.getTeams()) {
                if (candidate.getMembers().contains(username)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static int parseLeadingNumber(String teamName) {
        if (teamName == null || teamName.isEmpty()) {
            return -1;
        }
        int end = 0;
        while (end < teamName.length() && Character.isDigit(teamName.charAt(end))) {
            end++;
        }
        if (end == 0) {
            return -1;
        }
        try {
            return Integer.parseInt(teamName.substring(0, end));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static boolean matchesMonsterPlusKeyword(String teamName) {
        if (teamName == null) {
            return false;
        }
        String lower = teamName.toLowerCase(Locale.ROOT);
        return lower.contains("monster+") || lower.contains("monsterplus") || lower.contains("nick_mp");
    }

    private static boolean matchesMediaOrHigherKeyword(String teamName) {
        if (teamName == null) {
            return false;
        }
        String lower = teamName.toLowerCase(Locale.ROOT);
        return lower.contains("owner")
                || lower.contains("admin")
                || lower.contains("dev")
                || lower.contains("mod")
                || lower.contains("sup")
                || lower.contains("staff")
                || lower.contains("team")
                || lower.contains("builder")
                || lower.contains("content")
                || lower.contains("famous")
                || lower.contains("media")
                || lower.contains("creator")
                || lower.contains("yt")
                || lower.contains("youtuber");
    }

    private static void scheduleTrail(Player player, long delayMs) {
        MinecraftServer.getSchedulerManager().scheduleTask(
                () -> {
                    if (player.isOnline() && !player.isOnGround()) {
                        spawnCloudBurst(player, 6, 0.2f, 0.03f);
                    }
                },
                TaskSchedule.millis(delayMs),
                TaskSchedule.stop()
        );
    }

    private static void spawnCloudBurst(Player player, int count, float spreadXZ, float speed) {
        Pos pos = player.getPosition();
        ParticlePacket packet = new ParticlePacket(
                Particle.CLOUD,
                pos.x(), pos.y() + 0.1, pos.z(),
                spreadXZ, 0.1f, spreadXZ,
                speed,
                count
        );
        player.sendPacketToViewersAndSelf(packet);
    }
}
