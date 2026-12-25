package com.mystipixel.royalbank.service;

import com.mystipixel.royalbank.config.ItemRequirement;
import com.mystipixel.royalbank.config.LevelManager;
import com.mystipixel.royalbank.hooks.VaultHook;
import com.mystipixel.royalbank.message.MessageManager;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.logging.Level;

/** death-loss: a share of the purse is lost on death. The bank is never touched. */
public final class DeathLoss implements Listener {

    private static final List<String> NUMBERS = List.of("percent", "safe-amount", "max-loss");
    private static final String BYPASS = "royalbank.deathloss.bypass";

    private final JavaPlugin plugin;
    private final VaultHook vault;
    private final MessageManager messages;
    private final LevelManager levels;
    private final BankService bank;
    private List<ItemRequirement> protection = List.of();

    public DeathLoss(JavaPlugin plugin, VaultHook vault, MessageManager messages, LevelManager levels, BankService bank) {
        this.plugin = plugin;
        this.vault = vault;
        this.messages = messages;
        this.levels = levels;
        this.bank = bank;
    }

    /** Reads the protection items; the other settings are read at each death. */
    public void reload() {
        FileConfiguration config = plugin.getConfig();
        List<String> raw = config.getBoolean("death-loss.enabled", false)
                ? config.getStringList("death-loss.protection-items") : List.of();
        for (String number : config.getBoolean("death-loss.enabled", false) ? NUMBERS : List.<String>of()) {
            if (config.isSet("death-loss." + number) && !(config.get("death-loss." + number) instanceof Number)) {
                plugin.getLogger().warning("death-loss." + number + " is not a plain number, so its default is used.");
            }
        }
        protection = raw.stream().map(line -> levels.parseItem("death-loss.protection-items", line)).filter(Objects::nonNull).toList();
        if (protection.size() < raw.size()) {
            plugin.getLogger().warning("death-loss.protection-items has " + (raw.size() - protection.size())
                    + " line(s) that are not valid and protect nobody.");
        }
    }

    // late, so what other plugins did to the drops is seen, and a cancelled death costs nothing
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        FileConfiguration config = plugin.getConfig();
        if (!config.getBoolean("death-loss.enabled", false)) {
            return;
        }
        Player player = event.getEntity();
        // NPC plugins use player entities
        if (player.hasMetadata("NPC") || player.hasPermission(BYPASS)
                || config.getStringList("death-loss.disabled-worlds").contains(player.getWorld().getName())) {
            return;
        }
        Economy economy = vault.getEconomy();
        try {
            double lost = bank.purseRoundedDown(loss(economy.getBalance(player), config.getDouble("death-loss.percent", 50.0),
                    config.getDouble("death-loss.safe-amount", 0.0), config.getDouble("death-loss.max-loss", -1.0)));
            if (lost <= 0.0) {
                return;
            }
            if (useProtection(event, player, config.getBoolean("death-loss.consume-protection-item", true))) {
                messages.send(player, "death-loss.protected", "amount", bank.money(lost));
                return;
            }
            EconomyResponse response = economy.withdrawPlayer(player, lost);
            if (response == null || !response.transactionSuccess()) {
                plugin.getLogger().warning("The economy did not take the death loss of " + bank.money(lost) + " from " + player.getName()
                        + ": " + (response == null ? "no response" : response.errorMessage));
                return;
            }
            messages.send(player, "death-loss.lost", "amount", bank.money(lost));
        } catch (RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.WARNING, "The death loss of " + player.getName() + " failed", e);
        }
    }

    static double loss(double purse, double percent, double safe, double most) {
        if (!Double.isFinite(purse) || !Double.isFinite(percent) || percent <= 0.0) {
            return 0.0;
        }
        double free = purse - Math.max(0.0, safe);
        double lost = Math.min(free, purse * Math.min(percent, 100.0) / 100.0);
        return Math.max(0.0, most >= 0.0 ? Math.min(lost, most) : lost);
    }

    // the items of a dead player are in the inventory when it is kept, and otherwise in the lists of the event
    private boolean useProtection(PlayerDeathEvent event, Player player, boolean consume) {
        for (ItemRequirement item : protection) {
            if (event.getKeepInventory()) {
                ItemStack[] contents = player.getInventory().getContents();
                if (use(Arrays.asList(contents), item, consume, true)) {
                    if (consume) {
                        player.getInventory().setContents(contents);
                    }
                    return true;
                }
            } else if (use(event.getDrops(), item, consume, false) || use(event.getItemsToKeep(), item, consume, false)) {
                return true;
            }
        }
        return false;
    }

    // slots: the list is an inventory, where a used up stack leaves an empty slot
    private boolean use(List<ItemStack> items, ItemRequirement wanted, boolean consume, boolean slots) {
        int held = items.stream().filter(item -> bank.matchesRequirement(item, wanted)).mapToInt(ItemStack::getAmount).sum();
        if (held < wanted.amount()) {
            return false;
        }
        int remaining = consume ? wanted.amount() : 0;
        for (int i = 0; i < items.size() && remaining > 0; i++) {
            ItemStack item = items.get(i);
            if (bank.matchesRequirement(item, wanted)) {
                int taken = Math.min(remaining, item.getAmount());
                remaining -= taken;
                // the list may hold the real item or a copy, so it gets a new one either way
                ItemStack rest = item.clone();
                rest.setAmount(item.getAmount() - taken);
                if (rest.getAmount() > 0) {
                    items.set(i, rest);
                } else if (slots) {
                    items.set(i, null);
                } else {
                    items.remove(i--);
                }
            }
        }
        return true;
    }
}
