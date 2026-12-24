package com.mystipixel.royalbank.config;

import com.mystipixel.royalbank.hooks.EcoHook;
import com.mystipixel.royalbank.hooks.VaultHook;
import com.mystipixel.royalbank.util.Amounts;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

public final class ConfigValidator {
    private final JavaPlugin plugin;
    private final LevelManager levelManager;
    private final VaultHook vaultHook;

    public ConfigValidator(JavaPlugin plugin, LevelManager levelManager, VaultHook vaultHook) {
        this.plugin = plugin;
        this.levelManager = levelManager;
        this.vaultHook = vaultHook;
    }

    public void validate() {
        validateMainConfig();
        // gui/*.yml menus are validated by the menu engine at load time
        // next tick: EcoItems registers its items after RoyalBank enables
        Bukkit.getScheduler().runTask(plugin, this::validateCustomItems);
    }

    private void validateCustomItems() {
        EcoHook eco = new EcoHook();
        for (BankLevel level : levelManager.getLevels().values()) {
            for (ItemRequirement requirement : level.itemRequirements()) {
                if (requirement.type() != RequirementType.ECOITEMS) {
                    continue;
                }
                if (!eco.isPresent()) {
                    warn("Level " + level.level() + " needs " + requirement.customItemId()
                            + " but eco is not installed, so nobody can upgrade to it.");
                } else if (eco.resolve(requirement.customItemId(), 1) == null) {
                    warn("Level " + level.level() + " needs " + requirement.customItemId()
                            + ", which no eco plugin provides, so nobody can upgrade to it. Create the item or change the id.");
                }
            }
        }
    }

    private void validateMainConfig() {
        FileConfiguration config = plugin.getConfig();
        int startingLevel = config.getInt("settings.starting-level", 1);
        if (levelManager.getLevel(startingLevel).isEmpty()) {
            warn("settings.starting-level points to missing level " + startingLevel + ".");
        }
        if (config.getDouble("settings.amount-limits.min-transaction", 0.01) <= 0.0) {
            warn("settings.amount-limits.min-transaction should be greater than 0.");
        }
        if (config.getDouble("settings.amount-limits.max-transaction", 0.0) <= 0.0) {
            warn("settings.amount-limits.max-transaction should be greater than 0.");
        }
        if (config.isSet("settings.interest-cooldown-hours") && config.getLong("settings.interest-cooldown-hours") < 1) {
            warn("settings.interest-cooldown-hours must be at least 1; using 1 hour.");
        }
        int decimals = Amounts.decimals(plugin);
        vaultHook.fractionalDigits().ifPresent(digits -> {
            if (digits < decimals) {
                warn("settings.amount-limits.decimal-places is " + decimals + " but the economy keeps only " + digits
                        + " decimals. Deposits and withdrawals are rounded down to what the economy can move.");
            }
        });
        if (config.getInt("transactions.max-per-player", 100) < 10) {
            warn("transactions.max-per-player is very low; players may lose visible history quickly.");
        }

        double previousMaxBalance = -1.0;
        for (BankLevel level : levelManager.getLevels().values()) {
            if (level.maxBalance() <= 0.0) {
                warn("Level " + level.level() + " has max-balance <= 0.");
            }
            if (previousMaxBalance > level.maxBalance()) {
                warn("Level " + level.level() + " has lower max-balance than the previous configured level.");
            }
            previousMaxBalance = level.maxBalance();
            validateTranches(level);
        }
    }

    private void validateTranches(BankLevel level) {
        double lastTo = -1.0;
        double potentialInterest = 0.0;
        boolean hasTranches = !level.interestTranches().isEmpty();
        for (InterestTranche tranche : level.interestTranches()) {
            if (tranche.from() < lastTo) {
                warn("Level " + level.level() + " has overlapping interest tranches near " + tranche.from() + ".");
            }
            if (tranche.percent() <= 0.0) {
                warn("Level " + level.level() + " has an interest tranche with percent <= 0.");
            }
            potentialInterest += Math.max(0.0, tranche.to() - tranche.from()) * (tranche.percent() / 100.0);
            lastTo = tranche.to();
        }

        // dead earning zone: balances above the top tranche earn nothing extra and the cap is out of
        // reach; the 5% slack keeps configs that nearly reach the cap quiet
        if (hasTranches && lastTo < level.maxBalance()) {
            double cap = effectiveInterestCap(level);
            if (potentialInterest < cap * 0.95) {
                warn("Level " + level.level() + " interest tranches stop at " + lastTo
                        + " but max-balance is " + level.maxBalance()
                        + "; balances above " + lastTo + " earn no extra interest. Extend the top tranche to cover max-balance.");
            }
        }
    }

    private double effectiveInterestCap(BankLevel level) {
        double cap = level.maxInterest() < 0.0 ? Double.MAX_VALUE : level.maxInterest();
        if (plugin.getConfig().getBoolean("settings.max-daily-interest.enabled", true)) {
            double globalCap = plugin.getConfig().getDouble("settings.max-daily-interest.amount", Double.MAX_VALUE);
            if (globalCap >= 0.0) {
                cap = Math.min(cap, globalCap);
            }
        }
        return cap;
    }

    private void warn(String message) {
        plugin.getLogger().warning("Config warning: " + message);
    }
}
