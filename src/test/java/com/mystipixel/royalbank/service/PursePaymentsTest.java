package com.mystipixel.royalbank.service;

import com.mystipixel.royalbank.config.BankLevel;
import com.mystipixel.royalbank.config.InterestTranche;
import com.mystipixel.royalbank.config.ItemRequirement;
import com.mystipixel.royalbank.config.LevelManager;
import com.mystipixel.royalbank.config.RequirementType;
import com.mystipixel.royalbank.data.BankAccount;
import com.mystipixel.royalbank.data.BankDatabase;
import com.mystipixel.royalbank.data.Payment;
import com.mystipixel.royalbank.hooks.VaultHook;
import com.mystipixel.royalbank.message.TestMessages;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.MockedStatic;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;
import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

// Purse and bank must add up to the same sum at every step of every payment.
class PursePaymentsTest {

    private static final BankLevel STARTER = new BankLevel(1, "Starter Account", 10_000.0, 2.0, 1_000.0,
            0.0, List.of(), List.of(new InterestTranche(0.0, 10_000.0, 2.0)));
    private static final BankLevel GOLD = new BankLevel(2, "Gold Account", 20_000.0, 2.0, 1_000.0,
            300.0, List.of(), List.of(new InterestTranche(0.0, 20_000.0, 2.0)));
    private static final double PURSE = 1_000.0;
    private static final double BANK = 1_000.0;
    private static final UUID STEVE = UUID.nameUUIDFromBytes("Steve".getBytes());
    private static final UUID COOP = UUID.nameUUIDFromBytes("Coop".getBytes());

    enum Action { DEPOSIT, WITHDRAW, SHARED_DEPOSIT, SHARED_WITHDRAW, UPGRADE, INTEREST }

    @TempDir
    Path folder;

    private MockedStatic<Bukkit> bukkit;
    private double purse;
    private boolean purseRefuses;
    private boolean purseBreaks;
    private Player steve;
    private final List<Server> started = new ArrayList<>();

    /** One run of the plugin on a database file. */
    private final class Server {
        final TestThreads threads = new TestThreads("Payments-Test");
        final CountDownLatch dead = new CountDownLatch(1);
        final List<String> told = new ArrayList<>();
        final BankDatabase database;
        final BankService service;
        final LevelManager levels = mock(LevelManager.class);
        volatile int connections;
        volatile int allowed = Integer.MAX_VALUE;
        volatile boolean stuck;
        volatile boolean down;
        volatile int downAfter = Integer.MAX_VALUE;
        volatile int loseCommit = -1;

        Server(Path data) {
            JavaPlugin plugin = mock(JavaPlugin.class);
            YamlConfiguration config = TestMessages.bundledConfig();
            config.set("settings.first-deposit-bonus.enabled", false);
            config.set("settings.upgrade-unlock-combined-balance", 0.0);
            config.set("settings.pay-interest-to-bank", false);
            when(plugin.getConfig()).thenReturn(config);
            when(plugin.getDataFolder()).thenReturn(data.toFile());
            when(plugin.getLogger()).thenReturn(Logger.getLogger("PursePaymentsTest"));
            database = new BankDatabase(plugin, this::watched);
            assertTrue(database.connect());
            when(levels.getLevels()).thenReturn(Map.of(1, STARTER, 2, GOLD));
            when(levels.getLevel(1)).thenReturn(Optional.of(STARTER));
            when(levels.getLevel(2)).thenReturn(Optional.of(GOLD));
            when(levels.getNextLevel(1)).thenReturn(Optional.of(GOLD));
            when(levels.getStartingLevel()).thenReturn(1);
            Economy economy = economy();
            VaultHook vault = mock(VaultHook.class);
            when(vault.getEconomy()).thenReturn(economy);
            service = new BankService(plugin, database, levels, vault, TestMessages.bundled(data), threads.db);
            started.add(this);
        }

