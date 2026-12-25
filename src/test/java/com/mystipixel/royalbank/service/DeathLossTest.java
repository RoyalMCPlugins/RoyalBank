package com.mystipixel.royalbank.service;

import com.mystipixel.royalbank.config.ItemRequirement;
import com.mystipixel.royalbank.config.LevelManager;
import com.mystipixel.royalbank.config.RequirementType;
import com.mystipixel.royalbank.hooks.VaultHook;
import com.mystipixel.royalbank.message.TestMessages;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DeathLossTest {

    private static final ItemRequirement WARD = new ItemRequirement(RequirementType.ECOITEMS, null, "ecoitems:ward", 2);

    @TempDir
    Path folder;

    private YamlConfiguration config;
    private DeathLoss deaths;
    private BankService bank;
    private Player steve;
    private PlayerDeathEvent death;
    private final List<ItemStack> drops = new ArrayList<>();
    private double purse = 1_000.0;

    @BeforeEach
    void setUp() {
        config = TestMessages.bundledConfig();
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("DeathLossTest"));
        Economy economy = mock(Economy.class);
        when(economy.getBalance(any(OfflinePlayer.class))).thenAnswer(i -> purse);
        when(economy.withdrawPlayer(any(OfflinePlayer.class), anyDouble())).thenAnswer(i -> {
            purse -= i.getArgument(1, Double.class);
            return new EconomyResponse(0, purse, EconomyResponse.ResponseType.SUCCESS, null);
        });
        VaultHook vault = mock(VaultHook.class);
        when(vault.getEconomy()).thenReturn(economy);
        LevelManager levels = mock(LevelManager.class);
        when(levels.parseItem("death-loss.protection-items", "ecoitems:ward:2")).thenReturn(WARD);
        bank = mock(BankService.class);
        when(bank.purseRoundedDown(anyDouble())).thenAnswer(i -> i.getArgument(0));
        when(bank.money(anyDouble())).thenAnswer(i -> "$" + i.getArgument(0));
        deaths = new DeathLoss(plugin, vault, TestMessages.bundled(folder), levels, bank);

        steve = mock(Player.class);
        World world = mock(World.class);
        when(world.getName()).thenReturn("world");
        when(steve.getWorld()).thenReturn(world);
        death = mock(PlayerDeathEvent.class);
        when(death.getEntity()).thenReturn(steve);
        when(death.getDrops()).thenReturn(drops);
        when(death.getItemsToKeep()).thenReturn(new ArrayList<>());
        config.set("death-loss.enabled", true);
    }

    private ItemStack ward(int amount) {
        ItemStack item = mock(ItemStack.class);
        when(item.getAmount()).thenReturn(amount);
        when(item.clone()).thenAnswer(i -> {
            ItemStack[] copy = {mock(ItemStack.class)};
            org.mockito.Mockito.doAnswer(set -> {
                int left = set.getArgument(0);
                when(copy[0].getAmount()).thenReturn(left);
                return null;
            }).when(copy[0]).setAmount(org.mockito.ArgumentMatchers.anyInt());
            return copy[0];
        });
        when(bank.matchesRequirement(item, WARD)).thenReturn(true);
        return item;
    }

    private double purseAfterDeath() {
        deaths.reload();
        deaths.onDeath(death);
        return purse;
    }

    @Test
    void offByDefault() {
        assertEquals(false, TestMessages.bundledConfig().getBoolean("death-loss.enabled"));
        config.set("death-loss.enabled", false);
        assertEquals(1_000.0, purseAfterDeath());
        verify(steve, never()).sendMessage(any(String.class));
    }

    @Test
    void aShareOfThePurseIsLost() {
        config.set("death-loss.percent", 30.0);
        assertEquals(700.0, purseAfterDeath(), 1e-9);
        verify(steve).sendMessage(contains("$300.0"));
    }

    @Test
    void limits() {
        assertEquals(500.0, DeathLoss.loss(1_000.0, 50.0, 0.0, -1.0), 1e-9);
        assertEquals(100.0, DeathLoss.loss(1_000.0, 50.0, 900.0, -1.0), 1e-9);
        assertEquals(0.0, DeathLoss.loss(1_000.0, 50.0, 2_000.0, -1.0), 1e-9);
        assertEquals(20.0, DeathLoss.loss(1_000.0, 50.0, 0.0, 20.0), 1e-9);
        assertEquals(1_000.0, DeathLoss.loss(1_000.0, 250.0, 0.0, -1.0), 1e-9);
        assertEquals(0.0, DeathLoss.loss(1_000.0, -5.0, 0.0, -1.0), 1e-9);
        assertEquals(0.0, DeathLoss.loss(-10.0, 50.0, 0.0, -1.0), 1e-9);
        assertEquals(0.0, DeathLoss.loss(1_000.0, Double.NaN, 0.0, -1.0), 1e-9);
    }

    @Test
    void theBypassPermissionAndDisabledWorldsCostNothing() {
        config.set("death-loss.disabled-worlds", List.of("world"));
        assertEquals(1_000.0, purseAfterDeath());
        config.set("death-loss.disabled-worlds", List.of());
        when(steve.hasPermission("royalbank.deathloss.bypass")).thenReturn(true);
        assertEquals(1_000.0, purseAfterDeath());
    }

    @Test
    void aProtectionItemIsUsedUpFromTheDrops() {
        config.set("death-loss.protection-items", List.of("ecoitems:ward:2"));
        ItemStack other = mock(ItemStack.class);
        drops.addAll(List.of(ward(1), other, ward(3)));
        assertEquals(1_000.0, purseAfterDeath());
        assertEquals(2, drops.size(), "the first stack is gone");
        assertEquals(other, drops.getFirst());
        assertEquals(2, drops.get(1).getAmount());

        drops.clear();
        drops.add(ward(1));
        assertEquals(500.0, purseAfterDeath(), "one is not enough");
        assertEquals(1, drops.size());
    }

    @Test
    void aProtectionItemInAKeptInventory() {
        config.set("death-loss.protection-items", List.of("ecoitems:ward:2"));
        when(death.getKeepInventory()).thenReturn(true);
        PlayerInventory inventory = mock(PlayerInventory.class);
        ItemStack[] contents = {null, ward(2)};
        when(inventory.getContents()).thenReturn(contents);
        when(steve.getInventory()).thenReturn(inventory);
        config.set("death-loss.consume-protection-item", false);
        assertEquals(1_000.0, purseAfterDeath());
        verify(inventory, never()).setContents(any());
        config.set("death-loss.consume-protection-item", true);
        assertEquals(1_000.0, purseAfterDeath());
        verify(inventory).setContents(contents);
        assertEquals(Arrays.asList(null, null), Arrays.asList(contents));
    }
}
