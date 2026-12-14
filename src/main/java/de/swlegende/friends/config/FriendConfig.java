package de.swlegende.friends.config;

import org.slf4j.Logger;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;

public class FriendConfig {

    private final Path dataDirectory;
    private final Path configPath;
    private final Logger logger;

    private volatile Map<String, Object> root = Collections.emptyMap();
    private volatile ZoneId zoneId = ZoneId.of("Europe/Berlin");

    public FriendConfig(Path dataDirectory, Logger logger) {
        this.dataDirectory = dataDirectory;
        this.configPath = dataDirectory.resolve("config.yml");
        this.logger = logger;
    }

    public void load() throws IOException {
        Files.createDirectories(dataDirectory);
        if (!Files.exists(configPath)) {
            try (InputStream in = getClass().getClassLoader().getResourceAsStream("config.yml")) {
                if (in == null) {
                    throw new IOException("Standard config.yml nicht im Plugin gefunden!");
                }
                Files.copy(in, configPath);
                logger.info("Standard config.yml erstellt unter {}", configPath);
            }
        }

        String content = Files.readString(configPath, StandardCharsets.UTF_8);
        Object parsed = new Yaml().load(content);
        if (parsed instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) map;
            this.root = typed;
        }
        try {
            this.zoneId = ZoneId.of(getString("general.timezone", "Europe/Berlin"));
        } catch (Exception ex) {
            this.zoneId = ZoneId.of("Europe/Berlin");
        }
    }

    public Path getDataDirectory() {
        return dataDirectory;
    }

    public ZoneId getZoneId() {
        return zoneId;
    }

    public int getMaxFriends() {
        return Math.max(10, getInt("general.max-friends", 100));
    }

    public int getRequestCooldownSeconds() {
        return Math.max(0, getInt("general.request-cooldown-seconds", 3));
    }

    public String getDatabaseType() {
        return getString("database.type", "sqlite").trim().toLowerCase(Locale.ROOT);
    }

    public String getSqliteFile() {
        return getString("database.sqlite.file", "friends.db");
    }

    public String getMysqlHost() {
        return getString("database.mysql.host", "127.0.0.1");
    }

    public int getMysqlPort() {
        return getInt("database.mysql.port", 3306);
    }

    public String getMysqlDatabase() {
        return getString("database.mysql.database", "swlegende_moderation");
    }

    public String getMysqlUsername() {
        return getString("database.mysql.username", "root");
    }

    public String getMysqlPassword() {
        return getString("database.mysql.password", "");
    }

    public int getMysqlPoolSize() {
        return getInt("database.mysql.pool-size", 8);
    }

    public boolean isMysqlUseSsl() {
        return getBoolean("database.mysql.use-ssl", false);
    }

    public String getPrefix() {
        return getString("messages.prefix", "<gradient:#A855F7:#EC4899><bold>Freunde</bold></gradient> <dark_gray>»</dark_gray> ");
    }

    private Object getPath(String dotted) {
        Object cur = root;
        for (String part : dotted.split("\\.")) {
            if (!(cur instanceof Map<?, ?> m)) {
                return null;
            }
            cur = m.get(part);
            if (cur == null) {
                return null;
            }
        }
        return cur;
    }

    public String getString(String path, String def) {
        Object v = getPath(path);
        return v != null ? String.valueOf(v) : def;
    }

    public int getInt(String path, int def) {
        Object v = getPath(path);
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v != null) {
            try {
                return Integer.parseInt(String.valueOf(v).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }

    public boolean getBoolean(String path, boolean def) {
        Object v = getPath(path);
        if (v instanceof Boolean b) {
            return b;
        }
        return v != null ? Boolean.parseBoolean(String.valueOf(v)) : def;
    }
}
