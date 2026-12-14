package de.swlegende.friends.command;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import de.swlegende.friends.service.FriendService;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public class MsgCommand implements SimpleCommand {

    private final ProxyServer server;
    private final FriendService service;

    public MsgCommand(ProxyServer server, FriendService service) {
        this.server = server;
        this.service = service;
    }

    @Override
    public void execute(Invocation invocation) {
        CommandSource source = invocation.source();
        if (!(source instanceof Player player)) {
            source.sendMessage(service.prefixed("<red>Dieser Befehl kann nur ingame genutzt werden."));
            return;
        }
        String[] args = invocation.arguments();
        if (args.length < 2) {
            player.sendMessage(service.prefixed("<gray>Nutze: <light_purple>/msg <Spieler> <Nachricht>"));
            return;
        }
        String msg = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        service.sendPrivateMessageAsync(player, args[0], msg);
    }

    @Override
    public List<String> suggest(Invocation invocation) {
        String[] args = invocation.arguments();
        String self = invocation.source() instanceof Player p ? p.getUsername() : "";
        if (args.length <= 1) {
            String prefix = args.length == 1 ? args[0].toLowerCase(Locale.ROOT) : "";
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
