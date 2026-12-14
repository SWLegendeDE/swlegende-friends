package de.swlegende.friends.database;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import de.swlegende.friends.config.FriendConfig;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

public class DatabaseManager {

    private final FriendConfig config;
    private final Logger logger;

    private HikariDataSource dataSource;
    private boolean sqlite;

    public DatabaseManager(FriendConfig config, Logger logger) {
        this.config = config;
        this.logger = logger;
    }

    public void initialize() throws SQLException {
        String type = config.getDatabaseType();
        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("SWLegende-Friends-Pool");

        if (type.equals("mysql") || type.equals("mariadb")) {
            this.sqlite = false;
            try {
                Class.forName("org.mariadb.jdbc.Driver");
            } catch (ClassNotFoundException ex) {
                throw new SQLException("MariaDB/MySQL JDBC-Treiber konnte nicht geladen werden.", ex);
            }
            String jdbcUrl = String.format(
                    "jdbc:mariadb://%s:%d/%s?useUnicode=true&characterEncoding=utf8&sslMode=%s",
                    config.getMysqlHost(),
                    config.getMysqlPort(),
                    config.getMysqlDatabase(),
                    config.isMysqlUseSsl() ? "trust" : "disable"
            );
            hikari.setJdbcUrl(jdbcUrl);
            hikari.setDriverClassName("org.mariadb.jdbc.Driver");
            hikari.setUsername(config.getMysqlUsername());
            hikari.setPassword(config.getMysqlPassword());
            hikari.setMaximumPoolSize(Math.max(2, config.getMysqlPoolSize()));
            hikari.setMinimumIdle(2);
            hikari.setConnectionTimeout(10_000L);
            hikari.setIdleTimeout(300_000L);
            hikari.setMaxLifetime(600_000L);
            logger.info("Verbinde Friends-DB mit MySQL/MariaDB {}:{}/{} ...",
                    config.getMysqlHost(), config.getMysqlPort(), config.getMysqlDatabase());
        } else {
            this.sqlite = true;
            try {
                Class.forName("org.sqlite.JDBC");
            } catch (ClassNotFoundException ex) {
                throw new SQLException("SQLite JDBC-Treiber konnte nicht geladen werden.", ex);
            }
            Path dbPath = config.getDataDirectory().resolve(config.getSqliteFile());
            hikari.setJdbcUrl("jdbc:sqlite:" + dbPath.toAbsolutePath());
            hikari.setDriverClassName("org.sqlite.JDBC");
            hikari.setMaximumPoolSize(1);
            hikari.setConnectionTestQuery("SELECT 1");
            hikari.setConnectionInitSql("PRAGMA journal_mode=WAL; PRAGMA synchronous=NORMAL; PRAGMA busy_timeout=5000;");
            logger.info("Nutze lokale SQLite Friends-DB unter {}", dbPath.toAbsolutePath());
        }

        this.dataSource = new HikariDataSource(hikari);
        createSchema();
    }

    private void createSchema() throws SQLException {
        String engineSuffix = sqlite ? "" : " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4";
        try (Connection conn = getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS friends_players (
                        uuid VARCHAR(36) PRIMARY KEY,
                        username VARCHAR(32) NOT NULL,
                        last_seen BIGINT NOT NULL,
                        status_text VARCHAR(160),
                        status_updated_at BIGINT NOT NULL DEFAULT 0,
                        skin_textures TEXT,
                        skin_signature TEXT
                    )
                    """ + engineSuffix);

            stmt.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS friends_relations (
                        player_uuid VARCHAR(36) NOT NULL,
                        friend_uuid VARCHAR(36) NOT NULL,
                        created_at BIGINT NOT NULL,
                        PRIMARY KEY (player_uuid, friend_uuid)
                    )
                    """ + engineSuffix);

            stmt.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS friends_requests (
                        sender_uuid VARCHAR(36) NOT NULL,
                        target_uuid VARCHAR(36) NOT NULL,
                        created_at BIGINT NOT NULL,
                        PRIMARY KEY (sender_uuid, target_uuid)
                    )
                    """ + engineSuffix);

            stmt.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS friends_settings (
                        uuid VARCHAR(36) PRIMARY KEY,
                        allow_requests INTEGER NOT NULL DEFAULT 1,
                        allow_jump INTEGER NOT NULL DEFAULT 1,
                        allow_notify INTEGER NOT NULL DEFAULT 1,
                        allow_msg INTEGER NOT NULL DEFAULT 1
                    )
                    """ + engineSuffix);

            createIndexSafely(stmt, "idx_friends_players_name", "friends_players (username)");
            createIndexSafely(stmt, "idx_friends_req_target", "friends_requests (target_uuid)");
        }
    }

    private void createIndexSafely(Statement stmt, String indexName, String target) {
        try {
            if (sqlite) {
                stmt.executeUpdate("CREATE INDEX IF NOT EXISTS " + indexName + " ON " + target);
            } else {
                stmt.executeUpdate("CREATE INDEX " + indexName + " ON " + target);
            }
        } catch (SQLException ignored) {
        }
    }

    public Connection getConnection() throws SQLException {
        if (dataSource == null || dataSource.isClosed()) {
            throw new SQLException("Friends-Datenbank ist nicht initialisiert.");
        }
        return dataSource.getConnection();
    }

    public boolean isSqlite() {
        return sqlite;
    }

    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }
}
