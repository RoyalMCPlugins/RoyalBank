package com.mystipixel.royalbank.hooks;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.OptionalInt;

public final class VaultHook {
    private final JavaPlugin plugin;
    private Economy economy;

    public VaultHook(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    public boolean setupEconomy() {
        if (plugin.getServer().getPluginManager().getPlugin("Vault") == null) {
            return false;
        }
        RegisteredServiceProvider<Economy> provider = plugin.getServer().getServicesManager().getRegistration(Economy.class);
        announce(provider);
        if (provider == null) {
            return false;
        }
        economy = provider.getProvider();
        return economy != null;
    }

    /**
     * Vault's current provider. Looked up on every call, so an economy that registers or is replaced
     * after startup (a higher-priority EcoBits currency, say) is used at once; the last one found is
     * kept if Vault briefly has none.
     */
    public Economy getEconomy() {
        RegisteredServiceProvider<Economy> provider = plugin.getServer().getServicesManager().getRegistration(Economy.class);
        announce(provider);
        if (provider != null && provider.getProvider() != null) {
            economy = provider.getProvider();
        }
        return economy;
    }

    /** Digits the economy keeps after the decimal point; empty when it does not round. Main thread. */
    public OptionalInt fractionalDigits() {
        Economy current = getEconomy();
        int digits = current == null ? -1 : current.fractionalDigits();
        return digits < 0 ? OptionalInt.empty() : OptionalInt.of(digits);
    }

    // the economy last named in the log, so a provider is announced once and again only when it changes
    private Economy announced;

    private void announce(RegisteredServiceProvider<Economy> rsp) {
        Economy found = rsp == null ? null : rsp.getProvider();
        if (found != null && found != announced) {
            announced = found;
            plugin.getLogger()
                    .info("Using Vault economy '" + found.getName() + "' from " + rsp.getPlugin().getName() + ".");
        }
    }
}
