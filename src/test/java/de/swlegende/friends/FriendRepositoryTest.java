package de.swlegende.friends;

import de.swlegende.friends.config.FriendConfig;
import de.swlegende.friends.database.DatabaseManager;
import de.swlegende.friends.database.FriendRepository;
import de.swlegende.friends.model.FriendModels.FriendSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class FriendRepositoryTest {

    @Test
    void fullFriendLifecycleOnSqlite(@TempDir Path tempDir) throws Exception {
        Logger logger = LoggerFactory.getLogger(FriendRepositoryTest.class);
        FriendConfig config = new FriendConfig(tempDir, logger);
        config.load();

        DatabaseManager db = new DatabaseManager(config, logger);
        db.initialize();
        try {
            FriendRepository repo = new FriendRepository(db);
            UUID a = UUID.randomUUID();
            UUID b = UUID.randomUUID();
            long now = System.currentTimeMillis();

            repo.upsertPlayer(a, "SWLegende", now, "texA", "sigA");
            repo.upsertPlayer(b, "cheatwrld", now, "texB", "sigB");

            assertTrue(repo.findPlayerByName("swlegende").isPresent());
            assertEquals("texA", repo.findPlayerByUuid(a).orElseThrow().skinTextures());

            // Request & Accept
            assertFalse(repo.hasRequest(a, b));
            repo.createRequest(a, b, now);
            assertTrue(repo.hasRequest(a, b));
            assertEquals(1, repo.listIncomingRequests(b).size());

            assertTrue(repo.deleteRequest(a, b));
            repo.addFriendship(a, b, now);
            assertTrue(repo.areFriends(a, b));
            assertTrue(repo.areFriends(b, a));
            assertEquals(1, repo.countFriends(a));
            assertEquals(1, repo.listFriends(a).size());

            // Status & Settings
            repo.updateStatus(a, "Live auf Twitch!", now);
            assertEquals("Live auf Twitch!", repo.findPlayerByUuid(a).orElseThrow().statusText());

            FriendSettings defaults = repo.getSettings(a);
            assertEquals("1111", defaults.toBitString());
            repo.saveSettings(new FriendSettings(a, true, false, true, false));
            assertEquals("1010", repo.getSettings(a).toBitString());

            // Remove
            assertTrue(repo.removeFriendship(a, b));
            assertFalse(repo.areFriends(a, b));
            assertFalse(repo.areFriends(b, a));
        } finally {
            db.close();
        }
    }
}