        // counts connections, holds the one after the last allowed, and can swallow the answer to a commit
        private DataSource watched(DataSource pool) {
            return proxy(DataSource.class, pool, (method, args) -> {
                if (!method.equals("getConnection")) {
                    return null;
                }
                if (down || connections >= downAfter) {
                    throw new SQLException("database is down");
                }
                if (connections >= allowed) {
                    stuck = true;
                    dead.await();
                    throw new SQLException("the server is dead");
                }
                connections++;
                boolean lose = loseCommit == connections;
                Connection connection = pool.getConnection();
                boolean[] transaction = {false};
                return proxy(Connection.class, connection, (name, arguments) -> {
                    if (name.equals("createStatement")) {
                        transaction[0] = true;
                        return statement(connection.createStatement(), lose);
                    }
                    return !lose || transaction[0] || !name.equals("prepareStatement") || arguments.length != 1 ? null
                            : single(connection.prepareStatement((String) arguments[0]));
                });
            });
        }

        // a statement outside a transaction: done, but the answer is lost
        private PreparedStatement single(PreparedStatement real) {
            return proxy(PreparedStatement.class, real, (name, args) -> {
                if (name.equals("executeUpdate")) {
                    real.executeUpdate();
                    down = true;
                    throw new SQLException("connection lost");
                }
                return null;
            });
        }

        private Statement statement(Statement real, boolean lose) {
            return proxy(Statement.class, real, (name, args) -> {
                if (lose && name.equals("execute") && args[0].equals("COMMIT")) {
                    real.execute("COMMIT");
                    down = true;
                    throw new SQLException("connection lost");
                }
                return null;
            });
        }

        CompletableFuture<?> start(Action action) {
            return switch (action) {
                case DEPOSIT -> service.deposit(steve, 300.0);
                case WITHDRAW -> service.withdraw(steve, 300.0);
                case SHARED_DEPOSIT -> service.accountDepositAsync(steve, COOP, "Coop", 300.0);
                case SHARED_WITHDRAW -> service.accountWithdrawAsync(steve, COOP, "Coop", 300.0);
                case UPGRADE -> service.upgrade(steve);
                case INTEREST -> service.claimInterest(steve, true);
            };
        }

        // waits until the database thread is idle or held
        void databaseIdle() throws Exception {
            CompletableFuture<Object> marker = threads.db.submit("marker", () -> null);
            while (!stuck) {
                try {
                    marker.get(5, TimeUnit.MILLISECONDS);
                    return;
                } catch (TimeoutException e) {
                    // still working
                }
            }
        }

        double stored(UUID account) {
            return database.getAccount(account).map(BankAccount::balance).orElse(0.0);
        }

        void stop() {
            dead.countDown();
            threads.shutdown();
            database.close();
        }
    }

    interface Hook {
        Object call(String method, Object[] args) throws Exception;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T target, Hook hook) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
            Object replaced = hook.call(method.getName(), args);
            if (replaced != null) {
                return replaced;
            }
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    @BeforeEach
    void setUp() {
        bukkit = mockStatic(Bukkit.class);
        steve = mock(Player.class);
        when(steve.getUniqueId()).thenReturn(STEVE);
        when(steve.getName()).thenReturn("Steve");
        when(steve.isOnline()).thenReturn(true);
        PlayerInventory inventory = mock(PlayerInventory.class);
        when(inventory.getContents()).thenReturn(new ItemStack[0]);
        when(steve.getInventory()).thenReturn(inventory);
        bukkit.when(() -> Bukkit.getOfflinePlayer(STEVE)).thenReturn(steve);
        bukkit.when(() -> Bukkit.getPlayer(STEVE)).thenReturn(steve);
        purse = PURSE;
    }

    @AfterEach
    void tearDown() {
        started.forEach(Server::stop);
        bukkit.close();
    }

