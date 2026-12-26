package com.mystipixel.royalbank.service;

import com.mystipixel.royalbank.data.BankAccount;
import com.mystipixel.royalbank.data.BankDatabase;
import com.mystipixel.royalbank.data.Payment;
import com.mystipixel.royalbank.data.WaitingBalance;
import com.mystipixel.royalbank.hooks.SkyblockBank;
import com.mystipixel.royalbank.message.MessageManager;
import com.mystipixel.royalbank.message.TestMessages;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.testing.PretendSkyblock;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// RoyalBank next to a pretend RoyalSkyblock and its bank. A server can be dropped at any moment, as in a crash, and
// started again on the same databases.
abstract class BalanceMoverScenarios {

    static final double EPS = 1e-6;

    @TempDir
    Path folder;

    final UUID player = UUID.randomUUID();
    final PretendSkyblock skyblock = new PretendSkyblock();
    final PretendBank bank = new PretendBank();
    final List<String> said = new CopyOnWriteArrayList<>();
    private final List<Server> servers = new ArrayList<>();
    private final List<Skyblock.Events> listeners = new CopyOnWriteArrayList<>();
    private MockedStatic<Bukkit> bukkit;
    private Player online;

    abstract void configureStorage(YamlConfiguration config) throws Exception;

    abstract Connection rawConnection() throws SQLException;

    void dropStorage() throws Exception {
    }

    /** RoyalSkyblock's bank: one credit per account and reference, as its bank_references table sees to. */
    static final class PretendBank implements SkyblockBank {
        final Map<String, Double> accounts = new HashMap<>();
        final Map<String, Double> references = new HashMap<>();
        double room = Double.MAX_VALUE;
        boolean canTake = true;
        boolean silent;       // credits, but the answer gets lost
        boolean away;         // neither
        int asked;

        @Override
        public boolean canTake() {
            return canTake;
        }

        @Override
        public synchronized CompletableFuture<Double> pay(UUID player, UUID profile, double amount, String reference) {
            asked++;
            if (away) {
                return CompletableFuture.completedFuture(-1.0);
            }
            String account = profile + ":" + player;
            Double before = references.get(account + reference);
            if (before == null) {
                before = Math.floor(Math.min(amount, Math.max(0.0, room - accounts.getOrDefault(account, 0.0))) * 100 + 1e-6) / 100;
                if (before > 0) {
                    references.put(account + reference, before);
                    accounts.merge(account, before, Double::sum);
                }
            }
            return CompletableFuture.completedFuture(silent ? -1.0 : before);
        }

        double on(UUID player, UUID profile) {
            return accounts.getOrDefault(profile + ":" + player, 0.0);
        }

        double total() {
            return accounts.values().stream().mapToDouble(Double::doubleValue).sum();
        }
    }

    final class Server {
        final BankDatabase database;
        final TestThreads threads;
        final BalanceMover mover;
        final BankService service;

        Server(String name, Skyblock around) throws Exception {
            Path dir = Files.createDirectories(folder.resolve("plugins-" + name).resolve("RoyalBank"));
            MessageManager messages = TestMessages.bundled(dir);
            YamlConfiguration config = TestMessages.bundledConfig();
            configureStorage(config);
            JavaPlugin plugin = mock(JavaPlugin.class);
            when(plugin.getConfig()).thenReturn(config);
            when(plugin.getDataFolder()).thenReturn(folder.toFile());
            Logger logger = Logger.getLogger("BalanceMover-" + name);
            when(plugin.getLogger()).thenReturn(logger);
            database = new BankDatabase(plugin);
            assertTrue(database.connect());
            threads = new TestThreads(name);
            var levels = mock(com.mystipixel.royalbank.config.LevelManager.class);
            when(levels.getStartingLevel()).thenReturn(1);
            service = new BankService(plugin, database, levels, mock(com.mystipixel.royalbank.hooks.VaultHook.class),
                    messages, threads.db);
            mover = new BalanceMover(database, bank, threads.db, messages, logger, name, amount -> "$" + amount,
                    ProfileScope.builder(dir.toFile(), logger).skyblock(around));
            mover.start();
            settle();
            servers.add(this);
        }

        void settle() {
            for (int i = 0; i < 12; i++) {
                skyblock.settle();
                threads.settle();
            }
        }

        <T> T run(CompletableFuture<T> action) {
            for (int i = 0; i < 2_000 && !action.isDone(); i++) {
                skyblock.settle();
                threads.settle();
            }
            assertTrue(action.isDone());
            return action.join();
        }

