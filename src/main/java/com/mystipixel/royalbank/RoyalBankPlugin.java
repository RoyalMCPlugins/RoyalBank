package com.mystipixel.royalbank;

import com.mystipixel.royalbank.command.BankCommand;
import com.mystipixel.royalbank.service.BalanceRefresher;
import com.mystipixel.royalbank.service.BankService;
import com.mystipixel.royalbank.service.MainQueue;
import com.mystipixel.royalbank.config.ConfigValidator;
import com.mystipixel.royalbank.config.LevelManager;
import com.mystipixel.royalbank.data.BankDatabase;
import com.mystipixel.royalbank.gui.BankGui;
import com.mystipixel.royalbank.gui.TextInput;
import com.mystipixel.royalbank.hooks.RoyalBankPlaceholderExpansion;
import com.mystipixel.royalbank.hooks.VaultHook;
import com.mystipixel.royalbank.message.MessageManager;
import com.mystipixel.royalcommon.storage.DbExecutor;
import net.milkbowl.vault.economy.Economy;
import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServiceRegisterEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.time.Duration;

public final class RoyalBankPlugin extends JavaPlugin {

    // identifies the plugin, not the server, so it is fixed rather than configurable
    private static final int BSTATS_PLUGIN_ID = 31375;
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(10);
    private VaultHook vaultHook;
    private BankDatabase database;
    private LevelManager levelManager;
    private BankService bankService;
    private MainQueue mainQueue;
    private DbExecutor dbExecutor;
    private BalanceRefresher balanceRefresher;
    private BankGui bankGui;
    private TextInput textInput;
    private MessageManager messageManager;
    private RoyalBankPlaceholderExpansion placeholderExpansion;
    private Metrics metrics;
    private boolean fullyEnabled = false;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        saveDefaultGuiFiles();
        this.messageManager = new MessageManager(this);
        this.vaultHook = new VaultHook(this);