    private Economy economy() {
        Economy economy = mock(Economy.class);
        when(economy.getName()).thenReturn("TestCoins");
        when(economy.getBalance(any(OfflinePlayer.class))).thenAnswer(i -> purse);
        when(economy.hasAccount(any(OfflinePlayer.class))).thenReturn(true);
        when(economy.has(any(OfflinePlayer.class), anyDouble())).thenAnswer(i -> purse >= i.getArgument(1, Double.class));
        when(economy.withdrawPlayer(any(OfflinePlayer.class), anyDouble())).thenAnswer(i -> move(-i.getArgument(1, Double.class)));
        when(economy.depositPlayer(any(OfflinePlayer.class), anyDouble())).thenAnswer(i -> purseRefuses
                ? new EconomyResponse(0, purse, EconomyResponse.ResponseType.FAILURE, "purse is full")
                : move(i.getArgument(1, Double.class)));
        return economy;
    }

    private EconomyResponse move(double amount) {
        if (purseBreaks) {
            throw new IllegalStateException("economy broke");
        }
        purse += amount;
        return new EconomyResponse(Math.abs(amount), purse, EconomyResponse.ResponseType.SUCCESS, null);
    }

    private Server server(String name) throws Exception {
        Path data = Files.createDirectories(folder.resolve(name));
        Server server = new Server(data);
        if (server.database.getAccount(STEVE).isEmpty()) {
            assertTrue(server.database.saveAccount(new BankAccount(STEVE, "Steve", BANK, 1, 0L, true)));
            assertTrue(server.database.saveAccount(new BankAccount(COOP, "Coop", BANK, 1, 0L, true)));
        }
        server.threads.run(server.service.loadAccount(steve));
        server.connections = 0;
        return server;
    }

    private static int check(Server server) {
        return server.threads.run(server.service.checkUnfinishedPayments("here", 0L, Runnable::run));
    }

    // purse and both accounts, corrected for what an upgrade costs and interest adds
    private double total(Server server) {
        BankAccount bank = server.database.getAccount(STEVE).orElseThrow();
        return purse + bank.balance() + server.stored(COOP) + (bank.level() == 2 ? 300.0 : 0.0)
                - (bank.lastInterestClaim() > 0 ? 20.0 : 0.0);
    }

    @ParameterizedTest
    @EnumSource(Action.class)
    void purseAndBankAddUpAfterARestartAtAnyStep(Action action) throws Exception {
        double whole = PURSE + BANK + BANK;
        boolean finished = false;
        int unfinished = 0;
        // after: the main thread never heard of the last database answer; otherwise it did everything it could
        for (int allowed = 0; !finished; allowed++) {
            assertTrue(allowed < 12, "the action never finished");
            for (boolean heard : List.of(false, true)) {
                for (boolean purseSaved : List.of(true, false)) {
                    purse = PURSE;
                    String name = allowed + "-" + heard + "-" + purseSaved;
                    Server server = server(name);
                    check(server);
                    server.connections = 0;
                    server.allowed = allowed;
                    CompletableFuture<?> result = server.start(action);
                    server.databaseIdle();
                    while (server.connections < allowed && !server.stuck && server.threads.main.drain()) {
                        server.databaseIdle();
                    }
                    if (heard) {
                        server.threads.main.drain();
                        server.databaseIdle();
                    }
                    finished = heard && !server.stuck && result.isDone();
                    double lastPurse = purse;

                    // the file as the dead server left it, opened by the next one
                    Path data = Files.createDirectories(folder.resolve(name + "-next"));
                    for (String file : List.of("bank.db", "bank.db-wal")) {
                        if (Files.exists(folder.resolve(name).resolve(file))) {
                            Files.copy(folder.resolve(name).resolve(file), data.resolve(file));
                        }
                    }
                    Server next = new Server(data);
                    boolean open = !next.database.openPayments().isEmpty();
                    // an economy that had not saved the purse yet only matters while the payment is recorded
                    purse = purseSaved || !open ? lastPurse : PURSE;
                    unfinished += open ? 1 : 0;
                    String where = action + " stopped at " + name;
                    assertEquals(0, check(next), where);
                    assertEquals(whole, total(next), 1e-9, where);
                    assertEquals(List.of(), next.database.openPayments(), where);
                    assertEquals(0, check(next), "a second start has nothing left to do");
                    assertEquals(whole, total(next), 1e-9, where);
                }
            }
        }
        assertTrue(unfinished > 0, "no payment was ever caught half way");
    }