        // what the main thread still had to do never happens
        void crash() {
            mover.stop();
            threads.db.shutdown(java.time.Duration.ofSeconds(10));
            database.close();
            servers.remove(this);
        }

        void stop() {
            mover.stop();
            threads.shutdown();
            database.close();
            servers.remove(this);
        }

        double old() {
            return database.getAccount(player).map(BankAccount::balance).orElse(0.0);
        }

        List<WaitingBalance> waiting() {
            return run(mover.waitingBalances());
        }

        double waitingSum() {
            return waiting().stream().mapToDouble(WaitingBalance::amount).sum();
        }
    }

    @BeforeEach
    void players() {
        online = mock(Player.class);
        when(online.getUniqueId()).thenReturn(player);
        doAnswer(call -> said.add(call.getArgument(0))).when(online).sendMessage(anyString());
        bukkit = Mockito.mockStatic(Bukkit.class);
        bukkit.when(() -> Bukkit.getPlayer(any(UUID.class))).thenAnswer(call ->
                player.equals(call.getArgument(0)) && skyblock.online().contains(player) ? online : null);
    }

    @AfterEach
    void cleanUp() throws Exception {
        for (Server server : List.copyOf(servers)) {
            server.stop();
        }
        bukkit.close();
        dropStorage();
    }

    // an account from before RoyalSkyblock, and the first minutes after the update are over
    void balance(double amount) throws Exception {
        balance(player, amount);
    }

    void balance(UUID owner, double amount) throws Exception {
        YamlConfiguration config = TestMessages.bundledConfig();
        configureStorage(config);
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(folder.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getLogger("setup"));
        BankDatabase database = new BankDatabase(plugin);
        assertTrue(database.connect());
        database.getOrCreateAccount(new BankDatabase.NewAccount(owner, "Steve", 1, false));
        database.saveAccount(new BankAccount(owner, "Steve", amount, 1, 0L, true));
        database.close();
    }

    Server server(String name) throws Exception {
        return server(name, forOneServer());
    }

