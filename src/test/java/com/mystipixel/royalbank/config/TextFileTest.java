package com.mystipixel.royalbank.config;

import com.mystipixel.royalbank.message.TestMessages;
import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.config.ConfigFile;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// A YAML mistake in a server's own files: never replaced, never silently swapped for the shipped values.
class TextFileTest {

    private static final String BROKEN = "prefix: \"&aMine\n  other: [\n";

    @TempDir
    Path dir;
    private final JavaPlugin plugin = mock(JavaPlugin.class);

    @BeforeEach
    void setUp() {
        when(plugin.getDataFolder()).thenReturn(dir.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getLogger("TextFileTest"));
        when(plugin.getResource(anyString())).thenAnswer(i -> getClass().getClassLoader()
                .getResourceAsStream(i.getArgument(0, String.class)));
    }

    @Test
    void aFileBrokenAtStartupRunsOnShippedTextsAndIsNotTouched() throws Exception {
        Path file = Files.writeString(dir.resolve("messages.yml"), BROKEN);
        TextFile texts = new TextFile(plugin, "messages.yml");
        assertEquals("&6&lRoyalBank &8» &r", texts.yaml().getString("prefix"));
        assertEquals(BROKEN, Files.readString(file));

        Files.writeString(file, "prefix: \"&aMine\"\n");
        assertTrue(texts.reload().ok());
        assertEquals("&aMine", texts.yaml().getString("prefix"));
    }

    @Test
    void aFileBrokenLaterKeepsTheTextsLoadedBefore() throws Exception {
        Path file = Files.writeString(dir.resolve("messages.yml"), "prefix: \"&aMine\"\n");
        TextFile texts = new TextFile(plugin, "messages.yml");
        Files.writeString(file, BROKEN);
        ConfigFile.Reload result = texts.reload();
        assertFalse(result.ok());
        assertTrue(result.problem().startsWith("messages.yml line "), result.problem());
        assertEquals("&aMine", texts.yaml().getString("prefix"));
    }

    @Test
    void aMissingMenuIsWrittenOut() throws Exception {
        new TextFile(plugin, "gui/main.yml");
        assertEquals(TestMessages.resource("gui/main.yml"), Files.readString(dir.resolve("gui/main.yml")));
    }

    // the same builder RoyalBankPlugin uses: a level without tranches must use its flat percent, not lose its interest
    @Test
    void aLevelWithoutTranchesFallsBackToItsFlatPercent() throws Exception {
        Files.writeString(dir.resolve("config.yml"), """
                levels:
                  1:
                    max-balance: 1000
                    daily-interest-percent: 5.0
                """);
        ConfigFile config = ConfigFile.of(plugin, "config.yml").noDefaultsUnder("levels").build();
        config.load();
        when(plugin.getConfig()).thenReturn(config.yaml());
        LevelManager levels = new LevelManager(plugin);
        assertTrue(levels.reload());
        assertEquals(1, levels.getLevels().size());
        assertEquals(50.0, levels.getLevel(1).orElseThrow().interestTranches().getFirst().calculate(1000.0), 1e-9);

        Files.writeString(dir.resolve("config.yml"), BROKEN);
        assertThrows(BadYamlException.class, () -> ConfigFile.of(plugin, "config.yml").build().load());
    }
}