    @ParameterizedTest
    @EnumSource(Action.class)
    void purseAndBankAddUpWhenAnAnswerIsMissing(Action action) throws Exception {
        for (int lost = 1; lost <= 4; lost++) {
            purse = PURSE;
            Server server = server("lost-" + lost);
            server.loseCommit = lost;
            server.threads.run(server.start(action));
            server.threads.settle();
            server.service.retryPayments();
            server.threads.settle();
            server.down = false;
            for (int i = 0; i < 3; i++) {
                server.service.retryPayments();
                server.threads.settle();
            }
            assertEquals(PURSE + BANK + BANK, total(server), 1e-9, action + " lost answer " + lost);
            assertEquals(List.of(), server.database.openPayments(), action + " lost answer " + lost);
        }
    }

    @Test
    void aDepositTheDatabaseCannotAnswerIsFinishedLater() throws Exception {
        Server server = server("later");
        server.loseCommit = 2;
        assertEquals("payment.pending", server.threads.run(server.service.deposit(steve, 300.0)).key());
        server.down = false;
        server.service.retryPayments();
        server.threads.settle();
        assertEquals(BANK + 300.0, server.stored(STEVE), 1e-9);
        assertEquals(PURSE - 300.0, purse, 1e-9);
    }

    @Test
    void aPurseThatNeitherMatchesIsLeftToStaff() throws Exception {
        Server server = server("staff");
        Payment odd = new Payment(UUID.randomUUID(), "here", STEVE, STEVE, "Steve", Payment.Kind.DEPOSIT, Payment.State.OPEN,
                300.0, 5_000.0, "TestCoins", 1L);
        server.database.openPayment(odd);
        assertEquals(1, check(server));
        assertEquals(BANK, server.stored(STEVE), 1e-9);
        Payment held = server.threads.run(server.service.unfinishedPayments()).getFirst();
        assertEquals(odd.withState(Payment.State.HELD), held);

        assertTrue(server.threads.run(server.service.finishPayment(held, true, "Admin")).success());
        assertEquals("admin.payments.gone", server.threads.run(server.service.finishPayment(held, true, "Admin")).key());
        assertEquals(BANK + 300.0, server.stored(STEVE), 1e-9, "paid once");
    }

    @Test
    void anotherServersPaymentsAreNotTouched() throws Exception {
        Server server = server("other");
        Payment running = new Payment(UUID.randomUUID(), "there", STEVE, STEVE, "Steve", Payment.Kind.DEPOSIT, Payment.State.OPEN,
                300.0, PURSE, "TestCoins", java.time.Instant.now().getEpochSecond());
        server.database.openPayment(running);
        assertEquals(0, check(server));
        assertEquals(List.of(running), server.database.openPayments());
        assertEquals(List.of(), server.threads.run(server.service.unfinishedPayments()), "it may still be running");
    }

    @Test
    void anotherEconomySaysNothingAboutThePurse() {
        Payment payment = new Payment(UUID.randomUUID(), "here", STEVE, STEVE, "Steve", Payment.Kind.WITHDRAW, Payment.State.OPEN,
                300.0, PURSE, "TestCoins", 1L);
        assertEquals(Payment.Verdict.MISSING, payment.judge(PURSE, "TestCoins"));
        assertEquals(Payment.Verdict.NOTHING_MISSING, payment.judge(PURSE + 300.0, "TestCoins"));
        assertEquals(Payment.Verdict.UNCLEAR, payment.judge(PURSE + 150.0, "TestCoins"));
        assertEquals(Payment.Verdict.UNCLEAR, payment.judge(PURSE, "Other"));
    }

