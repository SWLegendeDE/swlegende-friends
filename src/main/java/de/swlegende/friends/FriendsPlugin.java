package de.swlegende.friends;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import de.swlegende.friends.command.FriendCommand;
import de.swlegende.friends.command.MsgCommand;
import de.swlegende.friends.command.ReplyCommand;
import de.swlegende.friends.config.FriendConfig;
import de.swlegende.friends.database.DatabaseManager;
import de.swlegende.friends.database.FriendRepository;
import de.swlegende.friends.service.FriendService;
import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Plugin(
        id = "swlegende-friends",
        name = "SWLegende Friends",
        version = "1.0.0",
        description = "Professionelles Friend-System mit Spielerkopf-Item, Freundemenü-GUI & Hit-to-Add für SWLegende.de",
        url = "https://www.swlegende.de",
        authors = {"SWLegende.de"}
)
public class FriendsPlugin {

    private final ProxyServer server;
    private final Logger logger;
    private final Path dataDirectory;

    private ExecutorService executor;
    private FriendConfig config;
    private DatabaseManager databaseManager;
    private FriendService friendService;

    @Inject
    public FriendsPlugin(ProxyServer server, Logger logger, @DataDirectory Path dataDirectory) {
        this.server = server;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        logger.info("Starte SWLegende Friends Plugin v1.0.0 ...");
        this.executor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "SWLegende-Friends-Worker");
            t.setDaemon(true);
            return t;
        });

        try {
            this.config = new FriendConfig(dataDirectory, logger);
            this.config.load();

            this.databaseManager = new DatabaseManager(config, logger);
            this.databaseManager.initialize();

            FriendRepository repo = new FriendRepository(databaseManager);
            this.friendService = new FriendService(server, config, repo, executor, logger);

            server.getChannelRegistrar().register(FriendService.FRIENDS_CHANNEL);

            CommandManager cm = server.getCommandManager();
            cm.register(
                    cm.metaBuilder("friend").aliases("f", "friends", "freunde").plugin(this).build(),
                    new FriendCommand(server, friendService)
            );
            cm.register(
                    cm.metaBuilder("msg").aliases("tell", "w", "whisper").plugin(this).build(),
                    new MsgCommand(server, friendService)
            );
            cm.register(
                    cm.metaBuilder("r").aliases("reply").plugin(this).build(),
                    new ReplyCommand(friendService)
            );

            startLobbyDrainWatcher();

            logger.info("SWLegende Friends Plugin erfolgreich aktiviert!");
        } catch (Exception ex) {
            logger.error("Fehler beim Starten von SWLegende Friends!", ex);
        }
    }

    private void startLobbyDrainWatcher() {
        Path serverRoot = dataDirectory.toAbsolutePath().getParent();
        if (serverRoot != null && serverRoot.getParent() != null) {
            serverRoot = serverRoot.getParent(); // /home/container
        }
        if (serverRoot == null) {
            return;
        }
        final Path drainFile = serverRoot.resolve(".swlegende-drain");
        server.getScheduler().buildTask(this, () -> {
            try {
                if (!java.nio.file.Files.exists(drainFile)) {
                    return;
                }
                String content = java.nio.file.Files.readString(drainFile, StandardCharsets.UTF_8).trim();
                java.nio.file.Files.deleteIfExists(drainFile);
                if (content.isEmpty() || !content.contains(":")) {
                    return;
                }
                String[] parts = content.split(":", 2);
                String fromName = parts[0].trim();
                String toName = parts[1].trim();
                var fromOpt = server.getServer(fromName);
                var toOpt = server.getServer(toName);
                if (fromOpt.isEmpty() || toOpt.isEmpty()) {
                    logger.warn("[RollingRestart] Konnte Drain {}:{} nicht ausführen (Server nicht gefunden).", fromName, toName);
                    return;
                }
                var fromServer = fromOpt.get();
                var toServer = toOpt.get();
                int moved = 0;
                for (Player p : fromServer.getPlayersConnected()) {
                    p.sendMessage(friendService.parse(
                            "<gradient:#00E676:#00BCD4><bold>SWLegende.de</bold></gradient> <dark_gray>» "
                                    + "<gray><yellow>" + fromName + " <gray>wird aktualisiert — du wirst auf <green>" + toName + " <gray>verschoben..."
                    ));
                    p.createConnectionRequest(toServer).fireAndForget();
                    moved++;
                }
                logger.info("[RollingRestart] {} Spieler von {} nach {} verschoben.", moved, fromName, toName);
            } catch (Exception ex) {
                logger.warn("[RollingRestart] Fehler beim Prüfen der Drain-Datei: {}", ex.getMessage());
            }
        }).repeat(1, TimeUnit.SECONDS).schedule();
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent event) {
        if (friendService != null) {
            friendService.onPlayerJoin(event.getPlayer());
        }
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        if (friendService != null) {
            friendService.onPlayerDisconnect(event.getPlayer());
        }
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent event) {
        if (!FriendService.FRIENDS_CHANNEL.equals(event.getIdentifier())) {
            return;
        }
        if (!(event.getSource() instanceof ServerConnection) || !(event.getTarget() instanceof Player player)) {
            return;
        }
        event.setResult(PluginMessageEvent.ForwardResult.handled());
        if (friendService != null) {
            String payload = new String(event.getData(), StandardCharsets.UTF_8).trim();
            friendService.handleBackendMessage(player, payload);
        }
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException ex) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        if (databaseManager != null) {
            databaseManager.close();
        }
        logger.info("SWLegende Friends Plugin beendet.");
    }
}
