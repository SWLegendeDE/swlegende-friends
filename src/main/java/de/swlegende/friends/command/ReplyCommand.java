package de.swlegende.friends.command;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.Player;
import de.swlegende.friends.service.FriendService;

public class ReplyCommand implements SimpleCommand {

    private final FriendService service;

    public ReplyCommand(FriendService service) {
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
        if (args.length == 0) {
            player.sendMessage(service.prefixed("<gray>Nutze: <light_purple>/r <Nachricht>"));
            return;
        }
        service.replyPrivateMessageAsync(player, String.join(" ", args));
    }

    @Override
    public boolean hasPermission(Invocation invocation) {
        return true;
    }
}