    @Test
    void anEconomyThatThrowsIsNeverAskedTwice() throws Exception {
        Server server = server("throws");
        purseBreaks = true;
        assertEquals("payment.held", server.threads.run(server.service.deposit(steve, 300.0)).key());
        assertEquals("withdraw.needs-staff", server.threads.run(server.service.withdraw(steve, 300.0)).key());
        purseBreaks = false;
        server.service.retryPayments();
        server.threads.settle();
        assertEquals(PURSE, purse, 1e-9);
        assertEquals(2, server.database.openPayments().size());
        assertEquals(2, server.service.paymentsWaitingForStaff());
    }

    // what staff were asked to look at stays theirs, whatever the purse happens to hold at the next start
    @Test
    void aHeldPaymentIsNotDecidedByALaterStart() throws Exception {
        for (double later : new double[]{PURSE - 300.0, PURSE + 300.0}) {
            purse = PURSE;
            Server server = server("held-" + later);
            check(server);
            purseBreaks = true;
            server.threads.run(server.service.deposit(steve, 300.0));
            server.threads.run(server.service.withdraw(steve, 300.0));
            purseBreaks = false;
            server.threads.settle();
            purse = later;
            Server next = new Server(folder.resolve("held-" + later));
            assertEquals(2, check(next));
            assertEquals(BANK - 300.0, next.stored(STEVE), 1e-9);
            assertEquals(2, next.database.openPayments().size());
        }
    }

    @Test
    void anUnclearPaymentIsLookedAtOnce() throws Exception {
        Server server = server("once");
        server.database.openPayment(new Payment(UUID.randomUUID(), "here", STEVE, STEVE, "Steve", Payment.Kind.DEPOSIT,
                Payment.State.OPEN, 300.0, PURSE, "TestCoins", 1L));
        purse = 5.0;
        assertEquals(1, check(server));
        purse = PURSE - 300.0;
        Server next = new Server(folder.resolve("once"));
        assertEquals(1, check(next));
        assertEquals(BANK, next.stored(STEVE), 1e-9);
    }

    @Test
    void aStartWithoutADatabaseLeavesPaymentsToStaff() throws Exception {
        Server server = server("no-start");
        server.database.openPayment(new Payment(UUID.randomUUID(), "here", STEVE, STEVE, "Steve", Payment.Kind.DEPOSIT,
                Payment.State.OPEN, 300.0, PURSE, "TestCoins", 1L));
        server.down = true;
        check(server);
        server.down = false;
        server.service.retryPayments();
        server.threads.settle();
        assertEquals(1, server.service.paymentsWaitingForStaff());
        assertEquals(Payment.State.HELD, server.database.openPayments().getFirst().state());
    }

    // the record outlived its payment because the database was away; the purse went on without it
    @Test
    void aPaymentFromWellBeforeTheStopIsLeftToStaff() throws Exception {
        Server server = server("older");
        server.database.openPayment(new Payment(UUID.randomUUID(), "here", STEVE, STEVE, "Steve", Payment.Kind.WITHDRAW,
                Payment.State.OPEN, 300.0, PURSE, "TestCoins", 1_000L));
        assertEquals(1, server.threads.run(server.service.checkUnfinishedPayments("here", 1_010L, Runnable::run)));
        assertEquals(BANK, server.stored(STEVE), 1e-9);
        assertEquals(1, server.database.openPayments().size());
    }

    // needs no amount, so it is there at first; after the save the player is not
    private void itemsAreGoneAfterTheSave(Server server) {
        needsItem(server);
        bukkit.when(() -> Bukkit.getPlayer(STEVE)).thenReturn(null);
    }

    private static void needsItem(Server server) {
        BankLevel withItem = new BankLevel(2, "Gold Account", 20_000.0, 2.0, 1_000.0, 300.0,
                List.of(new ItemRequirement(RequirementType.VANILLA, Material.GOLD_BLOCK, null, 0)), GOLD.interestTranches());
        when(server.levels.getNextLevel(1)).thenReturn(Optional.of(withItem));
        when(server.levels.getNextLevel(2)).thenReturn(Optional.of(
                new BankLevel(3, "Third Account", 30_000.0, 2.0, 1_000.0, 100.0, List.of(), GOLD.interestTranches())));
    }

