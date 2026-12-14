package de.swlegende.friends.command;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import de.swlegende.friends.service.FriendService;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public class FriendCommand implements SimpleCommand {

    private static final List<String> SUBCOMMANDS = List.of(
            "add", "accept", "deny", "remove", "list", "requests", "jump", "msg", "status", "toggle", "help"
    );

    private final ProxyServer server;
    private final FriendService service;

    public FriendCommand(ProxyServer server, FriendService service) {
        this.server = server;
        this.service = service;
    }

    @Override
    public void execute(Invocation invocation) {
        CommandSource source = invocation.source();
        if (!(source instanceof Player player)) {
            source.sendMessage(service.prefixed("<red>Dieser Befehl kann nur ingame von Spielern genutzt werden."));
            return;
        }

        String[] args = invocation.arguments();
        if (args.length == 0) {
            service.openMenuAsync(player, "FRIENDS", 0, "ONLINE");
            return;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "add", "invite" -> {
                if (args.length < 2) {
                    player.sendMessage(service.prefixed("<gray>Nutze: <light_purple>/friend add <Spieler>"));
                    return;
                }
                service.sendFriendRequestAsync(player, args[1]);
            }
            case "accept" -> {
                if (args.length < 2) {
                    player.sendMessage(service.prefixed("<gray>Nutze: <light_purple>/friend accept <Spieler>"));
                    return;
                }
                service.acceptRequestAsync(player, args[1]);
            }
            case "deny", "decline" -> {
                if (args.length < 2) {
                    player.sendMessage(service.prefixed("<gray>Nutze: <light_purple>/friend deny <Spieler>"));
                    return;
                }
                service.denyRequestAsync(player, args[1]);
            }
            case "remove", "delete", "del" -> {
                if (args.length < 2) {
                    player.sendMessage(service.prefixed("<gray>Nutze: <light_purple>/friend remove <Spieler>"));
                    return;
                }
                service.removeFriendAsync(player, args[1]);
            }
            case "list" -> service.listFriendsChatAsync(player);
            case "requests", "anfragen" -> service.listRequestsChatAsync(player);
            case "jump", "tp" -> {
                if (args.length < 2) {
                    player.sendMessage(service.prefixed("<gray>Nutze: <light_purple>/friend jump <Spieler>"));
                    return;
                }
                service.jumpToFriendAsync(player, args[1]);
            }
            case "msg", "tell" -> {
                if (args.length < 3) {
                    player.sendMessage(service.prefixed("<gray>Nutze: <light_purple>/friend msg <Spieler> <Nachricht>"));
                    return;
                }
                String msg = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
                service.sendPrivateMessageAsync(player, args[1], msg);
            }
            case "status" -> {
                if (args.length < 2) {
                    player.sendMessage(service.prefixed("<gray>Nutze: <light_purple>/friend status <Text|clear>"));
                    return;
                }
                String statusText = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
                service.setStatusAsync(player, statusText);
            }
            case "toggle", "settings" -> {
                if (args.length < 2) {
                    service.openMenuAsync(player, "SETTINGS", 0, "ONLINE");
                    return;
                }
                service.toggleSettingAsync(player, args[1], false, "ONLINE");
            }
            case "help" -> service.sendHelp(player);
            default -> service.sendHelp(player);
        }
    }

    @Override
    public List<String> suggest(Invocation invocation) {
        String[] args = invocation.arguments();
        String self = invocation.source() instanceof Player p ? p.getUsername() : "";

        if (args.length <= 1) {
            String prefix = args.length == 1 ? args[0].toLowerCase(Locale.ROOT) : "";
            return SUBCOMMANDS.stream().filter(s -> s.startsWith(prefix)).toList();
        }
        if (args.length == 2) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            String prefix = args[1].toLowerCase(Locale.ROOT);
            if ("toggle".equals(sub)) {
                return List.of("requests", "jump", "notify", "msg").stream()
                        .filter(s -> s.startsWith(prefix)).toList();
            }
            if ("status".equals(sub)) {
                return List.of("clear").stream().filter(s -> s.startsWith(prefix)).toList();
            }
            return server.getAllPlayers().stream()
                    .map(Player::getUsername)
                    .filter(name -> !name.equalsIgnoreCase(self))
                    .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .toList();
        }
        return List.of();
    }

    @Override
    public boolean hasPermission(Invocation invocation) {
        return true;
    }
}