    // PretendSkyblock tells one listener; here every running server hears it, like players seen by both at once
    private Skyblock forOneServer() {
        Skyblock.Events everybody = (Skyblock.Events) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Skyblock.Events.class}, (self, method, args) -> {
                    for (Skyblock.Events listener : List.copyOf(listeners)) {
                        method.invoke(listener, args);
                    }
                    return null;
                });
        skyblock.listen(everybody);
        Skyblock.Events[] own = new Skyblock.Events[1];
        return (Skyblock) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Skyblock.class},
                (self, method, args) -> {
                    if (method.getName().equals("listen")) {
                        own[0] = (Skyblock.Events) args[0];
                        listeners.add(own[0]);
                        return null;
                    }
                    if (method.getName().equals("stopListening")) {
                        listeners.remove(own[0]);
                        return null;
                    }
                    return method.invoke(skyblock, args);
                });
    }

    Server server(String name, Skyblock around) throws Exception {
        Server server = new Server(name, around);
        raw("UPDATE royalbank_profile_state SET changed_at = changed_at - 600000 WHERE name = 'created'");
        return server;
    }

    void raw(String sql) throws SQLException {
        try (Connection connection = rawConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    boolean told(String part) {
        return said.stream().anyMatch(line -> line.contains(part));
    }

    @Test
    void anOldBalanceGoesToTheSkyblockBankOnce() throws Exception {
        balance(1234.56);
        UUID solo = skyblock.create(player, "solo");
        Server a = server("a");
        assertFalse(a.mover.bankIsOpen());
        skyblock.join(player, solo);
        a.settle();
        assertEquals(1234.56, bank.on(player, solo), EPS);
        assertEquals(0.0, a.old(), EPS);
        assertEquals(List.of(), a.waiting());
        assertTrue(told("1234.56"));
        assertEquals("TO_SKYBLOCK", a.database.getRecentTransactions(player, 1).getFirst().type());

        skyblock.quit(player);
        skyblock.join(player, solo);
        a.mover.retry();
        a.settle();
        assertEquals(1, bank.asked);
        a.stop();
        Server again = server("a");
        skyblock.quit(player);
        skyblock.join(player, solo);
        again.settle();
        assertEquals(1234.56, bank.total(), EPS);
    }

    @Test
    void itWaitsForTheRightProfile() throws Exception {
        balance(500.0);
        UUID ironman = skyblock.create(player, "ironman");
        UUID solo = skyblock.create(player, "solo");
        UUID newer = skyblock.create(player, "solo");
        Server a = server("a");
        skyblock.join(player, ironman);
        a.settle();
        assertEquals(0.0, bank.total(), EPS);
        assertEquals(500.0, a.waitingSum(), EPS);
        assertTrue(told("waits for your profile"));
        skyblock.switchTo(player, newer);
        a.settle();
        assertEquals(0.0, bank.total(), EPS);
        skyblock.switchTo(player, solo);
        a.settle();
        assertEquals(500.0, bank.on(player, solo), EPS);
    }

    @Test
    void ironmanAndOtherPeoplesCoopsNeverGetIt() throws Exception {
        balance(500.0);
        UUID ironman = skyblock.create(player, "ironman");
        UUID coop = skyblock.create(UUID.randomUUID(), "coop");
        Server a = server("a");
        skyblock.addMember(coop, player);
        skyblock.join(player, ironman);
        a.settle();
        assertEquals(500.0, a.old(), EPS);
        assertTrue(told("can't go to an Ironman profile"));
        assertEquals(ProfileScope.Outcome.NO_PROFILE_FOR_IT, a.run(a.mover.move(player)));
        skyblock.switchTo(player, coop);
        a.settle();
        assertEquals(500.0, a.old(), EPS);
        UUID solo = skyblock.create(player, "solo");
        skyblock.switchTo(player, solo);
        a.settle();
        assertEquals(500.0, bank.on(player, solo), EPS);
        assertEquals(0.0, a.old(), EPS);
    }

    @Test
    void whatDoesNotFitFollowsWhenThereIsRoom() throws Exception {
        balance(1000.0);
        bank.room = 300.0;
        UUID solo = skyblock.create(player, "solo");
        Server a = server("a");
        skyblock.join(player, solo);
        a.settle();
        assertEquals(300.0, bank.total(), EPS);
        assertEquals(700.0, a.waitingSum(), EPS);
        assertTrue(told("does not fit"));
        said.clear();
        a.mover.retry();
        a.settle();
        assertEquals(List.of(), said, "a full bank is not mentioned every minute");
        bank.room = 450.0;
        a.mover.retry();
        a.settle();
        assertEquals(450.0, bank.total(), EPS);
        bank.room = Double.MAX_VALUE;
        a.mover.retry();
        a.settle();
        assertEquals(1000.0, bank.total(), EPS);
        assertEquals(List.of(), a.waiting());
    }

    @Test
    void aLostAnswerIsAskedForAgainAndNotPaidAgain() throws Exception {
        balance(1000.0);
        bank.silent = true;
        UUID solo = skyblock.create(player, "solo");
        Server a = server("a");
        skyblock.join(player, solo);
        a.settle();
        assertEquals(1000.0, a.waitingSum(), EPS);
        assertTrue(a.waiting().getFirst().asked());
        a.crash();
        Server again = server("a");
        skyblock.quit(player);
        skyblock.join(player, solo);
        again.settle();
        assertTrue(again.waiting().getFirst().asked());
        bank.silent = false;
        again.mover.retry();
        again.settle();
        assertEquals(1000.0, bank.total(), EPS);
        assertEquals(List.of(), again.waiting());
    }

    @Test
    void whileItMayBePaidItStaysWithItsProfile() throws Exception {
        balance(1000.0);
        bank.silent = true;
        UUID solo = skyblock.create(player, "solo");
        UUID second = skyblock.create(player, "solo");
        Server a = server("a");
        skyblock.join(player, solo);
        a.settle();
        skyblock.switchTo(player, second);
        skyblock.delete(solo);
        a.settle();
        assertEquals(solo, a.waiting().getFirst().profile());
        bank.silent = false;
        a.mover.retry();
        a.settle();
        assertEquals(1000.0, bank.total(), EPS);
        assertEquals(List.of(), a.waiting());
    }

    @Test
    void whatStillWaitsSurvivesTheDeletionOfItsProfile() throws Exception {
        balance(1000.0);
        bank.room = 400.0;
        UUID solo = skyblock.create(player, "solo");
        UUID second = skyblock.create(player, "solo");
        Server a = server("a");
        skyblock.join(player, solo);
        a.settle();
        skyblock.switchTo(player, second);
        skyblock.delete(solo);
        bank.room = Double.MAX_VALUE;
        a.settle();
        a.mover.retry();
        a.settle();
        assertEquals(400.0, bank.on(player, solo), EPS);
        assertEquals(600.0, bank.on(player, second), EPS);
        assertEquals(List.of(), a.waiting());
        assertEquals(0.0, a.old(), EPS);
    }

    @Test
    void moneyNeverFollowsThePlayerOntoSomebodyElsesCoop() throws Exception {
        balance(1000.0);
        bank.room = 400.0;
        UUID solo = skyblock.create(player, "solo");
        UUID theirs = skyblock.create(UUID.randomUUID(), "coop");
        UUID second = skyblock.create(player, "solo");
        Server a = server("a");
        skyblock.addMember(theirs, player);
        skyblock.join(player, solo);
        a.settle();
        bank.room = Double.MAX_VALUE;
        // paid out from the first one while on the coop
        skyblock.switchTo(player, theirs);
        skyblock.payOut(player, solo);
        a.settle();
        a.mover.retry();
        a.settle();
        assertEquals(0.0, bank.on(player, theirs), EPS);
        // a target that is on file but belongs to somebody else by now
        raw("UPDATE bank_waiting SET profile = '" + theirs + "'");
        a.mover.retry();
        a.settle();
        assertEquals(0.0, bank.on(player, theirs), EPS);
        assertEquals(600.0, a.waitingSum(), EPS);
        skyblock.switchTo(player, solo);
        skyblock.switchTo(player, second);
        a.settle();
        skyblock.switchTo(player, solo);
        a.settle();
        assertEquals(1000.0, bank.on(player, solo) + bank.on(player, second), EPS);
    }

    @Test
    void anotherServerTakesOverWithoutPayingTwice() throws Exception {
        balance(1000.0);
        bank.silent = true;
        UUID solo = skyblock.create(player, "solo");
        UUID second = skyblock.create(player, "solo");
        Server a = server("a");
        skyblock.join(player, solo);
        a.settle();
        a.crash();
        skyblock.quit(player);
        bank.silent = false;
        Server b = server("b");
        skyblock.join(player, second);
        b.settle();
        WaitingBalance row = b.waiting().getFirst();
        assertTrue(row.asked());
        assertEquals(BalanceMover.Decision.DONE, b.run(b.mover.again(row, "Staff")));
        b.settle();
        assertEquals(1000.0, bank.total(), EPS);
        assertEquals(List.of(), b.waiting());
    }

    @Test
    void anotherServersNoDoesNotFreeWhatTheFirstOneAskedFor() throws Exception {
        balance(1000.0);
        bank.away = true;
        UUID solo = skyblock.create(player, "solo");
        Server a = server("a");
        skyblock.join(player, solo);
        a.settle();
        a.crash();
        skyblock.quit(player);
        bank.away = false;
        bank.room = 0.0;
        Server b = server("b");
        skyblock.join(player, solo);
        b.settle();
        WaitingBalance row = b.waiting().getFirst();
        assertTrue(row.asked());
        assertEquals("a", row.server());
        bank.room = Double.MAX_VALUE;
        b.mover.retry();
        b.settle();
        assertEquals(1000.0, bank.total(), EPS);
        assertEquals(List.of(), b.waiting());
    }

    @Test
    void anUndoneUpgradeTakesItsLevelBack() throws Exception {
        balance(0.0);
        raw("UPDATE player_banks SET level = 2");
        UUID solo = skyblock.create(player, "solo");
        Server a = server("a");
        Payment upgrade = payment("a", Payment.State.ITEMS_HELD).withLevels(1, 2);
        a.database.openPayment(upgrade);
        skyblock.join(player, solo);
        a.settle();
        assertEquals(BalanceMover.Decision.DONE, a.run(a.mover.decide(upgrade, true, "Staff")));
        a.settle();
        assertEquals(250.0, bank.total(), EPS);
        assertEquals(1, a.database.getAccount(player).orElseThrow().level());
    }

    // the plugin was not there to see the profile go
    @Test
    void aProfileDeletedBehindItsBackIsReplaced() throws Exception {
        balance(1000.0);
        bank.away = true;
        UUID ironman = skyblock.create(player, "ironman");
        UUID solo = skyblock.create(player, "solo");
        Server a = server("a");
        skyblock.join(player, ironman);
        a.settle();
        assertEquals(solo, a.waiting().getFirst().profile());
        raw("UPDATE bank_waiting SET profile = '" + UUID.randomUUID() + "'");
        bank.away = false;
        skyblock.switchTo(player, solo);
        a.settle();
        assertEquals(1000.0, bank.on(player, solo), EPS);
    }

    @Test
    void aCrashAtAnyMomentLosesAndDoublesNothing() throws Exception {
        Random random = new Random(7);
        UUID solo = skyblock.create(player, "solo");
        UUID ironman = skyblock.create(player, "ironman");
        double paidIn = 0;
        for (int round = 0; round < 60; round++) {
            double amount = Math.round(random.nextDouble() * 100_000) / 100.0 + 1;
            balance(amount);
            paidIn += amount;
            bank.room = random.nextInt(3) == 0 ? bank.on(player, solo) + amount / 3 : Double.MAX_VALUE;
            bank.silent = random.nextInt(4) == 0;
            Server a = server("a");
            if (skyblock.online().contains(player)) {
                skyblock.quit(player);
            }
            skyblock.join(player, random.nextInt(4) == 0 ? ironman : solo);
            for (int step = random.nextInt(24); step > 0; step--) {
                skyblock.settle();
                a.threads.db.submit("step", () -> null).join();
                a.threads.main.drain();
                assertTrue(bank.total() <= paidIn + EPS);
            }
            a.crash();

            bank.room = Double.MAX_VALUE;
            bank.silent = false;
            Server again = server("a");
            skyblock.quit(player);
            skyblock.join(player, solo);
            again.settle();
            again.mover.retry();
            again.settle();
            assertEquals(paidIn, bank.total(), 1e-3, "round " + round);
            assertEquals(List.of(), again.waiting(), "round " + round);
            assertEquals(0.0, again.old(), EPS);
            again.stop();
            // as if somebody else came next
            raw("DELETE FROM royalbank_profile_players");
        }
        assertEquals(0.0, bank.on(player, ironman), EPS);
    }

    @Test
    void twoServersPayItOnce() throws Exception {
        for (int round = 0; round < 10; round++) {
            UUID solo = skyblock.create(player, "solo");
            if (round == 0) {
                balance(1000.0);
            }
            Server a = server("a");
            Server b = server("b");
            // both see the player at once
            skyblock.join(player, solo);
            a.mover.retry();
            CompletableFuture<Void> other = CompletableFuture.runAsync(b.threads::settle);
            a.threads.settle();
            other.join();
            a.settle();
            b.settle();
            a.mover.retry();
            b.mover.retry();
            a.settle();
            b.settle();
            assertEquals(1000.0, bank.total(), EPS);
            a.stop();
            b.stop();
            skyblock.quit(player);
        }
    }

    @Test
    void aServerWithoutRoyalSkyblockOnTheDatabaseLeavesItToStaff() throws Exception {
        balance(1000.0);
        Server survival = server("survival", new PretendSkyblock(Skyblock.State.ABSENT));
        assertTrue(survival.mover.bankIsOpen());
        UUID solo = skyblock.create(player, "solo");
        Server a = server("a");
        skyblock.join(player, solo);
        a.settle();
        assertEquals(1000.0, a.old(), EPS);
        assertEquals(0.0, bank.total(), EPS);
        assertEquals(1, a.run(a.mover.oldBalances(10, 0)).size());
        assertEquals(new BalanceMover.MovedAll(1, 0), a.run(a.mover.moveAll()));
        a.settle();
        assertEquals(1000.0, bank.on(player, solo), EPS);
    }

    @Test
    void anOlderRoyalBankThatIsStillOpenHoldsItUp() throws Exception {
        balance(1000.0);
        UUID solo = skyblock.create(player, "solo");
        Server a = server("a");
        a.database.beat("older", "run", true);
        skyblock.join(player, solo);
        a.settle();
        assertEquals(1000.0, a.old(), EPS);
        assertEquals(0.0, bank.total(), EPS);
        assertEquals(ProfileScope.Outcome.MOVED, a.run(a.mover.move(player)));
        skyblock.quit(player);
        skyblock.join(player, solo);
        a.settle();
        assertEquals(1000.0, bank.total(), EPS);
    }

    @Test
    void nothingLeavesForARoyalSkyblockThatCannotTakeIt() throws Exception {
        balance(1000.0);
        bank.canTake = false;
        UUID solo = skyblock.create(player, "solo");
        Server a = server("a");
        assertTrue(a.mover.skyblockTooOld());
        skyblock.join(player, solo);
        a.settle();
        assertEquals(1000.0, a.old(), EPS);
        assertEquals(List.of(), a.waiting());
        assertEquals(ProfileScope.Outcome.NOT_NOW, a.run(a.mover.move(player)));
    }

    @Test
    void withoutRoyalSkyblockTheBankIsOpenAndUntouched() throws Exception {
        balance(1000.0);
        PretendSkyblock none = new PretendSkyblock(Skyblock.State.ABSENT);
        Server a = server("a", none);
        assertTrue(a.mover.bankIsOpen());
        none.joinWithoutProfile(player);
        a.mover.stillOpen();
        a.mover.retry();
        a.settle();
        assertEquals(1000.0, a.old(), EPS);
        assertEquals(List.of(), a.waiting());
        assertFalse(new File(folder.toFile(), "plugins-a/RoyalBank/royalskyblock-seen.yml").exists());
        a.stop();
        assertTrue(server("a", none).mover.bankIsOpen());
    }

    @Test
    void aStartWithoutRoyalSkyblockStaysClosedUntilStaffConfirm() throws Exception {
        balance(1000.0);
        bank.room = 400.0;
        UUID solo = skyblock.create(player, "solo");
        Server a = server("a");
        assertFalse(a.mover.confirmRemoval("Staff"));
        skyblock.join(player, solo);
        a.settle();
        a.stop();

        Server without = server("a", new PretendSkyblock(Skyblock.State.ABSENT));
        assertFalse(without.mover.bankIsOpen());
        assertTrue(without.mover.confirmRemoval("Staff"));
        assertFalse(without.mover.bankIsOpen());
        without.stop();
        Server open = server("a", new PretendSkyblock(Skyblock.State.ABSENT));
        assertTrue(open.mover.bankIsOpen());

        WaitingBalance rest = open.waiting().getFirst();
        assertEquals(BalanceMover.Decision.DONE, open.run(open.mover.giveBack(rest, "Staff", open.service)));
        assertEquals(BalanceMover.Decision.CHANGED, open.run(open.mover.giveBack(rest, "Staff", open.service)));
        assertEquals(600.0, open.old(), EPS);
        assertEquals(400.0, bank.total(), EPS);
    }

    @Test
    void anUnfinishedPaymentGoesToTheSkyblockBankWhenStaffSaySo() throws Exception {
        UUID solo = skyblock.create(player, "solo");
        Server a = server("a");
        Payment lost = payment("a", Payment.State.HELD);
        Payment running = payment("other", Payment.State.OPEN);
        a.database.openPayment(lost);
        a.database.openPayment(running);
        a.database.beat("other", "run", true);
        skyblock.join(player, solo);
        a.settle();
        assertEquals(BalanceMover.Decision.RUNNING_ELSEWHERE, a.run(a.mover.decide(running, true, "Staff")));
        assertEquals(BalanceMover.Decision.DONE, a.run(a.mover.decide(lost, true, "Staff")));
        assertEquals(BalanceMover.Decision.CHANGED, a.run(a.mover.decide(lost, true, "Staff")));
        a.settle();
        assertEquals(250.0, bank.on(player, solo), EPS);
    }

    private Payment payment(String server, Payment.State state) {
        return new Payment(UUID.randomUUID(), server, player, player, "Steve", Payment.Kind.DEPOSIT, state, 250.0, 900.0,
                "Economy", Instant.now().getEpochSecond());
    }

    @Test
    void sharedAccountsAreNobodysOldBalance() throws Exception {
        UUID coop = UUID.randomUUID();
        balance(coop, 9000.0);
        balance(10.0);
        raw("INSERT INTO coop_contributions (account_id, member_uuid, member_name, amount, seq) VALUES ('" + coop + "', '"
                + player + "', 'Steve', 9000, 1)");
        Server a = server("a");
        assertEquals(1, a.run(a.mover.totals()).old().count());
    }

    @Test
    void fractionsRoyalSkyblockDoesNotKeepStayBehind() throws Exception {
        balance(10.239);
        UUID solo = skyblock.create(player, "solo");
        Server a = server("a");
        skyblock.join(player, solo);
        a.settle();
        assertEquals(10.23, bank.total(), EPS);
        assertEquals(0.009, a.old(), EPS);
        assertEquals(List.of(), a.waiting());
        assertEquals(0, a.run(a.mover.totals()).old().count());
    }
}
