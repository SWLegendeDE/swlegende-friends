package de.swlegende.friends.database;

import de.swlegende.friends.model.FriendModels.FriendProfile;
import de.swlegende.friends.model.FriendModels.FriendRequestEntry;
import de.swlegende.friends.model.FriendModels.FriendSettings;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public class FriendRepository {

    private final DatabaseManager db;

    public FriendRepository(DatabaseManager db) {
        this.db = db;
    }

    public void upsertPlayer(UUID uuid, String username, long lastSeen, String skinTextures, String skinSignature) throws SQLException {
        String sql = db.isSqlite()
                ? """
                  INSERT INTO friends_players (uuid, username, last_seen, skin_textures, skin_signature)
                  VALUES (?, ?, ?, ?, ?)
                  ON CONFLICT(uuid) DO UPDATE SET
                      username = excluded.username,
                      last_seen = excluded.last_seen,
                      skin_textures = COALESCE(NULLIF(excluded.skin_textures, ''), friends_players.skin_textures),
                      skin_signature = COALESCE(NULLIF(excluded.skin_signature, ''), friends_players.skin_signature)
                  """
                : """
                  INSERT INTO friends_players (uuid, username, last_seen, skin_textures, skin_signature)
                  VALUES (?, ?, ?, ?, ?)
                  ON DUPLICATE KEY UPDATE
                      username = VALUES(username),
                      last_seen = VALUES(last_seen),
                      skin_textures = IF(VALUES(skin_textures) IS NOT NULL AND VALUES(skin_textures) != '', VALUES(skin_textures), skin_textures),
                      skin_signature = IF(VALUES(skin_signature) IS NOT NULL AND VALUES(skin_signature) != '', VALUES(skin_signature), skin_signature)
                  """;
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            ps.setString(2, username);
            ps.setLong(3, lastSeen);
            ps.setString(4, skinTextures != null ? skinTextures : "");
            ps.setString(5, skinSignature != null ? skinSignature : "");
            ps.executeUpdate();
        }
    }

    public void updateLastSeen(UUID uuid, long lastSeen) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("UPDATE friends_players SET last_seen = ? WHERE uuid = ?")) {
            ps.setLong(1, lastSeen);
            ps.setString(2, uuid.toString());
            ps.executeUpdate();
        }
    }

    public void updateStatus(UUID uuid, String statusText, long now) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("UPDATE friends_players SET status_text = ?, status_updated_at = ? WHERE uuid = ?")) {
            if (statusText == null || statusText.isBlank()) {
                ps.setNull(1, Types.VARCHAR);
            } else {
                ps.setString(1, statusText);
            }
            ps.setLong(2, now);
            ps.setString(3, uuid.toString());
            ps.executeUpdate();
        }
    }

    public Optional<FriendProfile> findPlayerByUuid(UUID uuid) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT * FROM friends_players WHERE uuid = ? LIMIT 1")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapProfile(rs));
                }
            }
        }
        return Optional.empty();
    }

    public Optional<FriendProfile> findPlayerByName(String username) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT * FROM friends_players WHERE LOWER(username) = LOWER(?) ORDER BY last_seen DESC LIMIT 1")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapProfile(rs));
                }
            }
        }
        return Optional.empty();
    }

    // -------------------------------------------------------------------------
    // Friend Relations (Symmetric)
    // -------------------------------------------------------------------------

    public boolean areFriends(UUID a, UUID b) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM friends_relations WHERE player_uuid = ? AND friend_uuid = ? LIMIT 1")) {
            ps.setString(1, a.toString());
            ps.setString(2, b.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    public int countFriends(UUID uuid) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM friends_relations WHERE player_uuid = ?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    public void addFriendship(UUID a, UUID b, long now) throws SQLException {
        String sql = db.isSqlite()
                ? "INSERT OR IGNORE INTO friends_relations (player_uuid, friend_uuid, created_at) VALUES (?, ?, ?)"
                : "INSERT IGNORE INTO friends_relations (player_uuid, friend_uuid, created_at) VALUES (?, ?, ?)";
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, a.toString());
            ps.setString(2, b.toString());
            ps.setLong(3, now);
            ps.executeUpdate();

            ps.setString(1, b.toString());
            ps.setString(2, a.toString());
            ps.setLong(3, now);
            ps.executeUpdate();
        }
    }

    public boolean removeFriendship(UUID a, UUID b) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "DELETE FROM friends_relations WHERE (player_uuid = ? AND friend_uuid = ?) OR (player_uuid = ? AND friend_uuid = ?)")) {
            ps.setString(1, a.toString());
            ps.setString(2, b.toString());
            ps.setString(3, b.toString());
            ps.setString(4, a.toString());
            return ps.executeUpdate() > 0;
        }
    }

    public List<FriendProfile> listFriends(UUID uuid) throws SQLException {
        String sql = """
                SELECT p.*
                FROM friends_relations r
                JOIN friends_players p ON p.uuid = r.friend_uuid
                WHERE r.player_uuid = ?
                ORDER BY p.last_seen DESC
                """;
        List<FriendProfile> out = new ArrayList<>();
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapProfile(rs));
                }
            }
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // Friend Requests
    // -------------------------------------------------------------------------

    public boolean hasRequest(UUID sender, UUID target) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM friends_requests WHERE sender_uuid = ? AND target_uuid = ? LIMIT 1")) {
            ps.setString(1, sender.toString());
            ps.setString(2, target.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    public void createRequest(UUID sender, UUID target, long now) throws SQLException {
        String sql = db.isSqlite()
                ? "INSERT OR REPLACE INTO friends_requests (sender_uuid, target_uuid, created_at) VALUES (?, ?, ?)"
                : "INSERT INTO friends_requests (sender_uuid, target_uuid, created_at) VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE created_at = VALUES(created_at)";
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sender.toString());
            ps.setString(2, target.toString());
            ps.setLong(3, now);
            ps.executeUpdate();
        }
    }

    public boolean deleteRequest(UUID sender, UUID target) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM friends_requests WHERE sender_uuid = ? AND target_uuid = ?")) {
            ps.setString(1, sender.toString());
            ps.setString(2, target.toString());
            return ps.executeUpdate() > 0;
        }
    }

    public List<FriendRequestEntry> listIncomingRequests(UUID target) throws SQLException {
        String sql = """
                SELECT r.sender_uuid, r.created_at, p.username, p.skin_textures, p.skin_signature
                FROM friends_requests r
                JOIN friends_players p ON p.uuid = r.sender_uuid
                WHERE r.target_uuid = ?
                ORDER BY r.created_at DESC
                """;
        List<FriendRequestEntry> out = new ArrayList<>();
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, target.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new FriendRequestEntry(
                            UUID.fromString(rs.getString("sender_uuid")),
                            rs.getString("username"),
                            rs.getLong("created_at"),
                            rs.getString("skin_textures"),
                            rs.getString("skin_signature")
                    ));
                }
            }
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // Settings
    // -------------------------------------------------------------------------

    public FriendSettings getSettings(UUID uuid) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT * FROM friends_settings WHERE uuid = ? LIMIT 1")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new FriendSettings(
                            uuid,
                            rs.getInt("allow_requests") != 0,
                            rs.getInt("allow_jump") != 0,
                            rs.getInt("allow_notify") != 0,
                            rs.getInt("allow_msg") != 0
                    );
                }
            }
        }
        return FriendSettings.defaults(uuid);
    }

    public void saveSettings(FriendSettings s) throws SQLException {
        String sql = db.isSqlite()
                ? """
                  INSERT INTO friends_settings (uuid, allow_requests, allow_jump, allow_notify, allow_msg)
                  VALUES (?, ?, ?, ?, ?)
                  ON CONFLICT(uuid) DO UPDATE SET
                      allow_requests = excluded.allow_requests,
                      allow_jump = excluded.allow_jump,
                      allow_notify = excluded.allow_notify,
                      allow_msg = excluded.allow_msg
                  """
                : """
                  INSERT INTO friends_settings (uuid, allow_requests, allow_jump, allow_notify, allow_msg)
                  VALUES (?, ?, ?, ?, ?)
                  ON DUPLICATE KEY UPDATE
                      allow_requests = VALUES(allow_requests),
                      allow_jump = VALUES(allow_jump),
                      allow_notify = VALUES(allow_notify),
                      allow_msg = VALUES(allow_msg)
                  """;
        try (Connection conn = db.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, s.uuid().toString());
            ps.setInt(2, s.allowRequests() ? 1 : 0);
            ps.setInt(3, s.allowJump() ? 1 : 0);
            ps.setInt(4, s.allowNotify() ? 1 : 0);
            ps.setInt(5, s.allowMsg() ? 1 : 0);
            ps.executeUpdate();
        }
    }

    private FriendProfile mapProfile(ResultSet rs) throws SQLException {
        return new FriendProfile(
                UUID.fromString(rs.getString("uuid")),
                rs.getString("username"),
                rs.getLong("last_seen"),
                rs.getString("status_text"),
                rs.getLong("status_updated_at"),
                rs.getString("skin_textures"),
                rs.getString("skin_signature")
        );
    }
}