    // the database is away from the save on; which connections: record, settle, undo
    private Server upgradeThatWaitsForItsUndo(String name) throws Exception {
        Server server = server(name);
        check(server);
        server.connections = 0;
        itemsAreGoneAfterTheSave(server);
        server.downAfter = 2;
        assertEquals("payment.pending", ((OperationResult) server.threads.run(server.start(Action.UPGRADE))).key());
        return server;
    }

    @Test
    void anUpgradeWhoseItemsAreTakenLeavesNoRecord() throws Exception {
        Server server = server("items");
        needsItem(server);
        assertTrue(((OperationResult) server.threads.run(server.start(Action.UPGRADE))).success());
        server.threads.settle();
        assertEquals(List.of(), server.database.openPayments());
        assertEquals(2, server.database.getAccount(STEVE).orElseThrow().level());
        assertEquals(PURSE - 300.0, purse, 1e-9);
    }

    @Test
    void anUpgradeWithoutItsItemsIsKeptForStaffOverARestart() throws Exception {
        for (boolean back : List.of(true, false)) {
            Server server = upgradeThatWaitsForItsUndo("items-" + back);
            purse = PURSE - 300.0;
            Server next = new Server(folder.resolve("items-" + back));
            assertEquals(1, check(next));
            Payment left = next.threads.run(next.service.unfinishedPayments()).getFirst();
            assertEquals(Payment.State.ITEMS_HELD, left.state());
            assertTrue(next.threads.run(next.service.finishPayment(left, back, "Admin")).success());
            BankAccount account = next.database.getAccount(STEVE).orElseThrow();
            assertEquals(back ? 1 : 2, account.level());
            assertEquals(back ? BANK + 300.0 : BANK, account.balance(), 1e-9);
            assertEquals(List.of(), next.database.openPayments());
            // the first server comes back to it after all
            server.downAfter = Integer.MAX_VALUE;
            server.service.retryPayments();
            server.threads.settle();
            assertEquals(PURSE - 300.0, purse, 1e-9);
            assertEquals(account.level(), next.database.getAccount(STEVE).orElseThrow().level());
            purse = PURSE;
            bukkit.when(() -> Bukkit.getPlayer(STEVE)).thenReturn(steve);
        }
    }

    @Test
    void noOtherUpgradeGoesOnTopOfOneThatMayBeTakenBack() throws Exception {
        Server server = upgradeThatWaitsForItsUndo("on-top");
        Server other = new Server(folder.resolve("on-top"));
        needsItem(other);
        other.threads.run(other.service.loadAccount(steve));
        assertEquals("upgrade.earlier-unfinished", ((OperationResult) other.threads.run(other.start(Action.UPGRADE))).key());
        other.threads.settle();
        server.downAfter = Integer.MAX_VALUE;
        server.service.retryPayments();
        server.threads.settle();
        assertEquals(1, server.database.getAccount(STEVE).orElseThrow().level());
        assertEquals(PURSE, purse, 1e-9);
        assertEquals(List.of(), server.database.openPayments());
    }

    @Test
    void aPurseOtherServersMayUseIsNotCompared() throws Exception {
        for (Payment.Kind kind : List.of(Payment.Kind.DEPOSIT, Payment.Kind.WITHDRAW)) {
            Server server = server("shared-" + kind);
            server.database.beat("there", "run", true);
            server.database.openPayment(new Payment(UUID.randomUUID(), "here", STEVE, STEVE, "Steve", kind,
                    Payment.State.OPEN, 300.0, kind.fromPurse() ? PURSE + 300.0 : PURSE, "TestCoins", 1L));
            assertEquals(1, check(server));
            assertEquals(BANK, server.stored(STEVE), 1e-9);
        }
    }

