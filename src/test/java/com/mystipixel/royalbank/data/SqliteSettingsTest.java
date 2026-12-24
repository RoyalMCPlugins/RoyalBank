package com.mystipixel.royalbank.data;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SqliteSettingsTest {

    @TempDir
    Path dir;

    private BankDatabase database(String type) {
        YamlConfiguration config = new YamlConfiguration();
        config.set("storage.type", type);
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(dir.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getLogger("SqliteSettingsTest"));
        return new BankDatabase(plugin);
    }

    // reads every setting back off a real connection: money must survive a power cut, so synchronous stays FULL
    @Test
    void theOpenDatabaseHasEveryPragma() throws Exception {
        BankDatabase database = database("SQLITE");
        assertTrue(database.connect());
        try (Connection c = database.dataSource().getConnection(); Statement st = c.createStatement()) {
            assertEquals("wal", pragma(st, "journal_mode").toLowerCase());
            assertEquals("2", pragma(st, "synchronous"), "synchronous FULL is 2");
            assertEquals("5000", pragma(st, "busy_timeout"));
            assertEquals("1", pragma(st, "foreign_keys"));
        } finally {
            database.close();
        }
        assertEquals(dir.resolve("bank.db").toFile(), database.getDatabaseFile());
    }

    @Test
    void anUnknownStorageTypeDoesNotOpenAnEmptySqliteFile() {
        BankDatabase database = database("postgres");
        assertFalse(database.connect());
        assertFalse(dir.resolve("bank.db").toFile().exists());
        database.close();
    }

    private static String pragma(Statement st, String name) throws Exception {
        try (ResultSet rs = st.executeQuery("PRAGMA " + name)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