        this.levelManager = new LevelManager(this);
        this.levelManager.reload();
        if (levelManager.getLevels().isEmpty()) {
            getLogger().severe("No valid RoyalBank levels are configured. Plugin will disable.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.database = new BankDatabase(this);
        if (!database.connect()) {
            getLogger().severe("Could not open the RoyalBank SQLite database. Plugin will disable.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // the economy provider (EssentialsX, CMI, an EcoBits currency) can register after we enable,
        // so wait for it instead of disabling
        if (vaultHook.setupEconomy()) {
            finishEnable();
        } else {
            getLogger().warning("No Vault economy provider found yet. RoyalBank is waiting for one to register"
                    + " (install an economy plugin, or enable vault:true on a currency). /bank is unavailable until then.");
            getServer().getPluginManager().registerEvents(new EconomyWaiter(), this);
            // in case the provider registered before our listener was active
            getServer().getScheduler().runTaskLater(this, this::tryLateEnable, 100L);
        }
    }

    private void finishEnable() {
        if (fullyEnabled) {
            return;
        }
        fullyEnabled = true;

        // every database call after connect() goes through this one ordered thread
        this.mainQueue = MainQueue.bukkit(this);
        this.dbExecutor = new DbExecutor(getName(), mainQueue, getLogger());
        this.bankService = new BankService(this, database, levelManager, vaultHook, messageManager, dbExecutor);
        int startingLevel = levelManager.getStartingLevel();
        dbExecutor.submit("migrate shared bank accounts", () -> database.migrateSharedAccountsToPlayerBanks(startingLevel));
        getServer().getServicesManager().register(
                com.mystipixel.royalbank.api.RoyalBankAPI.class, bankService, this,
                org.bukkit.plugin.ServicePriority.Normal);
        setupAuditSink();
        this.textInput = new TextInput(this, messageManager);
        getServer().getPluginManager().registerEvents(textInput, this);
        this.bankGui = new BankGui(this, bankService, textInput);
        new ConfigValidator(this, levelManager).validate();
        pruneTransactionsIfEnabled();

        BankCommand bankCommand = new BankCommand(this, bankService, levelManager, bankGui);
        PluginCommand command = getCommand("bank");
        if (command != null) {
            command.setExecutor(bankCommand);
            command.setTabCompleter(bankCommand);
        }

        getServer().getPluginManager().registerEvents(bankService, this);
        getServer().getPluginManager().registerEvents(bankGui, this);
        setupPlaceholders();
        setupMetrics();

        // players already online after a live reload
        for (Player player : getServer().getOnlinePlayers()) {
            bankService.loadAccount(player);
        }
        setupBalanceRefresher();

        getLogger().info("RoyalBank enabled with " + levelManager.getLevels().size() + " configured levels.");
    }

    private void tryLateEnable() {
        if (fullyEnabled) {
            return;
        }
        if (vaultHook.setupEconomy()) {
            finishEnable();
        } else {
            getLogger().severe("Still no Vault economy provider after waiting. Install an economy plugin"
                    + " (e.g. EssentialsX) or enable vault:true on an EcoBits currency, then run /reload confirm or restart.");
        }
    }

    private final class EconomyWaiter implements Listener {
        @EventHandler
        public void onServiceRegister(ServiceRegisterEvent event) {
            if (!fullyEnabled && event.getProvider().getService() == Economy.class && vaultHook.setupEconomy()) {
                getLogger().info("Vault economy provider detected. Finishing RoyalBank startup.");
                finishEnable();
            }
        }
    }

    // SQLite is one server's own file, so nothing else changes its rows and the cache needs no refresh
    private void setupBalanceRefresher() {
        if (database.type() != BankDatabase.Type.MYSQL) {
            return;
        }
        balanceRefresher = new BalanceRefresher(bankService.accountCache(), database, dbExecutor);
        startBalanceRefresher();
    }

    private void startBalanceRefresher() {
        if (balanceRefresher == null) {
            return;
        }
        balanceRefresher.stop();
        int seconds = getConfig().getInt("storage.refresh-seconds", 5);
        if (seconds > 0) {
            balanceRefresher.start(this, seconds);
        }
    }

    /** Null on SQLite. */
    public BalanceRefresher getBalanceRefresher() {
        return balanceRefresher;
    }

    @Override
    public void onDisable() {
        if (balanceRefresher != null) {
            balanceRefresher.stop();
        }
        if (bankService != null) {
            bankService.close();
        }
        if (dbExecutor != null) {
            // actions in flight still finish, including a payout or a put-back that follows their transaction
            mainQueue.finish(dbExecutor, SHUTDOWN_TIMEOUT);
        }
        if (textInput != null) {
            textInput.shutdown();
        }
        if (placeholderExpansion != null) {
            placeholderExpansion.unregister();
            placeholderExpansion = null;
        }
        if (database != null) {
            database.close();
        }
    }

    private void saveDefaultGuiFiles() {
        saveGuiResource("main.yml");
        saveGuiResource("deposit.yml");
        saveGuiResource("withdraw.yml");
        saveGuiResource("transactions.yml");
        saveGuiResource("confirm-upgrade.yml");
    }

    private void saveGuiResource(String fileName) {
        java.io.File file = new java.io.File(getDataFolder(), "gui/" + fileName);
        if (!file.exists()) {
            saveResource("gui/" + fileName, false);
        }
    }

    // EconGuardAuditSink is only loaded inside this guard, so RoyalBank runs without EconGuard
    private void setupAuditSink() {
        if (getServer().getPluginManager().getPlugin("EconGuard") == null) {
            return;
        }
        try {
            var sink = new com.mystipixel.royalbank.hooks.EconGuardAuditSink(getLogger());
            if (!sink.isBound()) {
                getLogger().warning("EconGuard is installed but has no record(...) bridge this RoyalBank version knows"
                        + " (update EconGuard); using RoyalBank's built-in anti-abuse instead.");
                return;
            }
            bankService.setAuditSink(sink);
            getLogger().info("EconGuard detected; reporting bank activity to the central anti-abuse core.");
        } catch (Throwable throwable) {
            getLogger().warning("EconGuard present but its hook failed to load (" + throwable.getMessage()
                    + "); using RoyalBank's built-in anti-abuse instead.");
        }
    }

    private void setupPlaceholders() {
        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") == null) {
            return;
        }
        placeholderExpansion = new RoyalBankPlaceholderExpansion(this, bankService);
        placeholderExpansion.register();
        getLogger().info("PlaceholderAPI placeholders registered with identifier %royalbank_...%. ");
    }

    private void setupMetrics() {

        this.metrics = new Metrics(this, BSTATS_PLUGIN_ID);
        metrics.addCustomChart(new SimplePie("account_tiers_configured", () -> String.valueOf(levelManager.getLevels().size())));
        metrics.addCustomChart(new SimplePie("interest_cooldown_hours", () -> String.valueOf(getConfig().getLong("settings.interest-cooldown-hours", 31L))));
        metrics.addCustomChart(new SimplePie("first_deposit_bonus_enabled", () -> String.valueOf(getConfig().getBoolean("settings.first-deposit-bonus.enabled", true))));
        metrics.addCustomChart(new SimplePie("upgrade_unlock_enabled", () -> String.valueOf(getConfig().getDouble("settings.upgrade-unlock-combined-balance", 0.0) > 0.0)));
    }

    /** False when config.yml had no valid levels, so the levels loaded before were kept (or none exist). */
    public boolean reloadRoyalBank() {
        reloadConfig();
        messageManager.reload();
        boolean levelsLoaded = levelManager.reload();
        if (!levelsLoaded && levelManager.getLevels().isEmpty()) {
            getLogger().severe("Reload failed: no valid RoyalBank levels are configured. Keeping plugin enabled, but bank actions may fail until config is fixed.");
        }
        if (bankGui != null) {
            bankGui.reload();
        }
        new ConfigValidator(this, levelManager).validate();
        startBalanceRefresher();
        return levelsLoaded;
    }

    public BankDatabase getDatabase() {
        return database;
    }

    public MessageManager getMessageManager() {
        return messageManager;
    }

    private void pruneTransactionsIfEnabled() {
        if (bankService == null || !getConfig().getBoolean("transactions.prune-on-startup", true)) {
            return;
        }
        int maxPerPlayer = getConfig().getInt("transactions.max-per-player", 100);
        bankService.pruneTransactions(maxPerPlayer).thenAccept(removed -> {
            if (removed > 0) {
                getLogger().info("Pruned " + removed + " old bank transactions. Keeping newest " + maxPerPlayer + " per player.");
            }
        });
    }
}