    @Test
    void aServerNoticesAnotherWithItsId() throws Exception {
        Server server = server("same-id");
        assertTrue(server.database.beat("here", "a", true));
        assertTrue(server.database.beat("here", "a", false));
        assertFalse(server.database.sharedWithOthers("here", 7));
        assertTrue(server.database.beat("here", "b", true), "a restart looks like this");
        assertFalse(server.database.beat("here", "a", false));
        assertFalse(server.database.beat("here", "b", false));
        assertTrue(server.database.serverSeenWithin("here", 60));
        assertFalse(server.database.serverSeenWithin("there", 60));
        assertTrue(server.database.sharedWithOthers("there", 7));
        server.database.prunePaymentRecords();
        assertTrue(server.database.sharedWithOthers("there", 7));
    }

    // the first beat of a start got no answer; the row is still the last run's
    @Test
    void aLateFirstBeatIsNotAnotherServer() throws Exception {
        Server server = server("late-beat");
        check(server);
        server.database.beat("here", "last run", true);
        server.down = true;
        server.service.beat();
        server.threads.settle();
        server.down = false;
        server.service.beat();
        server.threads.settle();
        server.service.beat();
        server.threads.settle();
        assertTrue(judgesByItself(server));

        server.database.beat("here", "a copy", false);
        server.service.beat();
        server.threads.settle();
        assertFalse(judgesByItself(server), "two servers with one id");
    }

    private boolean judgesByItself(Server server) throws Exception {
        server.database.openPayment(new Payment(UUID.randomUUID(), "here", STEVE, STEVE, "Steve", Payment.Kind.DEPOSIT,
                Payment.State.OPEN, 300.0, PURSE, "TestCoins", 1L));
        check(server);
        return server.database.openPayments().isEmpty();
    }

    @Test
    void anUpgradeThatCostsOnlyItemsIsDroppedWhenItWasNeverSaved() throws Exception {
        Server server = server("only-items");
        server.database.beat("there", "run", true);
        server.database.openPayment(new Payment(UUID.randomUUID(), "here", STEVE, STEVE, "Steve", Payment.Kind.UPGRADE,
                Payment.State.OPEN, 0.0, PURSE, "TestCoins", 1L).withLevels(1, 2));
        assertEquals(0, check(server));
        assertEquals(List.of(), server.database.openPayments());
    }

    @Test
    void staffLeaveARunningServersPaymentsAlone() throws Exception {
        Server server = server("alive");
        check(server);
        Payment running = new Payment(UUID.randomUUID(), "there", STEVE, STEVE, "Steve", Payment.Kind.DEPOSIT,
                Payment.State.REFUND, 300.0, PURSE, "TestCoins", 1L);
        server.database.openPayment(running);
        server.database.beat("there", "run", true);
        for (boolean intoBank : List.of(true, false)) {
            assertEquals("admin.payments.other-server", server.threads.run(server.service.finishPayment(running, intoBank, "Admin")).key());
        }
        server.database.markPayment(running.id(), Payment.State.HELD);
        assertTrue(server.threads.run(server.service.finishPayment(running.withState(Payment.State.HELD), true, "Admin")).success());
        assertEquals(BANK + 300.0, server.stored(STEVE), 1e-9);
    }

    // staff decided on another server while this one could not reach the database
    @Test
    void aServerThatComesBackKeepsToStaffsDecision() throws Exception {
        for (Action action : List.of(Action.DEPOSIT, Action.UPGRADE)) {
            purse = PURSE;
            Server server = server("back-" + action);
            check(server);
            server.connections = 0;
            server.downAfter = 1;
            assertEquals("payment.pending", ((OperationResult) server.threads.run(server.start(action))).key());
            Server other = new Server(folder.resolve("back-" + action));
            other.threads.run(other.service.checkUnfinishedPayments("there", 0L, Runnable::run));
            Payment left = other.database.openPayments().getFirst();
            assertTrue(other.threads.run(other.service.finishPayment(left, true, "Admin")).success());
            server.downAfter = Integer.MAX_VALUE;
            server.service.retryPayments();
            server.threads.settle();
            BankAccount account = other.database.getAccount(STEVE).orElseThrow();
            assertEquals(BANK + 300.0, account.balance(), 1e-9);
            assertEquals(1, account.level());
            assertEquals(PURSE - 300.0, purse, 1e-9);
            assertEquals(List.of(), other.database.openPayments());
        }
    }

