package com.mystipixel.royalbank.service;

import com.mystipixel.royalbank.config.BankLevel;
import com.mystipixel.royalbank.config.ItemRequirement;
import com.mystipixel.royalbank.config.InterestTranche;
import com.mystipixel.royalbank.config.LevelManager;
import com.mystipixel.royalbank.api.AccountView;
import com.mystipixel.royalbank.api.BankResult;
import com.mystipixel.royalbank.api.BankSnapshot;
import com.mystipixel.royalbank.api.RoyalBankAPI;
import com.mystipixel.royalbank.api.TransactionView;
import com.mystipixel.royalbank.api.UpgradeView;
import com.mystipixel.royalbank.api.event.BankInterestEvent;
import com.mystipixel.royalbank.api.event.BankTransactionEvent;
import com.mystipixel.royalbank.api.event.BankUpgradeEvent;
import com.mystipixel.royalbank.config.RequirementType;
import com.mystipixel.royalbank.data.BankAccount;
import com.mystipixel.royalbank.data.BankDatabase;
import com.mystipixel.royalbank.data.BankTransaction;
import com.mystipixel.royalbank.data.Payment;
import com.mystipixel.royalbank.data.WaitingBalance;
import com.mystipixel.royalbank.data.WaitingBalances;
import com.mystipixel.royalbank.data.CoopContribution;
import com.mystipixel.royalbank.hooks.EcoHook;
import com.mystipixel.royalbank.hooks.VaultHook;
import com.mystipixel.royalbank.message.MessageManager;
import com.mystipixel.royalbank.security.AbuseMonitor;
import com.mystipixel.royalbank.util.Amounts;
import com.mystipixel.royalbank.util.Text;
import com.mystipixel.royalcommon.hooks.MayorsModifiers;
import com.mystipixel.royalcommon.storage.BusyGuard;
import com.mystipixel.royalcommon.storage.DbExecutor;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.regex.Pattern;

/**
 * Every bank action runs its database transaction on the plugin's database thread and its Vault, cache, chat
 * and audit steps on the main thread. Actions return a future completed on the main thread. Money always
 * leaves its old home before it reaches the new one; {@link PursePayments} finishes or reverses what is half done.
 */
public final class BankService implements Listener, RoyalBankAPI {
    private static final long DEFAULT_INTEREST_COOLDOWN_HOURS = 31L;
    // a mayor perk may lower the interest rate, but never below half
    static final double MAYOR_INTEREST_MIN = 0.5;
    static final double DEFAULT_MAYOR_INTEREST_MAX = 2.0;
    private static final String MAYOR_INTEREST_KEY = "bank_interest";
    // how long a login waits for its account before joining without it (it is then loaded after the join)
    private static final long LOGIN_LOAD_TIMEOUT_SECONDS = 10L;
    private static final long JOIN_RETRY_TICKS = 20L * 30;
    // a login that never turned into a join (kicked, banned) leaves its preloaded row this long at most
    private static final long PRELOAD_KEEP_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final int PRUNE_BATCH = 200;
    private static final int NOTICE_LINES = 5;
    private static final long AUTO_PAY_RETRY_SECONDS = 3600L;
    private static final String MAYOR_UPGRADE_KEY = "upgrade_cost";

    private static final Pattern PERCENT = Pattern.compile("\\d{1,3}(?:\\.\\d+)?%");

    private final JavaPlugin plugin;
    private final BankDatabase database;
    private final LevelManager levelManager;
    private final VaultHook vaultHook;
    private final AbuseMonitor abuseMonitor;
    private final MessageManager messages;
    private final DbExecutor db;
    private final MayorsModifiers mayors;
    private AuditSink auditSink;
    private EcoHook eco;

    // online players only, for display; every change writes the DB first, then refreshes this from the committed row
    private final AccountCache cache = new AccountCache();
    // one action at a time per player (the purse for shared accounts)
    private final BusyGuard<UUID> busy = new BusyGuard<>();
    private final Map<UUID, Preloaded> preloaded = new ConcurrentHashMap<>();
    private final PursePayments payments;
    private final Map<UUID, Long> autoPayRetryAt = new ConcurrentHashMap<>();
    private volatile boolean closed;

    private record Preloaded(BankAccount account, long loadedAt) {
    }

    public BankService(JavaPlugin plugin, BankDatabase database, LevelManager levelManager, VaultHook vaultHook,
                       MessageManager messages, DbExecutor db) {
        this.plugin = plugin;
        this.database = database;
        this.levelManager = levelManager;
        this.vaultHook = vaultHook;
        this.messages = messages;
        this.db = db;
        this.mayors = new MayorsModifiers(plugin.getLogger());
        this.abuseMonitor = new AbuseMonitor(plugin, messages);
        this.auditSink = new LocalAuditSink(abuseMonitor);
        this.payments = new PursePayments(database, vaultHook, this::onDb, plugin.getLogger(), this::money, messages::sendResult);
    }

    public AccountCache accountCache() {
        return cache;
    }

    public AbuseMonitor getAbuseMonitor() {
        return abuseMonitor;
    }

    public void setAuditSink(AuditSink auditSink) {
        this.auditSink = auditSink;
    }

    /** True when EconGuard handles anti-abuse instead of the built-in monitor. */
    public boolean usesExternalAudit() {
        return !(auditSink instanceof LocalAuditSink);
    }

    /** Refuses new actions (they get the busy message); what is already running finishes. For onDisable. */
    public void close() {
        closed = true;
    }

    // work runs on the database thread; stages chained on the result run on the main thread
    private <T> CompletableFuture<T> onDb(String label, Callable<T> work) {
        return db.submit(label, work).whenCompleteAsync((result, failure) -> { }, db.mainThread());
    }

    // for the synchronous API: waits for the database thread, then the chained stages run on the caller's thread
    private <T> CompletableFuture<T> onDbBlocking(String label, Callable<T> work) {
        if (db.isDbThread()) {
            try {
                return CompletableFuture.completedFuture(work.call());
            } catch (Exception e) {
                return CompletableFuture.failedFuture(e);
            }
        }
        try {
            return CompletableFuture.completedFuture(db.submit(label, work).join());
        } catch (CompletionException | CancellationException e) {
            return CompletableFuture.failedFuture(e.getCause() != null ? e.getCause() : e);
        }
    }

    private <T> CompletableFuture<T> onDb(boolean blocking, String label, Callable<T> work) {
        return blocking ? onDbBlocking(label, work) : onDb(label, work);
    }

    // a transaction whose failure (already logged) counts as "not saved", so the caller reverses its first step
    private <R> CompletableFuture<Optional<BankDatabase.Change<R>>> save(boolean blocking, String label,
                                                                         Callable<Optional<BankDatabase.Change<R>>> work) {
        return onDb(blocking, label, work).handle((saved, failure) -> failure == null ? saved : Optional.empty());
    }

    private static <T> CompletableFuture<T> done(T value) {
        return CompletableFuture.completedFuture(value);
    }

    private CompletableFuture<OperationResult> guarded(UUID key, String action, Supplier<CompletableFuture<OperationResult>> work) {
        if (closed || !busy.tryEnter(key)) {
            return done(OperationResult.fail("general.busy"));
        }
        CompletableFuture<OperationResult> running;
        try {
            running = work.get();
        } catch (RuntimeException | LinkageError e) {
            busy.exit(key);
            throw e;
        }
        return running.whenComplete((result, failure) -> {
            busy.exit(key);
            if (failure != null) {
                plugin.getLogger().log(Level.SEVERE, "Bank " + action + " for " + key + " did not finish", failure);
            }
        });
    }

    // the synchronous API's answer when the action itself broke; the cause is already logged
    private static OperationResult resultOf(CompletableFuture<OperationResult> future, String key) {
        return future.handle((result, failure) -> failure == null ? result : OperationResult.fail(key)).join();
    }

