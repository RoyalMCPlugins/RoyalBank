package com.mystipixel.royalbank.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LevelManagerTest {

    private final YamlConfiguration config = new YamlConfiguration();
    private final LevelManager levels;

    LevelManagerTest() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getConfig()).thenAnswer(invocation -> config);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("LevelManagerTest"));
        levels = new LevelManager(plugin);
    }

    private void level(int number, List<String> items) {
        config.set("levels." + number + ".name", "Level " + number);
        config.set("levels." + number + ".max-balance", 1000.0 * number);
        config.set("levels." + number + ".upgrade-cost.money", 10.0);
        config.set("levels." + number + ".upgrade-cost.items", items);
    }

    @Test
    void aMistypedItemLineDisablesThatUpgradeInsteadOfMakingItCheaper() {
        level(1, List.of());
        level(2, List.of("minecraft:GOLD_BLOCK:64"));
        level(3, List.of("minecraft:GOLD_BLOK:320"));

        assertTrue(levels.reload());

        assertFalse(levels.isUpgradeDisabled(2));
        assertTrue(levels.isUpgradeDisabled(3));
        assertEquals(1, levels.getLevel(2).orElseThrow().itemRequirements().size());
        assertTrue(levels.getProblems().stream().anyMatch(p -> p.contains("level 3")), levels.getProblems().toString());
    }

    @Test
    void aReloadWithoutLevelsKeepsTheLevelsAlreadyLoaded() {
        level(1, List.of());
        level(2, List.of());
        assertTrue(levels.reload());

        config.set("levels", null);
        assertFalse(levels.reload());

        assertEquals(List.of(1, 2), levels.getOrderedLevelNumbers());
        assertFalse(levels.getProblems().isEmpty());
    }

    @Test
    void fixingTheLineEnablesTheUpgradeAgain() {
        level(1, List.of());
        level(2, List.of("minecraft:NOPE:1"));
        levels.reload();
        assertTrue(levels.isUpgradeDisabled(2));

        level(2, List.of("minecraft:DIAMOND:1"));
        levels.reload();
        assertFalse(levels.isUpgradeDisabled(2));
        assertTrue(levels.getProblems().isEmpty());
    }

    @Test
    void anUnreadableMoneyCostDisablesTheUpgradeInsteadOfMakingItFree() {
        level(1, List.of());
        level(2, List.of());
        level(3, List.of());
        level(4, List.of());
        config.set("levels.2.upgrade-cost.money", "5,000 coins");
        config.set("levels.3.upgrade-cost.money", "2.5m");
        config.set("levels.4.upgrade-cost.money", -5.0);

        assertTrue(levels.reload());

        assertTrue(levels.isUpgradeDisabled(2));
        assertFalse(levels.isUpgradeDisabled(3));
        assertEquals(2_500_000.0, levels.getLevel(3).orElseThrow().upgradeMoneyCost());
        assertTrue(levels.isUpgradeDisabled(4));
    }

    @Test
    void ecoStyleItemLinesAreAccepted() {
        level(1, List.of());
        level(2, List.of("ecoarmor:set_young_helmet 2", "minecraft:diamond 16"));
        assertTrue(levels.reload());
        assertFalse(levels.isUpgradeDisabled(2));
        List<ItemRequirement> items = levels.getLevel(2).orElseThrow().itemRequirements();
        assertEquals("ecoarmor:set_young_helmet", items.get(0).customItemId());
        assertEquals(2, items.get(0).amount());
        assertEquals(16, items.get(1).amount());
    }
}