    @Test
    void anEmptyPurseProvesNothing() {
        Payment all = new Payment(UUID.randomUUID(), "here", STEVE, STEVE, "Steve", Payment.Kind.DEPOSIT, Payment.State.OPEN,
                PURSE, PURSE, "TestCoins", 1L);
        assertEquals(Payment.Verdict.UNCLEAR, all.judge(0.0, "TestCoins"));
        assertEquals(Payment.Verdict.NOTHING_MISSING, all.judge(PURSE, "TestCoins"));
    }

    @Test
    void aPurseEmptiedMeanwhileIsNotCharged() throws Exception {
        Server server = server("poor");
        CompletableFuture<?> deposit = server.start(Action.DEPOSIT);
        purse = 100.0;
        assertEquals("deposit.not-enough-money", ((OperationResult) server.threads.run(deposit)).key());
        server.threads.settle();
        assertEquals(100.0, purse, 1e-9);
        assertEquals(BANK, server.stored(STEVE), 1e-9);
        assertEquals(List.of(), server.database.openPayments());
    }

    // the player is gone when the items of a saved upgrade are to be taken, and the undo gets no answer either
    @Test
    void anUpgradeIsUndoneOnceWhateverTheDatabaseAnswers() throws Exception {
        for (int lost = 0; lost <= 5; lost++) {
            purse = PURSE;
            Server server = server("undo-" + lost);
            itemsAreGoneAfterTheSave(server);
            server.loseCommit = lost;
            CompletableFuture<?> upgrade = server.start(Action.UPGRADE);
            server.threads.run(upgrade);
            for (int i = 0; i < 3; i++) {
                server.threads.settle();
                server.down = false;
                server.service.retryPayments();
            }
            server.threads.settle();
            assertEquals(1, server.database.getAccount(STEVE).orElseThrow().level(), "lost " + lost);
            assertEquals(PURSE, purse, 1e-9, "lost " + lost);
            assertEquals(List.of(), server.database.openPayments(), "lost " + lost);
        }
    }

    @Test
    void aRefusedRefundWaitsForStaff() throws Exception {
        Server server = server("owed");
        try (Connection connection = server.database.dataSource().getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TRIGGER no_deposit BEFORE INSERT ON bank_transactions WHEN NEW.type = 'DEPOSIT'"
                    + " BEGIN SELECT RAISE(ABORT, 'blocked'); END");
        }
        assertEquals("deposit.refunded", server.threads.run(server.service.deposit(steve, 300.0)).key());
        assertEquals(PURSE, purse, 1e-9);
        server.threads.settle();
        assertEquals(List.of(), server.database.openPayments());

        purseRefuses = true;
        assertEquals("deposit.needs-staff", server.threads.run(server.service.deposit(steve, 300.0)).key());
        server.threads.settle();
        assertEquals(Payment.State.OWED, server.database.openPayments().getFirst().state());
    }

    @Test
    void flagsSurviveARestartUntilStaffClearThem() throws Exception {
        Server server = server("flags");
        server.threads.run(server.service.keepFlags());
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of());
        server.service.getAbuseMonitor().recordTransaction(STEVE, "Steve", "deposited", 2e9, 0.0, 2e9);
        server.threads.settle();

        Server next = new Server(folder.resolve("flags"));
        assertFalse(next.service.getAbuseMonitor().hasFlags());
        next.threads.run(next.service.keepFlags());
        assertEquals("Steve", next.service.getAbuseMonitor().getFlags().iterator().next().username());
        next.service.getAbuseMonitor().clearFlags();
        next.threads.settle();
        assertEquals(List.of(), next.database.flags());
    }
}
