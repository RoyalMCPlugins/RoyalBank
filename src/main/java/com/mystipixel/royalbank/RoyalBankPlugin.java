package com.mystipixel.royalbank;

import com.mystipixel.royalbank.command.BankCommand;
import com.mystipixel.royalbank.command.SkyblockStaffCommand;
import com.mystipixel.royalbank.service.BalanceMover;
import com.mystipixel.royalbank.service.BalanceRefresher;
import com.mystipixel.royalbank.service.BankService;
import com.mystipixel.royalbank.service.DeathLoss;
import com.mystipixel.royalbank.service.Leaderboard;
import com.mystipixel.royalbank.config.ConfigValidator;
import com.mystipixel.royalbank.config.LevelManager;
import com.mystipixel.royalbank.data.BankDatabase;
import com.mystipixel.royalbank.gui.BankGui;
import com.mystipixel.royalbank.gui.TextInput;
import com.mystipixel.royalbank.hooks.EconGuardAuditSink;
import com.mystipixel.royalbank.hooks.RoyalBankPlaceholderExpansion;
import com.mystipixel.royalbank.hooks.SkyblockBank;
import com.mystipixel.royalbank.hooks.VaultHook;
import com.mystipixel.royalbank.message.MessageManager;
import com.mystipixel.royalbank.util.Text;
import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.config.ConfigFile;
import com.mystipixel.royalcommon.config.MissingKeys;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.MainQueue;
import com.mystipixel.royalcommon.storage.ServerId;
import com.mystipixel.royalcommon.util.Startup;
import net.milkbowl.vault.economy.Economy;
import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.event.server.ServiceRegisterEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class RoyalBankPlugin extends JavaPlugin {

    // identifies the plugin, not the server, so it is fixed rather than configurable
    private static final int BSTATS_PLUGIN_ID = 31375;
    // longer than storage.mysql.lock-wait-seconds, so a statement waiting for a row lock can still end by itself
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(15);
    private static final long TICKS_PER_DAY = 20L * 60 * 60 * 24;
    private ConfigFile config;
    private VaultHook vaultHook;
    private BankDatabase database;
    private DeathLoss deathLoss;
    private LevelManager levelManager;
    private BankService bankService;
    private MainQueue mainQueue;
    private DbExecutor dbExecutor;
    private BalanceRefresher balanceRefresher;
    private Leaderboard leaderboard;
    private BukkitTask interestTimer;
    private BankGui bankGui;
    private TextInput textInput;
    private MessageManager messageManager;
    private RoyalBankPlaceholderExpansion placeholderExpansion;
    private Metrics metrics;
    private BalanceMover balanceMover;
    private SkyblockStaffCommand skyblockStaff;
    private boolean fullyEnabled = false;

    @Override
    public void onEnable() {
        this.config = ConfigFile.of(this, "config.yml").noDefaultsUnder("levels").build();
        try {
            config.load();
            addNewSettings();
        } catch (BadYamlException broken) {
            // running on the shipped levels, caps and interest rates would be worse than not running
            Startup.fail(this, "Could not start", broken);
            return;
        }
        this.messageManager = new MessageManager(this);
        this.vaultHook = new VaultHook(this);

        this.levelManager = new LevelManager(this);
        this.levelManager.reload();

        this.database = new BankDatabase(this);
        if (!database.connect()) {
            getLogger().severe("Could not open the RoyalBank database. Plugin will disable.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // every database call from here on goes through this one ordered thread
        this.mainQueue = MainQueue.bukkit(this);
        this.dbExecutor = new DbExecutor(getName(), mainQueue, getLogger());
        int startingLevel = levelManager.getStartingLevel();
        dbExecutor.submit("migrate shared bank accounts", () -> database.migrateSharedAccountsToPlayerBanks(startingLevel));
        this.balanceMover = new BalanceMover(database, new SkyblockBank.OnServer(this), dbExecutor, messageManager, getLogger(),
                serverId(), amount -> Text.money(amount, getConfig().getString("settings.currency-symbol", "$")),
                ProfileScope.builder(this));
        this.skyblockStaff = new SkyblockStaffCommand(balanceMover, messageManager, getLogger());
        try {
            balanceMover.start();
        } catch (SQLException | IOException exception) {
            Startup.fail(this, "Could not start", exception);
            return;
        }
        if (!balanceMover.bankIsOpen()) {
            stayClosed();
            return;
        }

        if (levelManager.getLevels().isEmpty()) {
            getLogger().severe("No valid RoyalBank levels are configured. Plugin will disable.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        getServer().getPluginManager().registerEvents(new SkyblockWatcher(), this);
        balanceMover.totals().thenAccept(totals -> {
            if (totals.waiting().count() > 0) {
                getLogger().warning(balanceMover.amount(totals.waiting().amount()) + " of players' old balances never reached"
                        + " the Skyblock bank. If RoyalSkyblock was removed from every server on this database, put it back"
                        + " with /royalbankadmin waiting.");
            }
        });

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

    private void addNewSettings() throws BadYamlException {
        try {
            MissingKeys.Result added = MissingKeys.in(config).apply();
            if (!added.keys().isEmpty()) {
                getLogger().info("Added new settings to config.yml: " + String.join(", ", added.keys())
                        + " (backup: " + added.backup().getName() + ").");
            }
        } catch (IOException exception) {
            getLogger().warning("Could not add new settings to config.yml, so they use their defaults: " + exception.getMessage());
        }
    }

    // Bukkit's own config falls back to the jar's defaults when the file does not parse, so it is never used
    @Override
    public FileConfiguration getConfig() {
        return config.yaml();
    }

    @Override
    public void reloadConfig() {
        config.reload();
    }

    @Override
    public void saveConfig() {
        throw new UnsupportedOperationException("config.yml belongs to the server owner");
    }

    private void finishEnable() {
        if (fullyEnabled) {
            return;
        }
        fullyEnabled = true;

        this.bankService = new BankService(this, database, levelManager, vaultHook, messageManager, dbExecutor);
        getServer().getServicesManager().register(
                com.mystipixel.royalbank.api.RoyalBankAPI.class, bankService, this,
                org.bukkit.plugin.ServicePriority.Normal);
        setupAuditSink();
        this.textInput = new TextInput(this, messageManager);
        getServer().getPluginManager().registerEvents(textInput, this);
        this.bankGui = new BankGui(this, bankService, textInput);
        new ConfigValidator(this, levelManager, vaultHook).validate();
        checkUnfinishedPayments();
        getServer().getScheduler().runTaskTimer(this, bankService::retryPayments, 20L * 10, 20L * 10);
        cleanUp();
        getServer().getScheduler().runTaskTimer(this, this::cleanUp, TICKS_PER_DAY, TICKS_PER_DAY);
        this.leaderboard = new Leaderboard(this, database, dbExecutor);
        this.deathLoss = new DeathLoss(this, vaultHook, messageManager, levelManager, bankService);
        getServer().getPluginManager().registerEvents(deathLoss, this);
        startTimers();

        BankCommand bankCommand = new BankCommand(this, bankService, levelManager, bankGui, leaderboard,
                skyblockStaff);
        setCommand("bank", bankCommand);
        setCommand("royalbankadmin", bankCommand);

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

    private <T extends CommandExecutor & TabCompleter> void setCommand(String name, T handler) {
        PluginCommand command = getCommand(name);
        if (command != null) {
            command.setExecutor(handler);
            command.setTabCompleter(handler);
        }
    }

    // RoyalSkyblock's bank is the one players use. No accounts, interest, transfers, menus, placeholders, API or
    // payments from here on; only the old balances are looked after, and staff can.
    private void stayClosed() {
        setCommand("bank", skyblockStaff);
        setCommand("royalbankadmin", skyblockStaff);
        if (balanceMover.skyblockTooOld()) {
            getLogger().severe("RoyalBank is closed because RoyalSkyblock has its own bank, but this RoyalSkyblock is too"
                    + " old to take players' old balances. They stay in RoyalBank until you update RoyalSkyblock.");
        } else {
            getLogger().warning("RoyalBank is closed because RoyalSkyblock has its own bank, which players use with /bank."
                    + " Staff command: /royalbankadmin. See \"RoyalSkyblock\" in the README.");
        }
        balanceMover.totals().thenAcceptAsync(totals -> {
            if (totals.old().count() + totals.waiting().count() > 0) {
                getLogger().info(totals.old().count() + " player(s) still have " + balanceMover.amount(totals.old().amount())
                        + " in RoyalBank, and " + balanceMover.amount(totals.waiting().amount())
                        + " waits to be paid into the Skyblock bank.");
            }
        }, mainQueue);
        balanceMover.payments().thenAcceptAsync(payments -> {
            if (!payments.isEmpty()) {
                getLogger().warning(payments.size() + " bank payment(s) from before were never finished: /royalbankadmin payments");
            }
        }, mainQueue);
        getServer().getScheduler().runTaskTimer(this, balanceMover::retry, 20L * 60, 20L * 60);
        getServer().getScheduler().runTaskTimer(this, () -> dbExecutor.submit("prune payment records", () -> {
            database.prunePaymentRecords();
            return null;
        }), TICKS_PER_DAY, TICKS_PER_DAY);
    }

    // a server that has no name yet still gets one per run, so that others on the database notice it
    private String serverId() {
        try {
            return ServerId.resolve(null, getDataFolder().toPath());
        } catch (IOException | IllegalArgumentException exception) {
            getLogger().log(Level.WARNING, "Could not read or write " + ServerId.FILE_NAME, exception);
            return UUID.randomUUID().toString();
        }
    }

    // RoyalSkyblock loaded into a running server: its players would have two banks until the restart
    private final class SkyblockWatcher implements Listener {
        @EventHandler
        public void onPluginEnable(PluginEnableEvent event) {
            if (event.getPlugin().getName().equals("RoyalSkyblock")) {
                getLogger().severe("RoyalSkyblock was added to the running server and has its own bank. RoyalBank switches"
                        + " itself off; restart the server to have players' balances moved.");
                getServer().getScheduler().runTask(RoyalBankPlugin.this,
                        () -> getServer().getPluginManager().disablePlugin(RoyalBankPlugin.this));
            }
        }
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

    private void startTimers() {
        if (bankService == null) {
            return;
        }
        leaderboard.start();
        deathLoss.reload();
        if (interestTimer != null) {
            interestTimer.cancel();
            interestTimer = null;
        }
        if (getConfig().getBoolean("interest.auto-pay", false)) {
            interestTimer = getServer().getScheduler().runTaskTimer(this, bankService::payDueInterest, 20L * 60, 20L * 60);
        }
    }

    /** Null on SQLite. */
    public BalanceRefresher getBalanceRefresher() {
        return balanceRefresher;
    }

    @Override
    public void onDisable() {
        if (balanceMover != null) {
            balanceMover.stop();
        }
        if (balanceRefresher != null) {
            balanceRefresher.stop();
        }
        if (bankService != null) {
            bankService.close();
            bankService.retryPayments();
        }
        if (dbExecutor != null) {
            // actions in flight still finish, including a payout or a put-back that follows their transaction
            mainQueue.finish(dbExecutor, SHUTDOWN_TIMEOUT);
        }
        if (bankService != null) {
            bankService.logUnansweredPayments();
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

    // one tick in, so every economy plugin is up and nobody has joined yet
    private void checkUnfinishedPayments() {
        String serverId;
        long lastAlive;
        try {
            serverId = ServerId.resolve(null, getDataFolder().toPath());
            lastAlive = Files.getLastModifiedTime(getDataFolder().toPath().resolve(ServerId.FILE_NAME)).to(TimeUnit.SECONDS);
        } catch (IOException | IllegalArgumentException exception) {
            getLogger().log(Level.WARNING, "Could not read " + ServerId.FILE_NAME + "; payments an earlier crash left"
                    + " unfinished are not looked at. See /bank admin payments.", exception);
            return;
        }
        boolean mysql = database.type() == BankDatabase.Type.MYSQL;
        long wait = mysql ? 20L * 60 : 1L;
        // the file's time tells the next start when this server last ran
        File heartbeat = new File(getDataFolder(), ServerId.FILE_NAME);
        getServer().getScheduler().runTaskTimer(this, () -> heartbeat.setLastModified(System.currentTimeMillis()), 1L, 20L);
        getServer().getScheduler().runTask(this, () -> bankService.checkUnfinishedPayments(serverId, lastAlive,
                work -> getServer().getScheduler().runTaskLater(this, work, wait)));
        if (mysql) {
            getServer().getScheduler().runTaskTimer(this, bankService::beat, 2L, 20L * 10);
        }
    }

    private void cleanUp() {
        balanceMover.stillOpen();
        pruneTransactionsIfEnabled();
        bankService.pruneTransferNotices();
    }

    private void setupAuditSink() {
        if (getServer().getPluginManager().getPlugin("EconGuard") == null) {
            bankService.keepFlags();
            return;
        }
        EconGuardAuditSink sink = new EconGuardAuditSink(getLogger());
        if (!sink.isBound()) {
            getLogger().warning("EconGuard is installed but has no record(...) bridge this RoyalBank version knows"
                    + " (update EconGuard); using RoyalBank's built-in anti-abuse instead.");
            bankService.keepFlags();
            return;
        }
        bankService.setAuditSink(sink);
        getLogger().info("EconGuard detected; reporting bank activity to the central anti-abuse core.");
    }

    private void setupPlaceholders() {
        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") == null) {
            return;
        }
        placeholderExpansion = new RoyalBankPlaceholderExpansion(this, bankService, leaderboard);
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

    /**
     * @param brokenFiles one line per file that did not parse; those kept what was loaded before
     * @param levelsLoaded false when config.yml had no valid levels, so the levels loaded before were kept
     */
    public record ReloadResult(List<String> brokenFiles, boolean levelsLoaded) {
    }

    public ReloadResult reloadRoyalBank() {
        List<String> broken = new ArrayList<>();
        for (ConfigFile.Reload result : List.of(config.reload(), messageManager.reload())) {
            if (!result.ok()) {
                broken.add(result.problem());
            }
        }
        boolean levelsLoaded = levelManager.reload();
        if (bankGui != null) {
            broken.addAll(bankGui.reload());
        }
        new ConfigValidator(this, levelManager, vaultHook).validate();
        startBalanceRefresher();
        startTimers();
        return new ReloadResult(broken, levelsLoaded);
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
