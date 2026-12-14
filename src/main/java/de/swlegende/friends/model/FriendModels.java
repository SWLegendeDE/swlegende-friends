package de.swlegende.friends.model;

import java.util.UUID;

public final class FriendModels {

    private FriendModels() {
    }

    public record FriendProfile(
            UUID uuid,
            String username,
            long lastSeen,
            String statusText,
            long statusUpdatedAt,
            String skinTextures,
            String skinSignature
    ) {
    }

    public record FriendSettings(
            UUID uuid,
            boolean allowRequests,
            boolean allowJump,
            boolean allowNotify,
            boolean allowMsg
    ) {
        public static FriendSettings defaults(UUID uuid) {
            return new FriendSettings(uuid, true, true, true, true);
        }

        public String toBitString() {
            return (allowRequests ? "1" : "0")
                    + (allowJump ? "1" : "0")
                    + (allowNotify ? "1" : "0")
                    + (allowMsg ? "1" : "0");
        }
    }

    public record FriendRequestEntry(
            UUID senderUuid,
            String senderName,
            long createdAt,
            String skinTextures,
            String skinSignature
    ) {
    }
}