    // login thread: the account is read before the player joins, so the join itself does no database work
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (closed || event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            return;
        }
        BankDatabase.NewAccount key = new BankDatabase.NewAccount(event.getUniqueId(), event.getName(),
                levelManager.getStartingLevel(), true);
        try {
            BankAccount account = db.submit("load bank account at login " + key.uuid(), () -> database.getOrCreateAccount(key))
                    .get(LOGIN_LOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            preloaded.put(key.uuid(), new Preloaded(account, System.nanoTime()));
        } catch (TimeoutException | ExecutionException e) {
            plugin.getLogger().warning("Could not load the bank account of " + key.username()
                    + " during login; it is loaded after the join instead.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        Preloaded loaded = preloaded.remove(player.getUniqueId());
        long now = System.nanoTime();
        preloaded.values().removeIf(entry -> now - entry.loadedAt() > PRELOAD_KEEP_NANOS);
        if (loaded != null) {
            cache.put(loaded.account());
            afterJoinLoad(player);
        } else {
            loadAccount(player).whenComplete((account, failure) -> {
                if (failure == null) {
                    afterJoinLoad(player);
                } else {
                    retryJoinLoad(player);
                }
            });
        }
        notifyPendingFlags(player);
        showTransferNotices(player);
    }

    // one more try after a failed join load (database restart, pool timeout); /bank loads it again on use
    private void retryJoinLoad(Player player) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (closed || !player.isOnline() || cache.get(player.getUniqueId()).isPresent()) {
                return;
            }
            loadAccount(player).thenAccept(account -> afterJoinLoad(player));
        }, JOIN_RETRY_TICKS);
    }

    private void afterJoinLoad(Player player) {
        // never auto-claim on an account that did not load
        if (!player.isOnline() || cache.get(player.getUniqueId()).isEmpty()
                || !plugin.getConfig().getBoolean("settings.interest-on-join", true)) {
            return;
        }
        // delayed past join messages
        claimInterest(player, false).thenAccept(interest -> announceInterest(player, interest, 40L));
    }

    // only a payout is announced; silent interest reads as a bug
    private void announceInterest(Player player, OperationResult interest, long delayTicks) {
        if (!interest.success() || interest.key() == null) {
            return;
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline()) {
                player.sendMessage(Text.color(plugin.getConfig().getString("settings.messages-prefix", "") + messages.render(interest)));
            }
        }, delayTicks);
    }

    // read once the player can see them, so a disconnect during login does not use them up
    private void showTransferNotices(Player player) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (closed || !player.isOnline()) {
                return;
            }
            onDb("read transfer notices of " + player.getUniqueId(), () -> database.takeNotices(player.getUniqueId()))
                    .thenAccept(notices -> sendTransferNotices(player, notices));
        }, 60L);
    }

    private void sendTransferNotices(Player player, List<BankDatabase.Notice> notices) {
        if (notices.isEmpty()) {
            return;
        }
        double total = notices.stream().mapToDouble(BankDatabase.Notice::amount).sum();
        messages.send(player, "transfer.away-header", "count", String.valueOf(notices.size()), "total", money(total));
        for (BankDatabase.Notice notice : notices.subList(0, Math.min(NOTICE_LINES, notices.size()))) {
            messages.send(player, "transfer.away-line", "player", notice.sender(), "amount", money(notice.amount()));
        }
        if (notices.size() > NOTICE_LINES) {
            messages.send(player, "transfer.away-more", "count", String.valueOf(notices.size() - NOTICE_LINES));
        }
    }

    /** Turns incoming transfers off or on again for this player. */
    public CompletableFuture<OperationResult> toggleTransfers(Player player) {
        UUID id = player.getUniqueId();
        return guarded(id, "transfer setting", () -> onDb("change transfer setting of " + id, () -> database.toggleAcceptsTransfers(id))
                .handle((accepts, failure) -> failure != null ? OperationResult.fail("account.unavailable")
                        : OperationResult.success(accepts ? "transfer.accepting" : "transfer.declining")));
    }

    /** Keeps the built-in anti-abuse flags in the database and reads the ones from before the restart. */
    public CompletableFuture<Void> keepFlags() {
        abuseMonitor.storeFlags(
                flag -> db.submit("store anti-abuse flag of " + flag.uuid(), () -> {
                    database.addFlag(flag);
                    return null;
                }),
                () -> db.submit("clear anti-abuse flags", () -> {
                    database.clearFlags();
                    return null;
                }));
        return onDb("read anti-abuse flags", database::flags).thenAccept(abuseMonitor::restoreFlags);
    }

    /** Deletes notices of players who have not joined for 90 days, and payment records nobody needs any more. */
    public void pruneTransferNotices() {
        long cutoff = Instant.now().getEpochSecond() - TimeUnit.DAYS.toSeconds(90);
        db.submit("prune transfer notices", () -> {
            database.pruneNotices(cutoff);
            database.prunePaymentRecords();
            return null;
        });
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        unloadAccount(event.getPlayer().getUniqueId());
        abuseMonitor.clearVelocity(event.getPlayer().getUniqueId());
    }

    private void notifyPendingFlags(Player player) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline() && player.hasPermission("royalbank.admin") && payments.waitingForStaff() > 0) {
                messages.send(player, "admin.payments.waiting", "count", String.valueOf(payments.waitingForStaff()));
            }
        });
        if (!plugin.getConfig().getBoolean("anti-abuse.notify-staff", true)) {
            return;
        }
        // next tick: after join messages and once permissions have settled
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline() && player.hasPermission("royalbank.alerts") && abuseMonitor.hasFlags()) {
                player.sendMessage(Text.color(messages.get("alerts.pending-flags",
                        "count", String.valueOf(abuseMonitor.getFlags().size()))));
            }
        });
    }

    /** Reads (or creates) the player's row on the database thread and caches it on the main thread if they are still online. */
    public CompletableFuture<BankAccount> loadAccount(Player player) {
        BankDatabase.NewAccount key = personal(player);
        // online check stops a load racing a quit from resurrecting an evicted entry
        return onDb("load bank account " + key.uuid(), () -> database.getOrCreateAccount(key))
                .thenApply(row -> player.isOnline() ? cache.put(row) : row);
    }

    public void unloadAccount(UUID uuid) {
        cache.remove(uuid);
        preloaded.remove(uuid);
        autoPayRetryAt.remove(uuid);
    }

    /**
     * Runs then on the main thread once the player's account is cached; loads it first when it is not. When the
     * load fails the player is told the bank is unavailable and then does not run.
     */
    public void ensureLoaded(Player player, Runnable then) {
        if (cache.get(player.getUniqueId()).isPresent()) {
            then.run();
            return;
        }
        loadAccount(player).whenComplete((account, failure) -> {
            if (!player.isOnline()) {
                return;
            }
            if (failure == null && cache.get(player.getUniqueId()).isPresent()) {
                then.run();
            } else {
                messages.send(player, "account.unavailable");
            }
        });
    }

    // runs action on the player's account, or answers "bank unavailable" when it cannot be loaded
    private CompletableFuture<OperationResult> withAccount(Player player,
                                                           Function<BankAccount, CompletableFuture<OperationResult>> action) {
        return accountFor(player)
                .handle((account, failure) -> failure == null
                        ? action.apply(account)
                        : done(OperationResult.fail("account.unavailable")))
                .thenCompose(result -> result);
    }

    // the cached row, for display; money decisions re-read the locked row inside their transaction
    private CompletableFuture<BankAccount> accountFor(Player player) {
        Optional<BankAccount> cached = cache.get(player.getUniqueId());
        return cached.isPresent() ? done(cached.get()) : loadAccount(player);
    }

    /**
     * For display only, never reads the database: the cached row, or an empty starting account while it is
     * still loading.
     */
    public BankAccount getAccount(Player player) {
        return cache.get(player.getUniqueId()).orElseGet(() -> new BankAccount(player.getUniqueId(),
                player.getName(), 0.0, levelManager.getStartingLevel(), 0L, false));
    }

    /** Cache only, no database fallback. Safe from any thread. */
    public Optional<BankAccount> getCachedAccount(UUID uuid) {
        return cache.get(uuid);
    }

    private void cacheIfOnline(BankAccount account) {
        if (Bukkit.getPlayer(account.uuid()) != null) {
            cache.put(account);
        }
    }

    private BankDatabase.NewAccount personal(OfflinePlayer player) {
        String name = player.getName();
        return new BankDatabase.NewAccount(player.getUniqueId(), name == null ? "Unknown" : name,
                levelManager.getStartingLevel(), name != null);
    }

    private BankDatabase.NewAccount shared(UUID accountId, String label) {
        return new BankDatabase.NewAccount(accountId, label == null ? "Account" : label, levelManager.getStartingLevel(), false);
    }

    private static BankDatabase.Ledger ledger(BankAccount account, String type, double amount, double balanceAfter, String note) {
        return new BankDatabase.Ledger(account.uuid(), type, amount, balanceAfter, note);
    }

    // what a locked rule decided: the message, and the balances before and after for the audit report
    private record Outcome(OperationResult result, double before, double after, double extra) {
        static Outcome rejected(String key, String... placeholders) {
            return new Outcome(OperationResult.fail(key, placeholders), 0.0, 0.0, 0.0);
        }

        static Outcome of(OperationResult result) {
            return new Outcome(result, 0.0, 0.0, 0.0);
        }
    }

    // a withdrawal saved before its purse payment: what putting it back needs
    private record Taken(OperationResult result, double before, double after, double minBefore, long claimBefore) {
        static Taken rejected(String key) {
            return new Taken(OperationResult.fail(key), 0.0, 0.0, 0.0, 0L);
        }
    }

    // money taken from the bank that could not reach the purse goes back, and so does the interest minimum it lowered
    private BankDatabase.Change<Boolean> returnToBank(BankAccount current, double amount, double minBefore, long claimBefore,
                                                      String type, String note) {
        double newBalance = round(current.balance() + amount);
        BankAccount restored = current.withBalance(newBalance);
        if (current.lastInterestClaim() == claimBefore) {
            restored = restored.withMinBalanceSinceClaim(Math.min(minBefore, current.minBalanceSinceClaim() + amount));
        }
        return BankDatabase.Change.write(restored, List.of(ledger(current, type, amount, newBalance, note)), Boolean.TRUE);
    }

    /** Another attempt at payments the database did not answer. */
    public void retryPayments() {
        if (payments.hasRetries()) {
            payments.retry();
        }
    }

    public void logUnansweredPayments() {
        payments.logUnanswered();
    }

    /** Settles what this server did not finish before it stopped; see {@link PursePayments#checkLeftBehind}. */
    public CompletableFuture<Integer> checkUnfinishedPayments(String serverId, long aliveUntil, Executor later) {
        return payments.checkLeftBehind(serverId, aliveUntil, later, payment -> putIntoBank(payment, messages.get("notes.recovered"))
                .thenApply(BankDatabase.Settlement::open));
    }

    public CompletableFuture<List<Payment>> unfinishedPayments() {
        return payments.unfinished();
    }

    public int paymentsWaitingForStaff() {
        return payments.waitingForStaff();
    }

    public Optional<Double> purseOf(Payment payment) {
        return payments.purse(payment);
    }

    /** For a database that several servers can use. */
    public void beat() {
        payments.beat();
    }

    public boolean runsElsewhere(Payment payment) {
        return payments.runsElsewhere(payment);
    }

    /** Staff's decision on an unfinished payment: the money goes into the bank, or nothing is missing. */
    public CompletableFuture<OperationResult> finishPayment(Payment payment, boolean intoBank, String staff) {
        return payments.stillWorkedOn(payment).thenCompose(working -> working
                ? done(OperationResult.fail("admin.payments.other-server"))
                : intoBank ? putIntoBank(payment, messages.get("notes.admin-by", "note", messages.get("notes.recovered"), "staff", staff))
                        .thenApply(settlement -> !settlement.open() ? OperationResult.fail("admin.payments.gone")
                                : settlement.change().written() ? OperationResult.success("admin.payments.returned")
                                : OperationResult.fail("admin.payments.level-changed"))
                : payments.closeByStaff(payment).thenApply(closed -> closed ? OperationResult.success("admin.payments.closed")
                        : OperationResult.fail("admin.payments.gone"))).handle((result, failure) -> {
            if (failure != null) {
                return OperationResult.fail("admin.payments.not-saved");
            }
            if (!result.success()) {
                return result;
            }
            payments.finishedByStaff();
            plugin.getLogger().info(staff + (intoBank ? " put into the bank: " : " closed: ") + payments.describe(payment));
            return OperationResult.success(intoBank ? "admin.payments.returned" : "admin.payments.closed",
                    "amount", money(payment.amount()), "player", payment.playerName());
        });
    }

    // above the level's limit if need be: this money was the player's before. An upgrade without its items goes
    // back with it, and is turned down when the level is another one by now.
    private CompletableFuture<BankDatabase.Settlement<Boolean>> putIntoBank(Payment payment, String note) {
        BankDatabase.NewAccount key = new BankDatabase.NewAccount(payment.account(), payment.playerName(),
                levelManager.getStartingLevel(), false);
        boolean shared = payment.kind().shared();
        // a returned withdrawal may have been other members' money, so nobody is named as its depositor
        boolean depositor = shared && payment.kind().fromPurse() && payment.amount() > 0.0;
        return onDb("put into the bank: " + payments.describe(payment), () -> database.<Boolean>decidePayment(payment, key,
                (current, depositors, nextSeq) -> {
                    BankAccount before = current;
                    if (payment.state().items()) {
                        if (current.level() != payment.levelTo()) {
                            return BankDatabase.Change.none(Boolean.FALSE);
                        }
                        before = current.withLevel(payment.levelFrom());
                    }
                    double newBalance = round(current.balance() + payment.amount());
                    return new BankDatabase.Change<>(List.of(before.withBalance(newBalance)),
                            List.of(ledger(current, shared ? "COOP_RECOVERED" : "RECOVERED", payment.amount(), newBalance, note)),
                            depositor ? List.of(new CoopContribution(payment.account(), payment.player(), payment.playerName(),
                                    payment.amount(), nextSeq)) : List.of(), Boolean.TRUE);
                })).thenApply(settlement -> {
            if (settlement.open() && !shared) {
                cacheIfOnline(settlement.account());
            }
            return settlement;
        });
    }

    /** Puts an old balance that did not reach the Skyblock bank back into the player's account. */
    CompletableFuture<Boolean> returnWaiting(WaitingBalances balances, WaitingBalance waiting, String staff) {
        BankDatabase.NewAccount key = new BankDatabase.NewAccount(waiting.player(), waiting.playerName(),
                levelManager.getStartingLevel(), false);
        String note = messages.get("notes.admin-by", "note", messages.get("notes.from-skyblock"), "staff", staff);
        return onDb("put a waiting balance back into the bank", () -> database.returnWaiting(balances, waiting, key, note))
                .thenApply(settlement -> {
                    if (settlement.open()) {
                        cacheIfOnline(settlement.account());
                    }
                    return settlement.open();
                });
    }

    public CompletableFuture<OperationResult> deposit(Player player, double amount) {
        return guarded(player.getUniqueId(), "deposit", () -> {
            double sanitized = purseAmount(Amounts.sanitize(plugin, amount));
            double minimum = purseMinimum();
            if (sanitized < minimum) {
                return done(OperationResult.fail("amount.too-small", "minimum", money(minimum)));
            }
            return withAccount(player, account -> depositFrom(player, account, sanitized));
        });
    }

    private CompletableFuture<OperationResult> depositFrom(Player player, BankAccount account, double amount) {
        BankLevel level = getEffectiveLevel(account.level());
        double availableSpace = level.maxBalance() - account.balance();
        if (availableSpace <= 0) {
            return done(OperationResult.fail("deposit.bank-full"));
        }

        // both the bank credit and the wallet debit come from the rounded post-deposit balance, so they
        // match to the unit
        double principalBalance = round(Math.min(account.balance() + Math.min(amount, availableSpace), level.maxBalance()));
        double charge = purseAmount(principalBalance - account.balance());
        if (charge <= 0.0) {
            return done(OperationResult.fail("deposit.bank-full"));
        }

        // one provider for the whole operation, so a refund goes back where the money came from
        Economy eco = vaultHook.getEconomy();
        if (!eco.has(player, charge)) {
            return done(OperationResult.fail("deposit.not-enough-money"));
        }

        // an account below the playtime keeps its bonus for a later deposit
        double bonusHours = plugin.getConfig().getDouble("settings.first-deposit-bonus.min-playtime-hours", 0.0);
        boolean bonusAllowed = plugin.getConfig().getBoolean("settings.first-deposit-bonus.enabled", true)
                && (bonusHours <= 0.0 || playtimeHours(player) >= bonusHours);
        BankDatabase.NewAccount key = personal(player);
        PursePayments.Charge payment = new PursePayments.Charge(
                payments.payment(Payment.Kind.DEPOSIT, key.uuid(), player, charge, eco), eco, player, "deposit", false);
        BankDatabase.CoopRule<Outcome> rule = (current, depositors, nextSeq) -> {
            BankLevel currentLevel = getEffectiveLevel(current.level());
            double principal = round(current.balance() + charge);
            if (principal > currentLevel.maxBalance()) {
                return BankDatabase.Change.none(Outcome.rejected("deposit.bank-full"));
            }
            boolean bonusEligible = bonusAllowed && !current.bonusClaimed();
            double bonusAmount = bonusEligible ? Math.max(0.0, plugin.getConfig().getDouble("settings.first-deposit-bonus.amount", 10.0)) : 0.0;
            double newBalance = round(Math.min(principal + bonusAmount, currentLevel.maxBalance()));
            double paidBonus = round(Math.max(0.0, newBalance - principal));
            BankAccount updated = current.withBalance(newBalance);
            List<BankDatabase.Ledger> rows = new ArrayList<>();
            rows.add(ledger(current, "DEPOSIT", charge, principal, messages.get("notes.deposit")));
            if (paidBonus > 0.0) {
                updated = updated.withBonusClaimed(true);
                rows.add(ledger(current, "BONUS", paidBonus, newBalance, messages.get("notes.bonus")));
            }
            OperationResult result = paidBonus > 0.0
                    ? OperationResult.success("deposit.success-bonus", "amount", money(charge), "bonus", money(paidBonus))
                    : OperationResult.success("deposit.success", "amount", money(charge));
            return BankDatabase.Change.write(updated, rows, new Outcome(result, current.balance(), principal, paidBonus));
        };
        return pay(payment, OperationResult.fail("deposit.not-enough-money"), "deposit.failed", key, rule, saved -> {
            if (!saved.saved()) {
                return done(notCharged(saved, "deposit.needs-staff", "deposit.refunded"));
            }
            Outcome outcome = saved.result();
            cacheIfOnline(saved.account());
            // principal and bonus as separate audit events, so each balance-after stays consistent.
            // The principal is the player's own purse money, not new wealth, so it is not incoming.
            report(player.getUniqueId(), player.getName(), "deposited", charge, outcome.before(), outcome.after(), false, null, null);
            announce(BankTransactionEvent.Kind.DEPOSIT, player.getUniqueId(), player.getUniqueId(), charge,
                    outcome.before(), outcome.after(), null);
            if (outcome.extra() > 0.0) {
                announce(BankTransactionEvent.Kind.FIRST_DEPOSIT_BONUS, player.getUniqueId(), player.getUniqueId(),
                        outcome.extra(), outcome.after(), round(outcome.after() + outcome.extra()), null);
                report(player.getUniqueId(), player.getName(), "bonus", outcome.extra(), outcome.after(),
                        round(outcome.after() + outcome.extra()), true, null, null);
            }
            return done(outcome.result());
        });
    }

    // takes the charge from the purse and settles it with the account; failedKey: the purse refused, with {reason}
    private CompletableFuture<OperationResult> pay(PursePayments.Charge charge, OperationResult tooPoor, String failedKey,
                                                   BankDatabase.NewAccount key,
                                                   BankDatabase.CoopRule<Outcome> rule,
                                                   Function<PursePayments.Settled<Outcome>, CompletableFuture<OperationResult>> then) {
        return payments.take(charge, tooPoor, reason -> new OperationResult(false, failedKey, MessageManager.pairs("reason", reason)))
                .thenCompose(problem -> problem.isPresent() ? done(problem.get()) : payments.settle(charge, key, rule, then));
    }

    private static OperationResult notCharged(PursePayments.Settled<Outcome> settled, String needsStaffKey, String refundedKey) {
        if (!settled.refunded()) {
            return new OperationResult(false, needsStaffKey, Map.of());
        }
        if (settled.earlierUpgrade()) {
            return OperationResult.fail("upgrade.earlier-unfinished");
        }
        return settled.result() == null ? new OperationResult(false, refundedKey, Map.of()) : settled.result().result();
    }

    public CompletableFuture<OperationResult> withdraw(Player player, double amount) {
        return guarded(player.getUniqueId(), "withdrawal", () -> withdrawFlow(player, amount));
    }

    private CompletableFuture<OperationResult> withdrawFlow(Player player, double amount) {
        double withdrawn = purseAmount(Amounts.sanitize(plugin, amount));
        double minimum = purseMinimum();
        if (withdrawn < minimum) {
            return done(OperationResult.fail("amount.too-small", "minimum", money(minimum)));
        }

        BankDatabase.NewAccount key = personal(player);
        Economy eco = vaultHook.getEconomy();
        Payment payment = payments.payment(Payment.Kind.WITHDRAW, key.uuid(), player, withdrawn, eco);
        AtomicReference<Taken> decided = new AtomicReference<>();
        return this.<Taken>save(false, "withdrawal for " + key.username(), () -> database.change(key, current -> {
            if (current.balance() < withdrawn) {
                return BankDatabase.Change.none(Taken.rejected("withdraw.not-enough-money"));
            }
            double newBalance = round(current.balance() - withdrawn);
            Taken taken = new Taken(OperationResult.success("withdraw.success", "amount", money(withdrawn)), current.balance(), newBalance,
                    current.minBalanceSinceClaim(), current.lastInterestClaim());
            decided.set(taken);
            return BankDatabase.Change.write(current.withBalance(newBalance),
                    List.of(ledger(current, "WITHDRAW", withdrawn, newBalance, messages.get("notes.withdraw"))), taken)
                    .withPayment(payment);
        })).thenCompose(saved -> {
            if (saved.isEmpty()) {
                OperationResult reverted = OperationResult.fail("withdraw.reverted");
                // nothing decided means nothing written; otherwise it may have been saved without an answer
                return decided.get() == null ? done(reverted) : returnWithdrawal(payment, key, decided.get(), reverted);
            }
            if (!saved.get().written()) {
                return done(saved.get().result().result());
            }
            Taken taken = saved.get().result();
            cacheIfOnline(saved.get().account());
            PursePayments.Payout payout = payments.pay(payment, eco, player);
            if (payout.paid().isEmpty()) {
                return done(OperationResult.fail("withdraw.needs-staff"));
            }
            if (!payout.paid().get()) {
                return returnWithdrawal(payment, key, taken, OperationResult.fail("withdraw.failed", "reason", payout.error()));
            }
            report(player.getUniqueId(), player.getName(), "withdrew", withdrawn, taken.before(), taken.after(), false, null, null);
            announce(BankTransactionEvent.Kind.WITHDRAW, player.getUniqueId(), player.getUniqueId(), withdrawn,
                    taken.before(), taken.after(), null);
            return done(taken.result());
        });
    }

    private CompletableFuture<OperationResult> returnWithdrawal(Payment payment, BankDatabase.NewAccount key, Taken taken,
                                                                OperationResult answer) {
        return payments.takeBack(payment, key, (current, depositors, nextSeq) -> returnToBank(current, payment.amount(),
                        taken.minBefore(), taken.claimBefore(), "WITHDRAW_REVERTED", messages.get("notes.withdraw-reverted")),
                false, this::cacheIfOnline, answer, OperationResult.fail("withdraw.needs-staff"));
    }

    /** Bank to bank, no Vault. Rejected outright if the full amount won't fit under the recipient's cap. */
    public CompletableFuture<OperationResult> transfer(Player sender, OfflinePlayer recipient, double amount) {
        return guarded(sender.getUniqueId(), "transfer", () -> transferFlow(sender, recipient, amount));
    }

    private CompletableFuture<OperationResult> transferFlow(Player sender, OfflinePlayer recipient, double amount) {
        if (recipient.getUniqueId().equals(sender.getUniqueId())) {
            return done(OperationResult.fail("transfer.self"));
        }
        // same playtime gate as RoyalTrade, or alt-account RMT just moves from trades to bank transfers
        CompletableFuture<OperationResult> refused = done(null);
        double minHours = plugin.getConfig().getDouble("settings.transfer.min-playtime-hours", 0.0);
        if (minHours > 0) {
            String required = String.format(Locale.US, "%.0f", minHours);
            if (playtimeHours(sender) < minHours) {
                return done(OperationResult.fail("transfer.sender-playtime", "hours", required));
            }
            // an offline player's statistics are read from disk, so not on the main thread
            CompletableFuture<Double> hours = recipient.isOnline() ? done(playtimeHours(recipient))
                    : onDb("read playtime of " + recipient.getUniqueId(), () -> playtimeHours(recipient));
            String name = recipient.getName() != null ? recipient.getName() : messages.get("transfer.unknown-recipient");
            refused = hours.thenApply(played -> played < minHours
                    ? OperationResult.fail("transfer.recipient-playtime", "player", name, "hours", required) : null)
                    .exceptionally(failure -> OperationResult.fail("transfer.not-saved"));
        }
        return refused.thenCompose(refusal -> refusal != null ? done(refusal) : sendTransfer(sender, recipient, amount));
    }

    private CompletableFuture<OperationResult> sendTransfer(Player sender, OfflinePlayer recipient, double amount) {
        double sent = Amounts.sanitize(plugin, amount);
        double minimum = minTransaction();
        if (sent < minimum) {
            return done(OperationResult.fail("amount.too-small", "minimum", money(minimum)));
        }

        String senderName = sender.getName();
        UUID senderId = sender.getUniqueId();
        UUID recipientId = recipient.getUniqueId();
        BankDatabase.NewAccount from = personal(sender);
        BankDatabase.NewAccount to = personal(recipient);
        return this.<Outcome>save(false, "transfer " + from.uuid() + " -> " + to.uuid(), () -> !database.acceptsTransfers(recipientId)
                ? Optional.of(BankDatabase.Change.none(Outcome.rejected("transfer.recipient-declines", "player", to.username())))
                : database.transfer(from, to, (payer, payee) -> {
            if (payer.balance() < sent) {
                return BankDatabase.Change.none(Outcome.rejected("transfer.not-enough-money"));
            }
            BankLevel recipientLevel = getEffectiveLevel(payee.level());
            double recipientSpace = round(recipientLevel.maxBalance() - payee.balance());
            if (sent > recipientSpace) {
                return BankDatabase.Change.none(Outcome.rejected("transfer.recipient-full", "player", payee.username(),
                        "space", money(Math.max(0.0, recipientSpace))));
            }
            double senderNew = round(payer.balance() - sent);
            double recipientNew = round(payee.balance() + sent);
            List<BankDatabase.Ledger> rows = List.of(
                    ledger(payer, "TRANSFER_OUT", sent, senderNew, messages.get("notes.transfer-out", "player", payee.username())),
                    ledger(payee, "TRANSFER_IN", sent, recipientNew, messages.get("notes.transfer-in", "player", senderName)));
            return new BankDatabase.Change<>(List.of(payer.withBalance(senderNew), payee.withBalance(recipientNew)), rows, List.of(),
                    new Outcome(OperationResult.success("transfer.success", "amount", money(sent), "player", payee.username()),
                            payer.balance(), payee.balance(), 0.0));
        })).thenApply(saved -> {
            if (saved.isEmpty()) {
                return OperationResult.fail("transfer.not-saved");
            }
            BankDatabase.Change<Outcome> change = saved.get();
            if (!change.written()) {
                return change.result().result();
            }
            BankAccount senderUpdated = change.accounts().get(0);
            BankAccount recipientUpdated = change.accounts().get(1);
            cacheIfOnline(senderUpdated);
            cacheIfOnline(recipientUpdated);

            // both ends carry the counterparty so EconGuard can link the two players
            String recipientName = recipientUpdated.username();
            report(senderId, senderName, "transfer-sent", sent,
                    change.result().before(), senderUpdated.balance(), false, recipientId, recipientName);
            report(recipientId, recipientName, "transfer-received", sent,
                    change.result().after(), recipientUpdated.balance(), true, senderId, senderName);
            announce(BankTransactionEvent.Kind.TRANSFER_SENT, senderId, senderId, sent,
                    change.result().before(), senderUpdated.balance(), recipientId);
            announce(BankTransactionEvent.Kind.TRANSFER_RECEIVED, recipientId, recipientId, sent,
                    change.result().after(), recipientUpdated.balance(), senderId);
            Player online = Bukkit.getPlayer(recipientId);
            if (online != null) {
                messages.send(online, "transfer.received", "amount", money(sent), "player", senderName,
                        "balance", money(recipientUpdated.balance()));
            } else if (plugin.getConfig().getBoolean("settings.transfer.notify-offline", true)) {
                db.submit("save transfer notice for " + recipientId, () -> {
                    database.addNotice(recipientId, new BankDatabase.Notice(senderName, sent));
                    return null;
                });
            }
            return change.result().result();
        });
    }

    @Override
    public BankSnapshot exportAccount(UUID playerId) {
        return exportAccount(playerId, true).join();
    }

    @Override
    public CompletableFuture<BankSnapshot> exportAccountAsync(UUID playerId) {
        return exportAccount(playerId, false);
    }

    private CompletableFuture<BankSnapshot> exportAccount(UUID playerId, boolean blocking) {
        return onDb(blocking, "export bank account " + playerId, () -> database.getAccount(playerId))
                .thenApply(account -> account
                        .map(BankService::snapshotOf)
                        .orElseGet(() -> new BankSnapshot(0.0, levelManager.getStartingLevel(), 0L, false)));
    }

    @Override
    public void importAccount(UUID playerId, BankSnapshot snapshot) {
        // a profile swap must not carry on as if the balance had been replaced
        if (replaceAccount(playerId, snapshot, true).join().isEmpty()) {
            throw new IllegalStateException("Could not save bank account " + playerId);
        }
    }

    @Override
    public CompletableFuture<BankSnapshot> swapAccountAsync(UUID playerId, BankSnapshot snapshot) {
        return replaceAccount(playerId, snapshot, false).thenApply(before -> before.orElseThrow(
                () -> new IllegalStateException("Could not save bank account " + playerId)));
    }

    // the state before, from the same locked transaction that writes the new one; empty when it was not saved
    private CompletableFuture<Optional<BankSnapshot>> replaceAccount(UUID playerId, BankSnapshot snapshot, boolean blocking) {
        BankDatabase.NewAccount key = new BankDatabase.NewAccount(playerId, nameOf(playerId), snapshot.level(), false);
        return this.<BankSnapshot>save(blocking, "import bank account " + playerId, () -> database.change(key, current ->
                BankDatabase.Change.write(new BankAccount(playerId, current.username(), round(snapshot.balance()), snapshot.level(),
                        snapshot.lastInterestClaim(), snapshot.bonusClaimed()), List.of(), snapshotOf(current)))).thenApply(saved -> {
            saved.ifPresent(change -> cacheIfOnline(change.account()));
            return saved.map(BankDatabase.Change::result);
        });
    }

    private static BankSnapshot snapshotOf(BankAccount account) {
        return new BankSnapshot(account.balance(), account.level(), account.lastInterestClaim(), account.bonusClaimed());
    }

    @Override
    public void resetAccount(UUID playerId) {
        importAccount(playerId, new BankSnapshot(0.0, levelManager.getStartingLevel(), 0L, false));
    }

    @Override
    public CompletableFuture<BankResult> depositToBank(Player player, double amount) {
        return deposit(player, amount).thenApply(this::typed);
    }

    @Override
    public CompletableFuture<BankResult> withdrawFromBank(Player player, double amount) {
        return withdraw(player, amount).thenApply(this::typed);
    }

    private BankResult typed(OperationResult result) {
        return new BankResult(result.success(), result.key(), messages.render(result));
    }

    private String nameOf(UUID playerId) {
        String name = Bukkit.getOfflinePlayer(playerId).getName();
        return name != null ? name : "Account";
    }

    // a fresh unsaved account at the starting level if none exists; database thread
    private BankAccount loadAccountById(UUID accountId, String label) {
        return database.getAccount(accountId).orElseGet(() ->
                new BankAccount(accountId, label == null ? "Account" : label, 0.0,
                        levelManager.getStartingLevel(), 0L, false));
    }

    @Override
    public double getAccountBalance(UUID accountId) {
        return accountBalance(accountId, true).join();
    }

    @Override
    public CompletableFuture<Double> getAccountBalanceAsync(UUID accountId) {
        return accountBalance(accountId, false);
    }

    private CompletableFuture<Double> accountBalance(UUID accountId, boolean blocking) {
        return onDb(blocking, "read shared account " + accountId, () -> database.getAccount(accountId))
                .thenApply(account -> round(account.map(BankAccount::balance).orElse(0.0)));
    }

    @Override
    public AccountView getAccountView(UUID accountId, String label) {
        return accountView(accountId, label, true).join();
    }

    @Override
    public CompletableFuture<AccountView> getAccountViewAsync(UUID accountId, String label) {
        return accountView(accountId, label, false);
    }

    private CompletableFuture<AccountView> accountView(UUID accountId, String label, boolean blocking) {
        return onDb(blocking, "read shared account " + accountId, () -> loadAccountById(accountId, label))
                .thenApply(account -> {
                    BankLevel level = getEffectiveLevel(account.level());
                    return new AccountView(round(account.balance()), account.level(), level.name(), sharedCap(level));
                });
    }

    @Override
    public String accountDeposit(Player purse, UUID accountId, String label, double amount) {
        return apiResult(resultOf(guarded(purse.getUniqueId(), "shared account deposit",
                () -> depositToAccount(purse, accountId, label, amount, true)), "account.deposit.refunded"));
    }

    @Override
    public CompletableFuture<String> accountDepositAsync(Player purse, UUID accountId, String label, double amount) {
        return guarded(purse.getUniqueId(), "shared account deposit",
                () -> depositToAccount(purse, accountId, label, amount, false)).thenApply(this::apiResult);
    }

    @Override
    public String accountWithdraw(Player purse, UUID accountId, String label, double amount) {
        return apiResult(resultOf(guarded(purse.getUniqueId(), "shared account withdrawal",
                () -> withdrawFromAccount(purse, accountId, label, amount, true)), "withdraw.reverted"));
    }

    @Override
    public CompletableFuture<String> accountWithdrawAsync(Player purse, UUID accountId, String label, double amount) {
        return guarded(purse.getUniqueId(), "shared account withdrawal",
                () -> withdrawFromAccount(purse, accountId, label, amount, false)).thenApply(this::apiResult);
    }

    @Override
    public UpgradeView getUpgradeView(UUID accountId, String label) {
        return upgradeView(accountId, label, true).join();
    }

    @Override
    public CompletableFuture<UpgradeView> getUpgradeViewAsync(UUID accountId, String label) {
        return upgradeView(accountId, label, false);
    }

    private CompletableFuture<UpgradeView> upgradeView(UUID accountId, String label, boolean blocking) {
        return onDb(blocking, "read shared account " + accountId, () -> loadAccountById(accountId, label))
                .thenApply(this::upgradeViewOf);
    }

    private UpgradeView upgradeViewOf(BankAccount account) {
        BankLevel next = priced(levelManager.getNextLevel(account.level()).orElse(null));
        if (next == null) {
            return new UpgradeView(true, account.level(), "", 0.0, "", sharedCap(getEffectiveLevel(account.level())));
        }
        return new UpgradeView(false, next.level(), next.name(), next.upgradeMoneyCost(),
                itemCostText(next), sharedCap(next));
    }

    @Override
    public String accountUpgrade(Player purse, UUID accountId, String label) {
        return apiResult(resultOf(guarded(purse.getUniqueId(), "shared account upgrade",
                () -> upgradeAccount(purse, accountId, label, true)), "upgrade.refunded"));
    }

    @Override
    public CompletableFuture<String> accountUpgradeAsync(Player purse, UUID accountId, String label) {
        return guarded(purse.getUniqueId(), "shared account upgrade",
                () -> upgradeAccount(purse, accountId, label, false)).thenApply(this::apiResult);
    }

    // the API contract: null on success, otherwise the rendered message without the prefix
    private String apiResult(OperationResult result) {
        return result.success() ? null : messages.render(result);
    }

    private CompletableFuture<OperationResult> depositToAccount(Player purse, UUID accountId, String label, double amount,
                                                                boolean blocking) {
        double requested = purseAmount(Amounts.sanitize(plugin, amount));
        double minimum = purseMinimum();
        if (requested < minimum) {
            return done(OperationResult.fail("amount.too-small", "minimum", money(minimum)));
        }
        return onDb(blocking, "read shared account " + accountId, () -> loadAccountById(accountId, label))
                .thenCompose(account -> depositToAccount(purse, accountId, label, account, requested, blocking));
    }

    // the level's limit, lowered by shared-accounts.max-balance; negative there means no extra limit
    private double sharedCap(BankLevel level) {
        double cap = plugin.getConfig().getDouble("shared-accounts.max-balance", -1.0);
        return cap < 0.0 ? level.maxBalance() : Math.min(cap, level.maxBalance());
    }

    private CompletableFuture<OperationResult> depositToAccount(Player purse, UUID accountId, String label, BankAccount account,
                                                                double amount, boolean blocking) {
        BankLevel level = getEffectiveLevel(account.level());
        double cap = sharedCap(level);
        double space = cap - account.balance();
        if (space <= 0) {
            return done(OperationResult.fail("account.deposit.bank-full"));
        }
        double principal = round(Math.min(account.balance() + Math.min(amount, space), cap));
        double charge = purseAmount(principal - account.balance());
        if (charge <= 0.0) {
            return done(OperationResult.fail("account.deposit.bank-full"));
        }
        // one provider for the whole operation, so a refund goes back where the money came from
        Economy eco = vaultHook.getEconomy();
        if (!eco.has(purse, charge)) {
            return done(OperationResult.fail("account.deposit.not-enough-money"));
        }
        UUID purseId = purse.getUniqueId();
        String purseName = purse.getName();
        BankDatabase.NewAccount key = shared(accountId, label);
        PursePayments.Charge payment = new PursePayments.Charge(payments.payment(Payment.Kind.SHARED_DEPOSIT, accountId, purse,
                charge, eco), eco, purse, "account deposit", blocking);
        BankDatabase.CoopRule<Outcome> rule = (current, depositors, nextSeq) -> {
            double newBalance = round(current.balance() + charge);
            if (newBalance > sharedCap(getEffectiveLevel(current.level()))) {
                return BankDatabase.Change.none(Outcome.rejected("account.deposit.bank-full"));
            }
            CoopContribution contribution = new CoopContribution(accountId, purseId, purseName, charge, nextSeq);
            return new BankDatabase.Change<>(List.of(current.withBalance(newBalance)),
                    List.of(ledger(current, "COOP_DEPOSIT", charge, newBalance,
                            messages.get("notes.account-deposit", "player", purseName))),
                    List.of(contribution),
                    new Outcome(OperationResult.silent(), current.balance(), newBalance, 0.0));
        };
        return pay(payment, OperationResult.fail("account.deposit.not-enough-money"), "deposit.failed", key, rule, saved -> {
            if (!saved.saved()) {
                return done(notCharged(saved, "deposit.needs-staff", "account.deposit.refunded"));
            }
            Outcome outcome = saved.result();
            report(purseId, purseName, "coop-deposited", charge, outcome.before(), outcome.after(), false, null, null);
            announce(BankTransactionEvent.Kind.SHARED_DEPOSIT, accountId, purseId, charge, outcome.before(), outcome.after(), null);
            return done(outcome.result());
        });
    }

    private record CoopWithdrawal(OperationResult result, double before, List<CoopContributions.Share> shares,
                                  double minBefore, long claimBefore) {
        static CoopWithdrawal rejected(String key) {
            return new CoopWithdrawal(OperationResult.fail(key), 0.0, List.of(), 0.0, 0L);
        }
    }

    private CompletableFuture<OperationResult> withdrawFromAccount(Player purse, UUID accountId, String label, double amount,
                                                                   boolean blocking) {
        double taken = purseAmount(Amounts.sanitize(plugin, amount));
        double minimum = purseMinimum();
        if (taken < minimum) {
            return done(OperationResult.fail("amount.too-small", "minimum", money(minimum)));
        }
        UUID purseId = purse.getUniqueId();
        String purseName = purse.getName();
        BankDatabase.NewAccount key = shared(accountId, label);
        Economy eco = vaultHook.getEconomy();
        Payment payment = payments.payment(Payment.Kind.SHARED_WITHDRAW, accountId, purse, taken, eco);
        AtomicReference<CoopWithdrawal> decided = new AtomicReference<>();
        return this.<CoopWithdrawal>save(blocking, "shared account withdrawal " + accountId, () -> database.changeCoop(key, (current, depositors, nextSeq) -> {
            if (current.balance() < taken) {
                return BankDatabase.Change.none(CoopWithdrawal.rejected("account.withdraw.not-enough-money"));
            }
            double newBalance = round(current.balance() - taken);
            List<CoopContributions.Share> shares = CoopContributions.shares(depositors, purseId, taken);
            CoopWithdrawal withdrawal = new CoopWithdrawal(OperationResult.silent(), current.balance(), shares,
                    current.minBalanceSinceClaim(), current.lastInterestClaim());
            decided.set(withdrawal);
            return new BankDatabase.Change<>(List.of(current.withBalance(newBalance)),
                    List.of(ledger(current, "COOP_WITHDRAW", taken, newBalance,
                            messages.get("notes.account-withdraw", "player", purseName))),
                    CoopContributions.withdrawalChanges(accountId, shares), withdrawal, payment);
        })).thenCompose(saved -> {
            if (saved.isEmpty()) {
                OperationResult reverted = OperationResult.fail("withdraw.reverted");
                return decided.get() == null ? done(reverted) : returnSharedWithdrawal(payment, key, decided.get(), reverted, blocking);
            }
            if (!saved.get().written()) {
                return done(saved.get().result().result());
            }
            CoopWithdrawal withdrawal = saved.get().result();
            PursePayments.Payout payout = payments.pay(payment, eco, purse);
            if (payout.paid().isEmpty()) {
                return done(OperationResult.fail("withdraw.needs-staff"));
            }
            if (!payout.paid().get()) {
                return returnSharedWithdrawal(payment, key, withdrawal,
                        OperationResult.fail("withdraw.failed", "reason", payout.error()), blocking);
            }
            reportCoopWithdrawal(purse, withdrawal.shares(), withdrawal.before());
            announce(BankTransactionEvent.Kind.SHARED_WITHDRAW, accountId, purseId, taken, withdrawal.before(),
                    round(withdrawal.before() - taken), null);
            return done(withdrawal.result());
        });
    }

    private CompletableFuture<OperationResult> returnSharedWithdrawal(Payment payment, BankDatabase.NewAccount key,
                                                                      CoopWithdrawal withdrawal, OperationResult answer, boolean blocking) {
        return payments.takeBack(payment, key, (current, depositors, nextSeq) -> {
            BankDatabase.Change<Boolean> back = returnToBank(current, payment.amount(), withdrawal.minBefore(), withdrawal.claimBefore(),
                    "COOP_WITHDRAW_REVERTED", messages.get("notes.account-withdraw-reverted", "player", payment.playerName()));
            return new BankDatabase.Change<>(back.accounts(), back.ledger(),
                    CoopContributions.returnedChanges(payment.account(), withdrawal.shares()), Boolean.TRUE);
        }, blocking, account -> { }, answer, OperationResult.fail("withdraw.needs-staff"));
    }

    // Money a member paid in and takes back is an internal move. Money another member paid in is
    // incoming from that member, and money with no known depositor is incoming with no counterparty.
    private void reportCoopWithdrawal(Player purse, List<CoopContributions.Share> shares, double oldBalance) {
        double balance = oldBalance;
        for (CoopContributions.Share share : shares) {
            double after = round(balance - share.amount());
            if (purse.getUniqueId().equals(share.depositor())) {
                report(purse.getUniqueId(), purse.getName(), "coop-withdrew", share.amount(), balance, after, false, null, null);
            } else if (share.depositor() != null) {
                report(purse.getUniqueId(), purse.getName(), "coop-received", share.amount(), balance, after, true,
                        share.depositor(), share.depositorName());
            } else {
                report(purse.getUniqueId(), purse.getName(), "coop-withdrew-untracked", share.amount(), balance, after, true, null, null);
            }
            balance = after;
        }
    }

    // runs after the money has moved, so a failed report is logged and never fails the bank action
    private void report(UUID uuid, String username, String action, double amount, double oldBalance, double newBalance,
                        boolean incoming, UUID counterparty, String counterpartyName) {
        try {
            auditSink.record(uuid, username, action, amount, oldBalance, newBalance, incoming, counterparty, counterpartyName);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "Could not report bank action '" + action + "' for " + username, e);
        }
    }

    private void announce(BankTransactionEvent.Kind kind, UUID accountId, UUID playerId, double amount, double before,
                          double after, UUID other) {
        call(() -> new BankTransactionEvent(kind, accountId, playerId, amount, before, after, other));
    }

    private static void call(Supplier<? extends Event> event) {
        // no server in unit tests
        if (Bukkit.getServer() != null) {
            Bukkit.getPluginManager().callEvent(event.get());
        }
    }

    // the level paid for must still be the next one: another server may have upgraded the account meanwhile
    private BankDatabase.Change<Outcome> levelUp(BankAccount current, int paidFrom, BankLevel next, String type,
                                                 String maxLevelKey, OperationResult success) {
        if (current.level() != paidFrom) {
            return BankDatabase.Change.none(levelManager.getNextLevel(current.level()).isEmpty()
                    ? Outcome.rejected(maxLevelKey)
                    : Outcome.rejected("upgrade.refunded"));
        }
        BankAccount updated = current.withLevel(next.level());
        return BankDatabase.Change.write(updated,
                List.of(ledger(current, type, next.upgradeMoneyCost(), updated.balance(),
                        messages.get("notes.upgrade", "level_name", next.name()))),
                Outcome.of(success));
    }

    // settings.mayor-upgrade-cost: the level with the sitting mayor's price; main thread
    private BankLevel priced(BankLevel level) {
        if (level == null || !plugin.getConfig().getBoolean("settings.mayor-upgrade-cost", false)) {
            return level;
        }
        double multiplier = MayorsModifiers.clamp(mayors.serverMultiplier(MAYOR_UPGRADE_KEY), 0.5, 2.0);
        return new BankLevel(level.level(), level.name(), level.maxBalance(), level.dailyInterestPercent(), level.maxInterest(),
                purseAmount(level.upgradeMoneyCost() * multiplier), level.itemRequirements(), level.interestTranches());
    }

    // takes back a saved upgrade whose items were gone by the time they were to be removed
    private BankDatabase.Change<Boolean> undoLevelUp(BankAccount current, int paidFrom, BankLevel next, String type) {
        if (current.level() != next.level()) {
            return BankDatabase.Change.none(Boolean.FALSE);
        }
        return BankDatabase.Change.write(current.withLevel(paidFrom),
                List.of(ledger(current, type, next.upgradeMoneyCost(), current.balance(),
                        messages.get("notes.upgrade-reverted", "level_name", next.name()))),
                Boolean.TRUE);
    }

    // takes the items if they are all there. After a wait for the database the player may have joined again, and
    // only the inventory of the Player object that is on the server now counts.
    private boolean takeItems(Player player, List<ItemRequirement> requirements) {
        if (requirements.isEmpty()) {
            return true;
        }
        Player present = Bukkit.getPlayer(player.getUniqueId());
        if (present == null || !getMissingItems(present, requirements).isEmpty()) {
            return false;
        }
        removeItems(present, requirements);
        return true;
    }

    private CompletableFuture<OperationResult> upgradeAccount(Player purse, UUID accountId, String label, boolean blocking) {
        return onDb(blocking, "read shared account " + accountId, () -> loadAccountById(accountId, label))
                .thenCompose(account -> upgradeAccount(purse, accountId, label, account, blocking));
    }

    private CompletableFuture<OperationResult> upgradeAccount(Player purse, UUID accountId, String label, BankAccount account,
                                                              boolean blocking) {
        BankLevel next = priced(levelManager.getNextLevel(account.level()).orElse(null));
        if (next == null) {
            return done(OperationResult.fail("account.upgrade.max-level"));
        }
        if (levelManager.isUpgradeDisabled(next.level())) {
            return done(OperationResult.fail("upgrade.unavailable"));
        }
        // one provider for the whole operation, so a refund goes back where the money came from
        Economy eco = vaultHook.getEconomy();
        OperationResult tooPoor = OperationResult.fail("account.upgrade.not-enough-money", "cost", money(next.upgradeMoneyCost()));
        if (!eco.has(purse, next.upgradeMoneyCost())) {
            return done(tooPoor);
        }
        List<String> missing = getMissingItems(purse, next.itemRequirements());
        if (!missing.isEmpty()) {
            return done(OperationResult.fail("upgrade.missing-items", "items", joinItems(missing)));
        }
        BankDatabase.NewAccount key = shared(accountId, label);
        PursePayments.Charge payment = new PursePayments.Charge(withItems(payments.payment(Payment.Kind.SHARED_UPGRADE,
                accountId, purse, next.upgradeMoneyCost(), eco), account.level(), next), eco, purse, "account upgrade", blocking);
        return pay(payment, tooPoor, "upgrade.failed", key, (current, depositors, nextSeq) ->
                levelUp(current, account.level(), next, "COOP_UPGRADE", "account.upgrade.max-level", OperationResult.silent()), saved -> {
                    if (!saved.saved()) {
                        return done(notCharged(saved, "upgrade.needs-staff", "upgrade.refunded"));
                    }
                    if (takeItems(purse, next.itemRequirements())) {
                        payments.itemsTaken(payment);
                        call(() -> new BankUpgradeEvent(purse, accountId, next.level(), next.upgradeMoneyCost()));
                        return done(OperationResult.silent());
                    }
                    return undoUpgrade(payment, key, account.level(), next, "COOP_UPGRADE_REVERTED", OperationResult.silent());
                });
    }

    // the record then stays until the items are taken
    private static Payment withItems(Payment payment, int from, BankLevel next) {
        return next.itemRequirements().isEmpty() ? payment : payment.withLevels(from, next.level());
    }

    // the items were gone when they were to be taken. kept: the answer when the upgrade has to stay
    private CompletableFuture<OperationResult> undoUpgrade(PursePayments.Charge charge, BankDatabase.NewAccount key, int paidFrom,
                                                           BankLevel next, String type, OperationResult kept) {
        Player player = charge.player();
        return payments.undoUpgrade(charge, key, current -> undoLevelUp(current, paidFrom, next, type), (stored, refunded) -> {
            if (!charge.payment().kind().shared()) {
                cacheIfOnline(stored);
            }
            if (refunded.isEmpty()) {
                logKeptUpgrade(player, key.uuid());
                return kept;
            }
            return refunded.get() ? OperationResult.fail("upgrade.missing-items", "items", joinItems(getMissingItems(player, next.itemRequirements())))
                    : OperationResult.fail("upgrade.needs-staff");
        });
    }

    private void logKeptUpgrade(Player player, UUID accountId) {
        plugin.getLogger().severe("RoyalBank: bank account " + accountId + " was upgraded and paid for by " + player.getName()
                + " (" + player.getUniqueId() + "), but the upgrade items were gone before they could be taken and the"
                + " upgrade could not be undone. See /bank admin payments.");
    }

    @Override
    public List<TransactionView> getAccountTransactions(UUID accountId, int limit) {
        return accountTransactions(accountId, limit, true).join();
    }

    @Override
    public CompletableFuture<List<TransactionView>> getAccountTransactionsAsync(UUID accountId, int limit) {
        return accountTransactions(accountId, limit, false);
    }

    private CompletableFuture<List<TransactionView>> accountTransactions(UUID accountId, int limit, boolean blocking) {
        return onDb(blocking, "read shared account transactions " + accountId,
                () -> database.getRecentTransactions(accountId, limit)).thenApply(rows -> {
                    List<TransactionView> out = new ArrayList<>(rows.size());
                    for (BankTransaction t : rows) {
                        out.add(new TransactionView(t.type(), t.amount(), t.balanceAfter(), t.createdAt(), t.note()));
                    }
                    return out;
                });
    }

    public CompletableFuture<OperationResult> upgrade(Player player) {
        return guarded(player.getUniqueId(), "upgrade", () -> withAccount(player, account -> upgradeFrom(player, account)));
    }

    private CompletableFuture<OperationResult> upgradeFrom(Player player, BankAccount account) {
        BankLevel nextLevel = priced(levelManager.getNextLevel(account.level()).orElse(null));
        if (nextLevel == null) {
            return done(OperationResult.fail("upgrade.max-level"));
        }
        if (levelManager.isUpgradeDisabled(nextLevel.level())) {
            return done(OperationResult.fail("upgrade.unavailable"));
        }

        if (!upgradeUnlocked(player, account)) {
            return done(OperationResult.fail("upgrade.locked", "required", money(getUpgradeUnlockCombinedBalance())));
        }

        // one provider for the whole operation, so a refund goes back where the money came from
        Economy eco = vaultHook.getEconomy();
        OperationResult tooPoor = OperationResult.fail("upgrade.not-enough-money", "cost", money(nextLevel.upgradeMoneyCost()));
        if (!eco.has(player, nextLevel.upgradeMoneyCost())) {
            return done(tooPoor);
        }

        List<String> missingItems = getMissingItems(player, nextLevel.itemRequirements());
        if (!missingItems.isEmpty()) {
            return done(OperationResult.fail("upgrade.missing-items", "items", joinItems(missingItems)));
        }

        BankDatabase.NewAccount key = personal(player);
        PursePayments.Charge payment = new PursePayments.Charge(withItems(payments.payment(Payment.Kind.UPGRADE,
                key.uuid(), player, nextLevel.upgradeMoneyCost(), eco), account.level(), nextLevel), eco, player, "upgrade", false);
        return pay(payment, tooPoor, "upgrade.failed", key, (current, depositors, nextSeq) ->
                levelUp(current, account.level(), nextLevel, "UPGRADE", "upgrade.max-level",
                        OperationResult.success("upgrade.success", "level_name", nextLevel.name())), saved -> {
            if (!saved.saved()) {
                // items have not been removed yet, so refunding the money is enough
                return done(notCharged(saved, "upgrade.needs-staff", "upgrade.refunded"));
            }

            // the items were checked before the save, a tick or two ago; check again before taking them
            if (takeItems(player, nextLevel.itemRequirements())) {
                payments.itemsTaken(payment);
                cacheIfOnline(saved.account());
                call(() -> new BankUpgradeEvent(player, player.getUniqueId(), nextLevel.level(), nextLevel.upgradeMoneyCost()));
                return done(saved.result().result());
            }
            return undoUpgrade(payment, key, account.level(), nextLevel, "UPGRADE_REVERTED", saved.result().result());
        });
    }

    // payout: interest to hand to the purse; claimBefore and minBefore put the claim back if that payment fails
    private record InterestClaim(OperationResult result, double before, double after, double paid, double payout,
                                 long claimBefore, double minBefore) {
        static InterestClaim of(OperationResult result) {
            return new InterestClaim(result, 0.0, 0.0, 0.0, 0.0, 0L, 0.0);
        }
    }

    // what a claim does to this account
    private BankDatabase.Change<InterestClaim> interestRule(BankAccount account, long now, boolean manual, boolean payToBank,
                                                            double rateMultiplier, int decimals) {
        long cooldownSeconds = interestCooldownHours() * 3600L;
        long nextAllowed = account.lastInterestClaim() + cooldownSeconds;
        if (account.lastInterestClaim() > 0 && now < nextAllowed) {
            return BankDatabase.Change.none(InterestClaim.of(
                    OperationResult.fail("interest.cooldown", "time", formatDuration(nextAllowed - now))));
        }

        BankLevel level = getEffectiveLevel(account.level());
        double interest = payable(calculateInterest(account.minBalanceSinceClaim(), level, rateMultiplier), decimals);

        if (interest <= 0) {
            // keep the cooldown when the balance itself earns nothing, so an auto-claim on an empty bank costs nothing
            if (payable(calculateInterest(account.balance(), level, rateMultiplier), decimals) <= 0) {
                return BankDatabase.Change.none(InterestClaim.of(
                        manual ? OperationResult.success("interest.nothing-earned") : OperationResult.silent()));
            }
            // money paid in since the last claim starts a full period now, or claiming twice would pay on it at once
            return BankDatabase.Change.write(account.withInterestClaimed(now), List.of(), InterestClaim.of(manual
                    ? OperationResult.success("interest.period-started", "time", formatDuration(cooldownSeconds))
                    : OperationResult.silent()));
        }

        if (payToBank) {
            double newBalance = round(Math.min(account.balance() + interest, level.maxBalance()));
            double actuallyPaid = round(newBalance - account.balance());
            if (actuallyPaid <= 0) {
                return BankDatabase.Change.none(InterestClaim.of(
                        manual ? OperationResult.success("interest.bank-full") : OperationResult.silent()));
            }
            return BankDatabase.Change.write(account.withBalance(newBalance).withInterestClaimed(now),
                    List.of(ledger(account, "INTEREST", actuallyPaid, newBalance, messages.get("notes.interest"))),
                    new InterestClaim(OperationResult.success("interest.paid-to-bank", "amount", money(actuallyPaid)),
                            account.balance(), newBalance, actuallyPaid, 0.0, account.lastInterestClaim(), account.minBalanceSinceClaim()));
        }

        return BankDatabase.Change.write(account.withInterestClaimed(now),
                List.of(ledger(account, "INTEREST", interest, account.balance(), messages.get("notes.interest-to-purse"))),
                new InterestClaim(OperationResult.success("interest.paid-to-purse", "amount", money(interest)),
                        account.balance(), account.balance(), interest, interest, account.lastInterestClaim(), account.minBalanceSinceClaim()));
    }

    // only while the claim is still this one; a later claim started its own period
    private BankDatabase.Change<Boolean> restoreClaim(BankAccount current, InterestClaim claim, long claimedAt) {
        if (current.lastInterestClaim() != claimedAt) {
            return BankDatabase.Change.none(Boolean.FALSE);
        }
        return BankDatabase.Change.write(
                current.withClaimRestored(claim.claimBefore(), Math.min(claim.minBefore(), current.minBalanceSinceClaim())),
                List.of(ledger(current, "INTEREST_REVERTED", claim.payout(), current.balance(), messages.get("notes.interest-reverted"))),
                Boolean.TRUE);
    }

    public CompletableFuture<OperationResult> claimInterest(Player player, boolean manual) {
        return guarded(player.getUniqueId(), "interest claim", () -> claimFlow(player, manual));
    }

    private CompletableFuture<OperationResult> claimFlow(Player player, boolean manual) {
        if (manual && !plugin.getConfig().getBoolean("settings.interest-command-enabled", true)) {
            return done(OperationResult.fail("interest.disabled"));
        }

        long now = Instant.now().getEpochSecond();
        boolean payToBank = plugin.getConfig().getBoolean("settings.pay-interest-to-bank", true);
        // read here on the main thread; the claim itself runs on the database thread
        double baseMultiplier = interestMultiplier(player);
        Optional<BankAccount> cached = cache.get(player.getUniqueId());
        // refused here without bothering other plugins; every claim that reaches the database had its event
        if (cached.isPresent() && !cooldownOver(cached.get(), now)) {
            return done(OperationResult.fail("interest.cooldown", "time",
                    formatDuration(cached.get().lastInterestClaim() + interestCooldownHours() * 3600L - now)));
        }
        double eventMultiplier = 1.0;
        if (Bukkit.getServer() != null) {
            double expected = cached.map(account -> round(calculateInterest(account.minBalanceSinceClaim(),
                    getEffectiveLevel(account.level()), baseMultiplier))).orElse(0.0);
            BankInterestEvent event = new BankInterestEvent(player, expected, manual);
            Bukkit.getPluginManager().callEvent(event);
            if (event.isCancelled()) {
                return done(manual ? OperationResult.fail("interest.blocked") : OperationResult.silent());
            }
            eventMultiplier = event.getMultiplier();
        }
        double rateMultiplier = baseMultiplier * eventMultiplier;
        int decimals = payToBank ? Amounts.decimals(plugin) : purseDecimals();
        BankDatabase.NewAccount key = personal(player);
        Economy eco = payToBank ? null : vaultHook.getEconomy();
        // the amount is only known inside the rule
        Payment draft = payToBank ? null : payments.payment(Payment.Kind.INTEREST, key.uuid(), player, 0.0, eco);
        AtomicReference<InterestClaim> decided = new AtomicReference<>();
        return this.<InterestClaim>save(false, "interest claim for " + key.username(), () -> database.change(key, current -> {
            BankDatabase.Change<InterestClaim> change = interestRule(current, now, manual, payToBank, rateMultiplier, decimals);
            decided.set(change.result());
            return change.result().payout() > 0.0 ? change.withPayment(draft.withAmount(change.result().payout())) : change;
        })).thenCompose(saved -> {
            if (saved.isEmpty()) {
                OperationResult notSaved = OperationResult.fail("interest.not-saved");
                return decided.get() == null || decided.get().payout() <= 0.0 ? done(notSaved)
                        : putBackClaim(draft.withAmount(decided.get().payout()), key, decided.get(), now, notSaved);
            }
            if (!saved.get().written()) {
                return done(saved.get().result().result());
            }
            cacheIfOnline(saved.get().account());
            InterestClaim claim = saved.get().result();
            if (claim.payout() > 0.0) {
                Payment payment = saved.get().payment();
                PursePayments.Payout payout = payments.pay(payment, eco, player);
                if (payout.paid().isEmpty()) {
                    return done(OperationResult.fail("interest.needs-staff"));
                }
                if (!payout.paid().get()) {
                    return putBackClaim(payment, key, claim, now, OperationResult.fail("interest.failed", "reason", payout.error()));
                }
            }
            if (claim.paid() > 0.0) {
                // incoming: compounding on a parked balance is part of the parking signal
                report(player.getUniqueId(), player.getName(), payToBank ? "interest" : "interest-to-purse", claim.paid(),
                        claim.before(), claim.after(), true, null, null);
                announce(payToBank ? BankTransactionEvent.Kind.INTEREST : BankTransactionEvent.Kind.INTEREST_TO_PURSE,
                        player.getUniqueId(), player.getUniqueId(), claim.paid(), claim.before(), claim.after(), null);
            }
            return done(claim.result());
        });
    }

    private boolean cooldownOver(BankAccount account, long now) {
        return account.lastInterestClaim() <= 0 || now >= account.lastInterestClaim() + interestCooldownHours() * 3600L;
    }

    /** interest.auto-pay: claims for every online player whose cooldown has ended and whose claim would do something. */
    public void payDueInterest() {
        long now = Instant.now().getEpochSecond();
        for (Player player : Bukkit.getOnlinePlayers()) {
            BankAccount account = cache.get(player.getUniqueId()).orElse(null);
            if (account == null || !cooldownOver(account, now)) {
                continue;
            }
            BankLevel level = getEffectiveLevel(account.level());
            boolean toBank = plugin.getConfig().getBoolean("settings.pay-interest-to-bank", true);
            int decimals = toBank ? Amounts.decimals(plugin) : purseDecimals();
            if ((toBank && account.balance() >= level.maxBalance())
                    || payable(calculateInterest(account.balance(), level, interestMultiplier(player)), decimals) <= 0.0
                    || autoPayRetryAt.getOrDefault(player.getUniqueId(), 0L) > now) {
                continue;
            }
            claimInterest(player, false).thenAccept(interest -> {
                announceInterest(player, interest, 0L);
                // stopped by a plugin or refused by the economy: not again every minute
                if (interest.key() == null || !interest.success() && !interest.key().equals("general.busy")) {
                    autoPayRetryAt.put(player.getUniqueId(), now + AUTO_PAY_RETRY_SECONDS);
                }
            });
        }
    }

    // the purse payment failed, so the claim never happened: the next claim may pay this period again
    private CompletableFuture<OperationResult> putBackClaim(Payment payment, BankDatabase.NewAccount key, InterestClaim claim,
                                                            long claimedAt, OperationResult answer) {
        return payments.takeBack(payment, key, (current, depositors, nextSeq) -> restoreClaim(current, claim, claimedAt), false,
                this::cacheIfOnline, answer, OperationResult.fail("interest.needs-staff"));
    }

    public BankLevel getEffectiveLevel(int level) {
        if (levelManager.getLevels().isEmpty()) {
            throw new IllegalStateException("No valid bank levels are configured.");
        }
        return levelManager.getLevel(level)
                .or(() -> levelManager.getLevel(levelManager.getStartingLevel()))
                .or(() -> levelManager.getLevels().values().stream().findFirst())
                .orElseThrow();
    }

    // what an admin rule decided, with the balance before it for the audit report
    private record AdminOutcome(OperationResult result, double before) {
    }

    // staff: who ran the command; it goes into the saved note and the audit report
    private CompletableFuture<OperationResult> adminChange(OfflinePlayer player, String staff, String action, OperationResult notSaved,
                                                           BankDatabase.Rule<OperationResult> rule) {
        BankDatabase.NewAccount key = personal(player);
        return this.<AdminOutcome>save(false, "admin change for " + key.username(), () -> database.change(key, current -> {
            BankDatabase.Change<OperationResult> change = rule.decide(current);
            List<BankDatabase.Ledger> rows = change.ledger().stream().map(row -> new BankDatabase.Ledger(row.account(), row.type(),
                    row.amount(), row.balanceAfter(), messages.get("notes.admin-by", "note", row.note(), "staff", staff))).toList();
            return new BankDatabase.Change<>(change.accounts(), rows, change.contributions(),
                    new AdminOutcome(change.result(), current.balance()));
        }))
                .thenApply(saved -> {
                    if (saved.isEmpty()) {
                        return notSaved;
                    }
                    AdminOutcome outcome = saved.get().result();
                    if (saved.get().written()) {
                        BankAccount account = saved.get().account();
                        cacheIfOnline(account);
                        reportAdmin(account, action, outcome.before(), staff);
                        if (account.balance() != outcome.before()) {
                            announce(BankTransactionEvent.Kind.ADMIN, account.uuid(), account.uuid(),
                                    round(Math.abs(account.balance() - outcome.before())), outcome.before(), account.balance(), null);
                        }
                    }
                    return outcome.result();
                });
    }

    private void reportAdmin(BankAccount account, String action, double before, String staff) {
        try {
            auditSink.recordAdmin(account.uuid(), account.username(), action, before, account.balance(), staff);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "Could not report bank action '" + action + "' for " + account.username(), e);
        }
    }

    /** The stored row for /bank admin balance, created at the starting level when missing. */
    public CompletableFuture<BankAccount> adminAccount(OfflinePlayer player) {
        BankDatabase.NewAccount key = personal(player);
        return onDb("admin read of " + key.username(), () -> database.getOrCreateAccount(key));
    }

    /** The stored account, or an empty one at the starting level; unlike adminAccount this writes nothing. */
    public CompletableFuture<BankAccount> readAccount(OfflinePlayer player) {
        String name = player.getName() == null ? "Unknown" : player.getName();
        return onDb("read bank account " + player.getUniqueId(), () -> loadAccountById(player.getUniqueId(), name));
    }

    public CompletableFuture<List<BankTransaction>> getRecentTransactions(UUID account, int limit) {
        return getRecentTransactions(account, null, limit, 0);
    }

    /** Newest first. type: a stored type id such as DEPOSIT, or null for all. */
    public CompletableFuture<List<BankTransaction>> getRecentTransactions(UUID account, String type, int limit, int offset) {
        return onDb("read transactions of " + account, () -> database.getRecentTransactions(account, type, limit, offset));
    }

    // queued behind bank actions, so on SQLite's single connection they wait instead of freezing the server;
    // one batch of accounts per task, so logins and bank actions get the database thread between batches
    public CompletableFuture<Integer> pruneTransactions(int maxPerPlayer) {
        return onDb("prune bank transactions", () -> database.accountsOverTransactionLimit(maxPerPlayer))
                .thenCompose(accounts -> pruneBatches(accounts, 0, maxPerPlayer, 0));
    }

    private CompletableFuture<Integer> pruneBatches(List<String> accounts, int from, int maxPerPlayer, int removed) {
        if (from >= accounts.size()) {
            return done(removed);
        }
        List<String> batch = accounts.subList(from, Math.min(accounts.size(), from + PRUNE_BATCH));
        return onDb("prune bank transactions", () -> database.pruneTransactions(batch, maxPerPlayer))
                .thenCompose(count -> pruneBatches(accounts, from + PRUNE_BATCH, maxPerPlayer, removed + count));
    }

    public CompletableFuture<Boolean> backup(Path target) {
        return onDb("back up the bank database", () -> database.backupTo(target));
    }

    public CompletableFuture<OperationResult> setBalance(OfflinePlayer player, double amount, String staff) {
        if (!Double.isFinite(amount) || amount < 0.0) {
            return done(OperationResult.fail("admin.result.invalid-amount"));
        }
        double sanitized = Amounts.roundNonNegative(plugin, amount);
        double maxTransaction = plugin.getConfig().getDouble("settings.amount-limits.max-transaction", 1_000_000_000_000.0);
        if (maxTransaction > 0.0 && sanitized > maxTransaction) {
            return done(OperationResult.fail("admin.result.above-limit"));
        }
        return adminChange(player, staff, "admin-set", OperationResult.fail("admin.result.balance-not-saved"), account -> {
            BankLevel level = getEffectiveLevel(account.level());
            double newBalance = round(Math.min(sanitized, level.maxBalance()));
            double discarded = round(sanitized - newBalance);
            String note = discarded > 0
                    ? messages.get("notes.admin-set-balance-capped", "discarded", money(discarded))
                    : messages.get("notes.admin-set-balance");
            BankAccount updated = account.withBalance(newBalance);
            return BankDatabase.Change.write(updated, List.of(ledger(account, "ADMIN_SET", newBalance, newBalance, note)),
                    OperationResult.success(discarded > 0 ? "admin.result.set-balance-capped" : "admin.result.set-balance",
                            "player", updated.username(), "balance", money(newBalance), "discarded", money(discarded)));
        });
    }

    public CompletableFuture<OperationResult> addBalance(OfflinePlayer player, double amount, String staff) {
        double sanitized = Amounts.sanitize(plugin, amount);
        if (sanitized <= 0.0) {
            return done(OperationResult.fail("admin.result.invalid-amount"));
        }
        return adminChange(player, staff, "admin-add", OperationResult.fail("admin.result.balance-not-saved"), account -> {
            BankLevel level = getEffectiveLevel(account.level());
            double newBalance = round(Math.min(account.balance() + sanitized, level.maxBalance()));
            double added = round(newBalance - account.balance());
            double discarded = round(sanitized - added);
            String note = discarded > 0
                    ? messages.get("notes.admin-add-balance-capped", "discarded", money(discarded))
                    : messages.get("notes.admin-add-balance");
            BankAccount updated = account.withBalance(newBalance);
            return BankDatabase.Change.write(updated, List.of(ledger(account, "ADMIN_ADD", added, newBalance, note)),
                    OperationResult.success(discarded > 0 ? "admin.result.add-balance-capped" : "admin.result.add-balance",
                            "player", updated.username(), "amount", money(added), "discarded", money(discarded)));
        });
    }

    public CompletableFuture<OperationResult> removeBalance(OfflinePlayer player, double amount, String staff) {
        double sanitized = Amounts.sanitize(plugin, amount);
        if (sanitized <= 0.0) {
            return done(OperationResult.fail("admin.result.invalid-amount"));
        }
        return adminChange(player, staff, "admin-remove", OperationResult.fail("admin.result.balance-not-saved"), account -> {
            double newBalance = round(Math.max(0.0, account.balance() - sanitized));
            double removed = round(account.balance() - newBalance);
            BankAccount updated = account.withBalance(newBalance);
            return BankDatabase.Change.write(updated,
                    List.of(ledger(account, "ADMIN_REMOVE", removed, newBalance, messages.get("notes.admin-remove-balance"))),
                    OperationResult.success("admin.result.remove-balance", "player", updated.username(), "amount", money(removed)));
        });
    }

    public CompletableFuture<OperationResult> setLevel(OfflinePlayer player, int level, String staff) {
        BankLevel bankLevel = levelManager.getLevel(level).orElse(null);
        if (bankLevel == null) {
            return done(OperationResult.fail("admin.result.unknown-level", "level", String.valueOf(level)));
        }
        return adminChange(player, staff, "admin-level", OperationResult.fail("admin.result.level-not-saved"), account -> {
            double clampedBalance = round(Math.min(account.balance(), bankLevel.maxBalance()));
            double discarded = round(account.balance() - clampedBalance);
            String note = discarded > 0
                    ? messages.get("notes.admin-set-level-capped", "level_name", bankLevel.name(), "discarded", money(discarded))
                    : messages.get("notes.admin-set-level", "level_name", bankLevel.name());
            BankAccount updated = account.withLevel(level).withBalance(clampedBalance);
            return BankDatabase.Change.write(updated, List.of(ledger(account, "ADMIN_LEVEL", discarded, clampedBalance, note)),
                    OperationResult.success(discarded > 0 ? "admin.result.set-level-capped" : "admin.result.set-level",
                            "player", updated.username(), "level", String.valueOf(bankLevel.level()),
                            "level_name", bankLevel.name(), "discarded", money(discarded)));
        });
    }

    public CompletableFuture<OperationResult> resetAccount(OfflinePlayer player, String staff) {
        return adminChange(player, staff, "admin-reset", OperationResult.fail("admin.result.reset-not-saved"), account -> {
            BankAccount updated = new BankAccount(account.uuid(), account.username(), 0.0, levelManager.getStartingLevel(), 0L, false);
            return BankDatabase.Change.write(updated, List.of(ledger(account, "ADMIN_RESET", 0.0, 0.0, messages.get("notes.admin-reset"))),
                    OperationResult.success("admin.result.reset", "player", updated.username()));
        });
    }

    public List<String> describeBalance(Player player) {
        BankAccount account = getAccount(player);
        BankLevel level = getEffectiveLevel(account.level());
        return messages.lines("info.balance",
                "level", String.valueOf(level.level()),
                "level_name", level.name(),
                "balance", money(account.balance()),
                "max_balance", money(level.maxBalance()),
                "max_interest", money(level.maxInterest()),
                "next_interest", money(nextInterest(player, account, level)));
    }

    public List<String> describeNextUpgrade(Player player) {
        return describeNextUpgrade(player, getAccount(player));
    }

    public List<String> describeNextUpgrade(OfflinePlayer player, BankAccount account) {
        BankLevel nextLevel = priced(levelManager.getNextLevel(account.level()).orElse(null));
        if (nextLevel == null) {
            return messages.lines("info.max-level");
        }
        if (!upgradeUnlocked(player, account)) {
            return messages.lines("info.upgrades-locked",
                    "required", money(getUpgradeUnlockCombinedBalance()),
                    "combined", money(account.balance() + getWalletBalance(player)));
        }
        return messages.lines("info.next-upgrade",
                "level", String.valueOf(nextLevel.level()),
                "level_name", nextLevel.name(),
                "money_cost", money(nextLevel.upgradeMoneyCost()),
                "item_cost", itemCostText(nextLevel),
                "max_balance", money(nextLevel.maxBalance()),
                "max_interest", money(nextLevel.maxInterest()));
    }

    // a level whose item lines could not be read says so, rather than look money-only
    private String itemCostText(BankLevel level) {
        if (levelManager.isUpgradeDisabled(level.level())) {
            return messages.get("format.upgrade-unavailable");
        }
        return itemCostText(level.itemRequirements());
    }

    private String itemCostText(List<ItemRequirement> requirements) {
        if (requirements.isEmpty()) {
            return messages.get("format.no-items");
        }
        return joinItems(requirements.stream().map(this::itemName).toList());
    }

    private String itemName(ItemRequirement requirement) {
        return messages.get("format.item-cost", "amount", String.valueOf(requirement.amount()), "item", requirement.prettyName());
    }

    private String joinItems(List<String> items) {
        return String.join(messages.get("format.item-separator"), items);
    }

    /** Empty if maxed or the next tier needs no items. */
    public List<ItemRequirement> nextUpgradeItemRequirements(BankAccount account) {
        return levelManager.getNextLevel(account.level())
                .map(BankLevel::itemRequirements).orElse(List.of());
    }

    public int heldItemCount(Player player, ItemRequirement requirement) {
        return countItems(player.getInventory(), requirement);
    }

    public String money(double amount) {
        return Text.money(amount, plugin.getConfig().getString("settings.currency-symbol", "$"));
    }

    /** "all", "half" or a percentage of what there is, or a plain amount; null when it is none of these. */
    public Double amountOf(String text, double available) {
        String word = text.trim().toLowerCase(Locale.ROOT);
        double share;
        if (word.equals("all")) {
            share = 1.0;
        } else if (word.equals("half")) {
            share = 0.5;
        } else if (PERCENT.matcher(word).matches()) {
            share = Double.parseDouble(word.substring(0, word.length() - 1)) / 100.0;
            if (share <= 0.0 || share > 1.0) {
                return null;
            }
        } else {
            return Amounts.parse(plugin, text);
        }
        // above the per-transaction limit "all" moves as much as one transaction may
        double limit = plugin.getConfig().getDouble("settings.amount-limits.max-transaction", 1_000_000_000_000.0);
        return limit > 0.0 ? Math.min(available * share, limit) : available * share;
    }

    public String shortMoney(double amount) {
        return Text.shortMoney(amount, plugin.getConfig().getString("settings.currency-symbol", "$"));
    }

    public double getWalletBalance(OfflinePlayer player) {
        return vaultHook.getEconomy().getBalance(player);
    }

    // same statistic RoyalTrade's gate reads; works for offline players
    private double playtimeHours(OfflinePlayer player) {
        return player.getStatistic(org.bukkit.Statistic.PLAY_ONE_MINUTE) / 20.0 / 3600.0;
    }


    public String getInterestTimeRemaining(Player player) {
        return getInterestTimeRemaining(getAccount(player));
    }

    public String getInterestTimeRemaining(BankAccount account) {
        long cooldownSeconds = interestCooldownHours() * 3600L;
        long nextAllowed = account.lastInterestClaim() + cooldownSeconds;
        long now = Instant.now().getEpochSecond();
        if (account.lastInterestClaim() <= 0 || now >= nextAllowed) {
            return messages.get(claimOnlyStartsPeriod(account) ? "format.not-earning-yet" : "format.ready-now");
        }
        return formatDuration(nextAllowed - now);
    }

    // money the account holds now, but nothing it held for a full period: a claim pays nothing and starts the period
    private boolean claimOnlyStartsPeriod(BankAccount account) {
        BankLevel level = getEffectiveLevel(account.level());
        return round(calculateInterest(account.minBalanceSinceClaim(), level, 1.0)) <= 0.0
                && round(calculateInterest(account.balance(), level, 1.0)) > 0.0;
    }

    // what the next claim pays: interest on the lowest balance held since the last claim
    public double nextInterest(OfflinePlayer player, BankAccount account, BankLevel level) {
        return calculateInterest(account.minBalanceSinceClaim(), level, interestMultiplier(player));
    }

    // uses the current mayor multiplier, so call it on the main thread
    public double calculateInterest(double balance, BankLevel level) {
        return calculateInterest(balance, level, interestMultiplier());
    }

    // rateMultiplier scales every tranche's rate; the level and per-claim caps still apply afterwards
    double calculateInterest(double balance, BankLevel level, double rateMultiplier) {
        double interest = 0.0;
        for (InterestTranche tranche : level.interestTranches()) {
            interest += tranche.calculate(balance);
        }
        interest *= rateMultiplier;
        // A negative max-interest means "no per-level cap"; 0 means "no interest for this tier".
        double levelCap = level.maxInterest() < 0.0 ? Double.MAX_VALUE : level.maxInterest();
        if (plugin.getConfig().getBoolean("settings.max-daily-interest.enabled", true)) {
            double globalCap = plugin.getConfig().getDouble("settings.max-daily-interest.amount", Double.MAX_VALUE);
            if (globalCap >= 0.0) {
                levelCap = Math.min(levelCap, globalCap);
            }
        }
        return Math.min(interest, levelCap);
    }

    /** The sitting mayor's interest multiplier, 1.0 without RoyalMayors. Main thread. */
    public double interestMultiplier() {
        double max = plugin.getConfig().getDouble("interest.mayor-multiplier-max", DEFAULT_MAYOR_INTEREST_MAX);
        return clampInterestMultiplier(mayors.serverMultiplier(MAYOR_INTEREST_KEY), max);
    }

    /** The mayor's multiplier times the best interest.permission-multipliers entry the player has; none while offline. */
    public double interestMultiplier(OfflinePlayer player) {
        return interestMultiplier() * permissionMultiplier(player);
    }

    private double permissionMultiplier(OfflinePlayer offline) {
        Player player = offline instanceof Player online ? online : offline.getPlayer();
        ConfigurationSection section = plugin.getConfig().getConfigurationSection("interest.permission-multipliers");
        double best = 0.0;
        if (section != null && player != null) {
            for (String name : section.getKeys(false)) {
                double multiplier = section.getDouble(name, 0.0);
                if (multiplier > best && Double.isFinite(multiplier) && player.hasPermission("royalbank.interest." + name)) {
                    best = multiplier;
                }
            }
        }
        return best > 0.0 ? best : 1.0;
    }

    static double clampInterestMultiplier(double raw, double configuredMax) {
        double max = Double.isFinite(configuredMax) ? Math.max(1.0, configuredMax) : DEFAULT_MAYOR_INTEREST_MAX;
        return MayorsModifiers.clamp(raw, MAYOR_INTEREST_MIN, max);
    }

    public boolean hasUpgradeUnlocked(Player player) {
        return upgradeUnlocked(player, getAccount(player));
    }

    public boolean upgradeUnlocked(OfflinePlayer player, BankAccount account) {
        return account.level() > levelManager.getStartingLevel()
                || account.balance() + getWalletBalance(player) >= getUpgradeUnlockCombinedBalance();
    }

    public double getCombinedBalance(Player player) {
        return getAccount(player).balance() + getWalletBalance(player);
    }

    public double getUpgradeUnlockCombinedBalance() {
        return plugin.getConfig().getDouble("settings.upgrade-unlock-combined-balance", 10_000_000.0);
    }

    // at least one hour: 0 or less would let /bank interest pay out back to back. Tests lower the floor.
    long minimumInterestCooldownHours = 1L;

    private long interestCooldownHours() {
        return Math.max(minimumInterestCooldownHours,
                plugin.getConfig().getLong("settings.interest-cooldown-hours", DEFAULT_INTEREST_COOLDOWN_HOURS));
    }

    private double round(double value) {
        if (!Double.isFinite(value)) {
            return 0.0;
        }
        return BigDecimal.valueOf(value).setScale(Amounts.decimals(plugin), RoundingMode.HALF_UP).doubleValue();
    }

    // Money that crosses to or from the purse, rounded down to what the economy keeps: a whole-number economy
    // asked for 0.5 moves 0 or 1, which would burn or mint the difference. round() first, or 99.999999 becomes 99.
    // never more than value; the tiny addition keeps 0.29999999999 from losing its last coin
    double purseRoundedDown(double value) {
        return Amounts.roundDown(value + 1e-9, purseDecimals());
    }

    private double purseAmount(double value) {
        return payable(value, purseDecimals());
    }

    private double payable(double value, int decimals) {
        double rounded = round(value);
        return decimals >= Amounts.decimals(plugin) ? rounded : Amounts.roundDown(rounded, decimals);
    }

    // main thread
    private int purseDecimals() {
        return Math.min(Amounts.decimals(plugin), vaultHook.fractionalDigits().orElse(Amounts.decimals(plugin)));
    }

    // the smallest deposit or withdrawal: the configured minimum, or the economy's smallest coin when that is more
    private double purseMinimum() {
        double coin = BigDecimal.ONE.movePointLeft(purseDecimals()).doubleValue();
        return Math.max(coin, minTransaction());
    }

    private double minTransaction() {
        return plugin.getConfig().getDouble("settings.amount-limits.min-transaction", 0.01);
    }

    private List<String> getMissingItems(Player player, List<ItemRequirement> requirements) {
        List<String> missing = new ArrayList<>();
        for (ItemRequirement requirement : requirements) {
            int count = countItems(player.getInventory(), requirement);
            if (count < requirement.amount()) {
                missing.add(messages.get("format.item-have", "item", itemName(requirement), "count", String.valueOf(count)));
            }
        }
        return missing;
    }

    private int countItems(PlayerInventory inventory, ItemRequirement requirement) {
        int count = 0;
        for (ItemStack item : inventory.getContents()) {
            if (matchesRequirement(item, requirement)) {
                count += item.getAmount();
            }
        }
        return count;
    }

    private void removeItems(Player player, List<ItemRequirement> requirements) {
        for (ItemRequirement requirement : requirements) {
            int remaining = requirement.amount();
            ItemStack[] contents = player.getInventory().getContents();
            for (int index = 0; index < contents.length; index++) {
                ItemStack item = contents[index];
                if (!matchesRequirement(item, requirement)) {
                    continue;
                }

                int remove = Math.min(item.getAmount(), remaining);
                item.setAmount(item.getAmount() - remove);
                remaining -= remove;
                if (item.getAmount() <= 0) {
                    contents[index] = null;
                }
                if (remaining <= 0) {
                    break;
                }
            }
            player.getInventory().setContents(contents);
        }
    }

    boolean matchesRequirement(ItemStack item, ItemRequirement requirement) {
        if (item == null || item.getType().isAir()) {
            return false;
        }
        if (requirement.type() == RequirementType.VANILLA) {
            return item.getType() == requirement.material() && !hasKnownCustomItemTag(item);
        }
        return matchesEcoItem(item, requirement.customItemId());
    }

    private boolean hasKnownCustomItemTag(ItemStack item) {
        if (!item.hasItemMeta()) {
            return false;
        }
        PersistentDataContainer container = item.getItemMeta().getPersistentDataContainer();

        // only EcoItems' own keys, so other plugins tagging vanilla items don't block vanilla upgrades
        return hasPdcString(container, "ecoitems", "item")
                || hasPdcString(container, "ecoweapons", "weapon");
    }

    private boolean matchesEcoItem(ItemStack item, String customItemId) {
        if (!item.hasItemMeta() || customItemId == null) {
            return false;
        }

        String normalized = customItemId.toLowerCase(Locale.ROOT);
        String[] parts = normalized.split(":", 2);
        String namespace = parts.length == 2 ? parts[0] : "ecoitems";
        String wantedId = parts.length == 2 ? parts[1] : normalized;
        PersistentDataContainer container = item.getItemMeta().getPersistentDataContainer();

        // ecoitems:item = <id>
        if (matchesPdcString(container, namespace, "item", wantedId)) {
            return true;
        }

        // legacy EcoWeapons tag (see EcoItems' ItemUtils.kt)
        if (namespace.equals("ecoitems") && matchesPdcString(container, "ecoweapons", "weapon", wantedId)) {
            return true;
        }

        // "ecoitem" alias used in some configs
        if (namespace.equals("ecoitem")) {
            return matchesEcoItem(item, "ecoitems:" + wantedId);
        }
        // items of any other eco plugin (EcoArmor, Talismans, ...), which keep their own tags
        return eco().matches(item, normalized);
    }

    // made on first use: eco enables before RoyalBank, but unit tests have no server
    private EcoHook eco() {
        if (eco == null) {
            eco = new EcoHook();
        }
        return eco;
    }

    private boolean hasPdcString(PersistentDataContainer container, String namespace, String key) {
        NamespacedKey namespacedKey = new NamespacedKey(namespace, key);
        return container.has(namespacedKey, PersistentDataType.STRING);
    }

    private boolean matchesPdcString(PersistentDataContainer container, String namespace, String key, String wantedId) {
        NamespacedKey namespacedKey = new NamespacedKey(namespace, key);
        String value = container.get(namespacedKey, PersistentDataType.STRING);
        if (value == null) {
            return false;
        }
        String normalizedValue = value.toLowerCase(Locale.ROOT);
        return normalizedValue.equals(wantedId) || normalizedValue.equals(namespace + ":" + wantedId);
    }

    private String formatDuration(long seconds) {
        long hours = seconds / 3600L;
        long minutes = (seconds % 3600L) / 60L;
        if (hours > 0) {
            return messages.get("format.duration-hours", "hours", String.valueOf(hours), "minutes", String.valueOf(minutes));
        }
        return messages.get("format.duration-minutes", "minutes", String.valueOf(minutes));
    }
}
