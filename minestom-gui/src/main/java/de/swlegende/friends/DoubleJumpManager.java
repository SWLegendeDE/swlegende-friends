package de.swlegende.friends;

import net.kyori.adventure.sound.Sound;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.GameMode;
import net.minestom.server.entity.Player;
import net.minestom.server.event.GlobalEventHandler;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.event.player.PlayerGameModeChangeEvent;
import net.minestom.server.event.player.PlayerMoveEvent;
import net.minestom.server.event.player.PlayerSpawnEvent;
import net.minestom.server.event.player.PlayerStartFlyingEvent;
import net.minestom.server.network.packet.server.play.ParticlePacket;
import net.minestom.server.particle.Particle;
import net.minestom.server.sound.SoundEvent;
import net.minestom.server.timer.TaskSchedule;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lobby Double-Jump für alle Spieler:
 * - Doppeltes Drücken von Leertaste (Jump) startet einen kräftigen Vorwärts-/Aufwärts-Sprung.
 * - Weiße Wolken-Partikel (CLOUD) erscheinen an den Füßen + kurzer Trail in der Luft.
 * - Sobald der Spieler wieder den Boden berührt, ist der Double-Jump wieder bereit.
 * - Creative- und Spectator-Spieler können normal weiterfliegen.
 */
public final class DoubleJumpManager {

    private static final long COOLDOWN_MS = 350L;
    private static final Map<UUID, Long> LAST_JUMP = new ConcurrentHashMap<>();

    private DoubleJumpManager() {
    }

    public static void register() {
        GlobalEventHandler events = MinecraftServer.getGlobalEventHandler();

        events.addListener(PlayerSpawnEvent.class, event -> {
            Player player = event.getPlayer();
            enableDoubleJump(player);
            // Kurz nach Spawn nochmal sichern, falls Lobby-Init allowFlying zurücksetzt
            MinecraftServer.getSchedulerManager().scheduleTask(
                    () -> {
                        if (player.isOnline()) {
                            enableDoubleJump(player);
                        }
                    },
                    TaskSchedule.millis(750L),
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
                                enableDoubleJump(player);
                            }
                        },
                        TaskSchedule.tick(2),
                        TaskSchedule.stop()
                );
            }
        });

        events.addListener(PlayerStartFlyingEvent.class, event -> {
            Player player = event.getPlayer();
            if (isNormalFlightMode(player)) {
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

            // Kurzer weißer Partikel-Trail an den Füßen während des Sprungs
            scheduleTrail(player, 100L);
            scheduleTrail(player, 200L);
        });

        events.addListener(PlayerMoveEvent.class, event -> {
            Player player = event.getPlayer();
            if (isNormalFlightMode(player)) {
                return;
            }
            if (player.isOnGround() && !player.isAllowFlying()) {
                player.setAllowFlying(true);
            }
        });

        events.addListener(PlayerDisconnectEvent.class, event ->
                LAST_JUMP.remove(event.getPlayer().getUuid())
        );

        System.out.println("[SWLegende DoubleJump] Lobby Double-Jump mit weißen Partikeln aktiviert!");
    }

    private static boolean isNormalFlightMode(Player player) {
        GameMode gm = player.getGameMode();
        return gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR;
    }

    private static void enableDoubleJump(Player player) {
        if (!isNormalFlightMode(player)) {
            player.setFlying(false);
            player.setAllowFlying(true);
        }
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
