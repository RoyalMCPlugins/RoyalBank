package com.mystipixel.royalbank.service;

import com.mystipixel.royalbank.api.event.BankInterestEvent;
import com.mystipixel.royalbank.api.event.BankTransactionEvent;
import com.mystipixel.royalbank.config.BankLevel;
import com.mystipixel.royalbank.config.InterestTranche;
import com.mystipixel.royalbank.config.LevelManager;
import com.mystipixel.royalbank.data.BankAccount;
import com.mystipixel.royalbank.data.BankDatabase;
import com.mystipixel.royalbank.hooks.VaultHook;
import com.mystipixel.royalbank.message.TestMessages;
import com.mystipixel.royalbank.util.Text;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BankFeaturesTest {

    private static final BankLevel LEVEL = new BankLevel(1, "Starter Account", 1_000_000.0, 2.0, 1_000_000.0,
            0.0, List.of(), List.of(new InterestTranche(0.0, 1_000_000.0, 2.0)));

    @TempDir
    Path dataFolder;

    private final List<Event> events = new ArrayList<>();
    private Consumer<Event> onEvent = event -> { };
    private MockedStatic<Bukkit> bukkit;
    private YamlConfiguration config;
    private BankDatabase database;
    private Player steve;
    private Player bob;
    private final TestThreads threads = new TestThreads("Bank-Features-Test");
    private BankService service;

    @BeforeEach
    void setUp() {
        bukkit = mockStatic(Bukkit.class);
        PluginManager manager = mock(PluginManager.class);
        doAnswer(i -> {
            events.add(i.getArgument(0));
            onEvent.accept(i.getArgument(0));
            return null;
        }).when(manager).callEvent(any());
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        when(scheduler.runTaskLater(any(), any(Runnable.class), anyLong())).thenAnswer(i -> {
            threads.main.execute(i.getArgument(1));
            return null;
        });
        bukkit.when(Bukkit::getServer).thenReturn(mock(Server.class));
        bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
        bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);

        JavaPlugin plugin = mock(JavaPlugin.class);
        config = TestMessages.bundledConfig();
        config.set("settings.first-deposit-bonus.enabled", false);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(dataFolder.toFile());
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getLogger("BankFeaturesTest"));
        database = new BankDatabase(plugin);
        assertTrue(database.connect());
        LevelManager levels = mock(LevelManager.class);
        when(levels.getLevels()).thenReturn(Map.of(1, LEVEL));
        when(levels.getLevel(1)).thenReturn(Optional.of(LEVEL));
        when(levels.getNextLevel(1)).thenReturn(Optional.empty());
        when(levels.getStartingLevel()).thenReturn(1);
        EconomyResponse ok = new EconomyResponse(0, 0, EconomyResponse.ResponseType.SUCCESS, null);
        Economy economy = mock(Economy.class);
        when(economy.has(any(Player.class), anyDouble())).thenReturn(true);
        when(economy.withdrawPlayer(any(Player.class), anyDouble())).thenReturn(ok);
        when(economy.depositPlayer(any(Player.class), anyDouble())).thenReturn(ok);
        VaultHook vault = mock(VaultHook.class);
        when(vault.getEconomy()).thenReturn(economy);
        service = new BankService(plugin, database, levels, vault, TestMessages.bundled(dataFolder), threads.db);
        steve = player("Steve", true);
        bob = player("Bob", false);
    }

    @AfterEach
    void tearDown() {
        threads.shutdown();
        database.close();
        bukkit.close();
    }

    private Player player(String name, boolean online) {
        Player p = mock(Player.class);
        UUID id = UUID.randomUUID();
        when(p.getUniqueId()).thenReturn(id);
        when(p.getName()).thenReturn(name);
        when(p.isOnline()).thenReturn(online);
        if (online) {
            bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(p);
        }
        return p;
    }

    private void account(Player player, double balance) {
        assertTrue(database.saveAccount(new BankAccount(player.getUniqueId(), player.getName(), balance, 1, 0L, true)));
        if (player.isOnline()) {
            run(service.loadAccount(player));
        }
    }

    private double balance(Player player) {
        return database.getAccount(player.getUniqueId()).orElseThrow().balance();
    }

    private <T> T run(CompletableFuture<T> action) {
        return threads.run(action);
    }

    private List<String> sentTo(Player player) {
        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(player, atLeastOnce()).sendMessage(sent.capture());
        return sent.getAllValues();
    }

    @Test
    void amountWords() {
        assertEquals(500.0, service.amountOf("ALL", 500.0));
        assertEquals(250.0, service.amountOf("half", 500.0));
        assertEquals(125.0, service.amountOf("25%", 500.0));
        assertEquals(500.0, service.amountOf("100%", 500.0));
        assertEquals(5000.0, service.amountOf("5k", 1.0));
        for (String bad : List.of("0%", "101%", "-5%", "%", "most", "1,000")) {
            assertNull(service.amountOf(bad, 500.0), bad);
        }
        config.set("settings.amount-limits.max-transaction", 100.0);
        assertEquals(100.0, service.amountOf("all", 500.0));
    }

    @Test
    void aLossIsRoundedDown() {
        assertEquals(0.29, service.purseRoundedDown(0.29));
        assertEquals(0.3, service.purseRoundedDown(0.1 * 3));
        assertEquals(10.55, service.purseRoundedDown(10.559));
        config.set("settings.amount-limits.decimal-places", 0);
        assertEquals(10.0, service.purseRoundedDown(10.5));
    }

    @Test
    void shortAmountsNeverShowMoreThanThereIs() {
        assertEquals("$999.99", Text.shortMoney(999.999, "$"));
        assertEquals("$1.5k", Text.shortMoney(1_500.0, "$"));
        assertEquals("$1.99m", Text.shortMoney(1_999_999.0, "$"));
        assertEquals("$10b", Text.shortMoney(10_000_000_000.0, "$"));
        assertEquals("$0", Text.shortMoney(0.0, "$"));
    }

    @Test
    void anOfflineRecipientIsToldOnceAtTheNextJoin() throws Exception {
        account(steve, 1000.0);
        account(bob, 0.0);
        for (int i = 0; i < 7; i++) {
            assertTrue(run(service.transfer(steve, bob, 10.0)).success());
        }
        threads.settle();
        when(bob.isOnline()).thenReturn(true);
        service.onPlayerJoin(joinOf(bob));
        threads.settle();
        List<String> sent = sentTo(bob);
        assertTrue(sent.stream().anyMatch(line -> line.contains("$70.00") && line.contains("7 bank transfer")), sent.toString());
        assertEquals(5, sent.stream().filter(line -> line.contains("from") && line.contains("Steve")).count(), sent.toString());
        assertTrue(sent.stream().anyMatch(line -> line.contains("2 more")), sent.toString());
        assertEquals(List.of(), database.takeNotices(bob.getUniqueId()));
    }

    private static org.bukkit.event.player.PlayerJoinEvent joinOf(Player player) {
        org.bukkit.event.player.PlayerJoinEvent event = mock(org.bukkit.event.player.PlayerJoinEvent.class);
        when(event.getPlayer()).thenReturn(player);
        return event;
    }

    @Test
    void aPlayerCanTurnIncomingTransfersOff() {
        account(steve, 100.0);
        account(bob, 0.0);
        assertEquals("transfer.declining", run(service.toggleTransfers(bob)).key());
        assertEquals("transfer.recipient-declines", run(service.transfer(steve, bob, 10.0)).key());
        assertEquals(100.0, balance(steve));
        assertEquals("transfer.accepting", run(service.toggleTransfers(bob)).key());
        assertTrue(run(service.transfer(steve, bob, 10.0)).success());
        assertEquals(10.0, balance(bob));
    }

    @Test
    void theRichestListLeavesOutSharedAccounts() throws Exception {
        account(steve, 100.0);
        account(bob, 300.0);
        account(player("Poor", false), 0.0);
        UUID coop = UUID.randomUUID();
        assertNull(run(service.accountDepositAsync(steve, coop, "Coop", 5_000.0)));
        assertEquals(List.of("Bob", "Steve"), database.richest(10).stream().map(Leaderboard.Entry::username).toList());
        // emptied of tracked money, it is still recognised by its history
        assertNull(run(service.accountWithdrawAsync(steve, coop, "Coop", 5_000.0)));
        assertTrue(run(service.addBalance(namedAccount(coop), 900.0, "Admin")).success());
        assertEquals(List.of("Bob"), database.richest(1).stream().map(Leaderboard.Entry::username).toList());
    }

    private static org.bukkit.OfflinePlayer namedAccount(UUID id) {
        org.bukkit.OfflinePlayer account = mock(org.bukkit.OfflinePlayer.class);
        when(account.getUniqueId()).thenReturn(id);
        when(account.getName()).thenReturn("Coop");
        return account;
    }

    @Test
    void theHighestPermissionMultiplierCounts() {
        account(steve, 10_000.0);
        config.set("interest.permission-multipliers.vip", 1.25);
        config.set("interest.permission-multipliers.mvp", 1.5);
        config.set("interest.permission-multipliers.top", 9.0);
        when(steve.hasPermission("royalbank.interest.vip")).thenReturn(true);
        when(steve.hasPermission("royalbank.interest.mvp")).thenReturn(true);
        assertEquals(300.0, service.nextInterest(steve, service.getAccount(steve), LEVEL), 1e-9);
        assertTrue(run(service.claimInterest(steve, true)).success());
        assertEquals(10_300.0, balance(steve));
    }

    @Test
    void interestEventCanStopOrScaleAClaim() {
        account(steve, 10_000.0);
        onEvent = event -> ((BankInterestEvent) event).setCancelled(true);
        assertEquals("interest.blocked", run(service.claimInterest(steve, true)).key());
        assertEquals(10_000.0, balance(steve));
        assertEquals(200.0, ((BankInterestEvent) events.getFirst()).getExpectedAmount());

        events.clear();
        onEvent = event -> {
            if (event instanceof BankInterestEvent interest) {
                interest.setMultiplier(0.5);
            }
        };
        assertTrue(run(service.claimInterest(steve, true)).success(), "the cancelled claim is still available");
        assertEquals(10_100.0, balance(steve));
        BankTransactionEvent paid = (BankTransactionEvent) events.getLast();
        assertEquals(BankTransactionEvent.Kind.INTEREST, paid.getKind());
        assertEquals(100.0, paid.getAmount());

        events.clear();
        assertEquals("interest.cooldown", run(service.claimInterest(steve, true)).key());
        assertTrue(events.isEmpty(), "no event for a claim that is cooling down");
    }

    @Test
    void transferFiresOneEventForEachSide() {
        account(steve, 100.0);
        account(bob, 5.0);
        assertTrue(run(service.transfer(steve, bob, 10.0)).success());
        assertEquals(List.of("TRANSFER_SENT 100.0 90.0", "TRANSFER_RECEIVED 5.0 15.0"), events.stream()
                .map(BankTransactionEvent.class::cast)
                .map(e -> e.getKind() + " " + e.getBalanceBefore() + " " + e.getBalanceAfter()).toList());
    }

    @Test
    void autoPayClaimsOnlyWhereThereIsSomethingToClaim() {
        Player empty = player("Empty", true);
        Player full = player("Full", true);
        account(steve, 10_000.0);
        account(empty, 0.0);
        account(full, 1_000_000.0);
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(steve, empty, full));
        service.payDueInterest();
        threads.settle();
        assertEquals(10_200.0, balance(steve));
        assertEquals(1, events.stream().filter(BankInterestEvent.class::isInstance).count());
        assertEquals(1, sentTo(steve).size());
        verify(empty, never()).sendMessage(anyString());

        service.payDueInterest();
        threads.settle();
        assertEquals(10_200.0, balance(steve), "nothing more until the cooldown is over");
    }

    @Test
    void transactionsCanBePagedAndFiltered() {
        account(steve, 0.0);
        for (int i = 1; i <= 12; i++) {
            assertTrue(run(service.deposit(steve, i)).success());
        }
        assertTrue(run(service.withdraw(steve, 1.0)).success());
        assertEquals(3, run(service.getRecentTransactions(steve.getUniqueId(), null, 11, 10)).size());
        assertEquals(12, run(service.getRecentTransactions(steve.getUniqueId(), "DEPOSIT", 50, 0)).size());
        assertEquals(1, run(service.getRecentTransactions(steve.getUniqueId(), "WITHDRAW", 50, 0)).size());
    }

    @Test
    void importAndExportWithoutBlocking() {
        account(steve, 50.0);
        bukkit.when(() -> Bukkit.getOfflinePlayer(steve.getUniqueId())).thenReturn(steve);
        var snapshot = run(service.exportAccountAsync(steve.getUniqueId()));
        assertEquals(50.0, snapshot.balance());
        assertEquals(snapshot, run(service.swapAccountAsync(steve.getUniqueId(),
                new com.mystipixel.royalbank.api.BankSnapshot(75.0, 1, 5L, true))));
        assertEquals(75.0, balance(steve));
        assertEquals(75.0, service.getAccount(steve).balance());
        assertEquals("Steve", database.getAccount(steve.getUniqueId()).orElseThrow().username());
        assertFalse(run(service.depositToBank(steve, 0.001)).success());
    }

    @Test
    void aProfileImportThatIsNotSavedThrows() {
        bukkit.when(() -> Bukkit.getOfflinePlayer(steve.getUniqueId())).thenReturn(steve);
        account(steve, 50.0);
        database.close();
        var other = new com.mystipixel.royalbank.api.BankSnapshot(75.0, 1, 5L, true);
        assertThrows(IllegalStateException.class, () -> service.importAccount(steve.getUniqueId(), other));
        assertThrows(java.util.concurrent.CompletionException.class, () -> run(service.swapAccountAsync(steve.getUniqueId(), other)));
    }

    @Test
    void anAutoPayStoppedByAPluginIsNotTriedEveryMinute() {
        account(steve, 10_000.0);
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(steve));
        onEvent = event -> ((BankInterestEvent) event).setCancelled(true);
        service.payDueInterest();
        threads.settle();
        service.payDueInterest();
        threads.settle();
        assertEquals(1, events.size());
        assertEquals(10_000.0, balance(steve));
    }
}
