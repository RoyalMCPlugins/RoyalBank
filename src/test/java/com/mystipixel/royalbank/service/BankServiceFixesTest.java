package com.mystipixel.royalbank.service;

import com.mystipixel.royalbank.config.BankLevel;
import com.mystipixel.royalbank.config.InterestTranche;
import com.mystipixel.royalbank.config.LevelManager;
import com.mystipixel.royalbank.data.BankAccount;
import com.mystipixel.royalbank.data.BankDatabase;
import com.mystipixel.royalbank.hooks.VaultHook;
import com.mystipixel.royalbank.message.MessageManager;
import com.mystipixel.royalbank.message.TestMessages;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Statistic;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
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
import java.util.OptionalInt;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// Fixes from the Dec 23 review: failed loads, item-only upgrades, disabled upgrades, transfer notices.
class BankServiceFixesTest {

    private static final BankLevel STARTER = new BankLevel(1, "Starter Account", 50_000_000.0, 2.0, 250_000.0,
            0.0, List.of(), List.of());
    private static final BankLevel FREE = new BankLevel(2, "Free Account", 100_000_000.0, 2.0, 300_000.0,
            0.0, List.of(), List.of());

    @TempDir
    Path dataFolder;

    private MockedStatic<Bukkit> bukkit;
    private MessageManager messages;
    private BankDatabase database;
    private Economy economy;
    private VaultHook vault;
    private YamlConfiguration config;
    private LevelManager levels;
    private Player player;
    private final TestThreads threads = new TestThreads("Bank-Fixes-Test");
    private BankService service;

    @BeforeEach
    void setUp() {
        bukkit = mockStatic(Bukkit.class);
        messages = TestMessages.bundled(dataFolder);
        JavaPlugin plugin = mock(JavaPlugin.class);
        config = TestMessages.bundledConfig();
        config.set("settings.upgrade-unlock-combined-balance", 0.0);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(dataFolder.toFile());
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getLogger("BankServiceFixesTest"));
        database = new BankDatabase(plugin);
        assertTrue(database.connect());
        levels = mock(LevelManager.class);
        when(levels.getLevels()).thenReturn(Map.of(1, STARTER, 2, FREE));
        when(levels.getLevel(1)).thenReturn(Optional.of(STARTER));
        when(levels.getLevel(2)).thenReturn(Optional.of(FREE));
        when(levels.getNextLevel(1)).thenReturn(Optional.of(FREE));
        when(levels.getNextLevel(2)).thenReturn(Optional.empty());
        when(levels.getStartingLevel()).thenReturn(1);
        economy = mock(Economy.class);
        vault = mock(VaultHook.class);
        when(vault.getEconomy()).thenReturn(economy);
        player = player("Steve");
        service = new BankService(plugin, database, levels, vault, messages, threads.db);
    }

    @AfterEach
    void tearDown() {
        threads.shutdown();
        database.close();
        bukkit.close();
    }

    private Player player(String name) {
        Player p = mock(Player.class);
        when(p.getUniqueId()).thenReturn(UUID.randomUUID());
        when(p.getName()).thenReturn(name);
        when(p.isOnline()).thenReturn(true);
        return p;
    }

    private <T> T run(java.util.concurrent.CompletableFuture<T> action) {
        return threads.run(action);
    }

    @Test
    void aFailedLoadIsNotCachedAsAnEmptyAccount() {
        database.close();
        boolean failed;
        try {
            run(service.loadAccount(player));
            failed = false;
        } catch (RuntimeException expected) {
            failed = true;
        }
        assertTrue(failed, "the load reports the failure");
        assertFalse(service.getCachedAccount(player.getUniqueId()).isPresent(), "nothing was cached");
        OperationResult deposit = run(service.deposit(player, 100.0));
        assertEquals("account.unavailable", deposit.key());
        // the busy guard was released, so the next try gets the same answer rather than "busy"
        assertEquals("account.unavailable", run(service.deposit(player, 100.0)).key());
        assertEquals("account.unavailable", run(service.upgrade(player)).key());
    }

    @Test
    void aDisabledUpgradeIsShownAsUnavailable() {
        UUID coop = UUID.randomUUID();
        assertTrue(database.saveAccount(new BankAccount(coop, "Coop", 0.0, 1, 0L, false)));
        when(levels.isUpgradeDisabled(2)).thenReturn(true);
        assertEquals("&cUnavailable (config error)", service.getUpgradeView(coop, "Coop").itemsText());
    }

    @Test
    void anItemOnlyUpgradeNeverCallsVault() {
        assertTrue(database.saveAccount(new BankAccount(player.getUniqueId(), "Steve", 0.0, 1, 0L, false)));
        when(economy.has(player, 0.0)).thenReturn(true);

        OperationResult result = run(service.upgrade(player));

        assertTrue(result.success(), String.valueOf(result.key()));
        assertEquals(2, database.getAccount(player.getUniqueId()).orElseThrow().level());
        verify(economy, never()).withdrawPlayer(any(Player.class), anyDouble());
        verify(economy, never()).depositPlayer(any(Player.class), anyDouble());
    }

    @Test
    void anUpgradeWithBrokenItemLinesIsRefused() {
        assertTrue(database.saveAccount(new BankAccount(player.getUniqueId(), "Steve", 0.0, 1, 0L, false)));
        when(levels.isUpgradeDisabled(2)).thenReturn(true);
        when(economy.has(player, 0.0)).thenReturn(true);

        OperationResult result = run(service.upgrade(player));

        assertEquals("upgrade.unavailable", result.key());
        assertEquals(1, database.getAccount(player.getUniqueId()).orElseThrow().level());
    }

    @Test
    void anOnlineRecipientIsToldAndTheSenderDoesNotLearnTheirSpace() {
        Player bob = player("Bob");
        assertTrue(database.saveAccount(new BankAccount(player.getUniqueId(), "Steve", 1_000.0, 1, 0L, false)));
        assertTrue(database.saveAccount(new BankAccount(bob.getUniqueId(), "Bob", 0.0, 1, 0L, false)));
        bukkit.when(() -> Bukkit.getPlayer(bob.getUniqueId())).thenReturn(bob);

        assertTrue(run(service.transfer(player, bob, 250.0)).success());

        ArgumentCaptor<String> told = ArgumentCaptor.forClass(String.class);
        verify(bob).sendMessage(told.capture());
        String text = org.bukkit.ChatColor.stripColor(told.getValue());
        assertTrue(text.contains("Steve transferred $250.00 to your bank."), text);

        assertTrue(database.saveAccount(new BankAccount(bob.getUniqueId(), "Bob", STARTER.maxBalance() - 10.0, 1, 0L, false)));
        OperationResult full = run(service.transfer(player, (OfflinePlayer) bob, 100.0));
        assertEquals("transfer.recipient-full", full.key());
        assertFalse(messages.render(full).contains("$10.00"), messages.render(full));
    }

    // an economy without decimals: 0.5 would be moved as 0 or 1, burning or minting the difference
    @Test
    void amountsAreRoundedDownToWhatTheEconomyKeeps() {
        assertTrue(database.saveAccount(new BankAccount(player.getUniqueId(), "Steve", 100.75, 1, 0L, true)));
        when(vault.fractionalDigits()).thenReturn(OptionalInt.of(0));
        when(economy.has(any(Player.class), anyDouble())).thenReturn(true);
        EconomyResponse ok = new EconomyResponse(0, 0, EconomyResponse.ResponseType.SUCCESS, null);
        when(economy.withdrawPlayer(any(Player.class), anyDouble())).thenReturn(ok);
        when(economy.depositPlayer(any(Player.class), anyDouble())).thenReturn(ok);

        assertEquals("amount.too-small", run(service.deposit(player, 0.5)).key());
        assertEquals("amount.too-small", run(service.withdraw(player, 0.5)).key());
        assertTrue(run(service.withdraw(player, 100.75)).success());
        verify(economy).depositPlayer(player, 100.0);
        assertEquals(0.75, database.getAccount(player.getUniqueId()).orElseThrow().balance(), 1e-9);
        assertTrue(run(service.deposit(player, 10.9)).success());
        verify(economy).withdrawPlayer(player, 10.0);
        assertEquals(10.75, database.getAccount(player.getUniqueId()).orElseThrow().balance(), 1e-9);
    }

    private void economyAcceptsEverything() {
        EconomyResponse ok = new EconomyResponse(0, 0, EconomyResponse.ResponseType.SUCCESS, null);
        when(economy.has(any(Player.class), anyDouble())).thenReturn(true);
        when(economy.withdrawPlayer(any(Player.class), anyDouble())).thenReturn(ok);
        when(economy.depositPlayer(any(Player.class), anyDouble())).thenReturn(ok);
    }

    @Test
    void theFirstDepositBonusWaitsForThePlaytime() {
        economyAcceptsEverything();
        config.set("settings.first-deposit-bonus.min-playtime-hours", 2.0);
        when(player.getStatistic(Statistic.PLAY_ONE_MINUTE)).thenReturn(20 * 3600);
        assertEquals("deposit.success", run(service.deposit(player, 5.0)).key());
        when(player.getStatistic(Statistic.PLAY_ONE_MINUTE)).thenReturn(20 * 3600 * 2);
        assertEquals("deposit.success-bonus", run(service.deposit(player, 5.0)).key());
        assertEquals("deposit.success", run(service.deposit(player, 5.0)).key());
        assertEquals(25.0, database.getAccount(player.getUniqueId()).orElseThrow().balance());
    }

    @Test
    void aSharedAccountStopsAtItsConfiguredLimit() {
        economyAcceptsEverything();
        config.set("shared-accounts.max-balance", 100.0);
        UUID coop = UUID.randomUUID();
        assertNull(run(service.accountDepositAsync(player, coop, "Coop", 80.0)));
        assertNull(run(service.accountDepositAsync(player, coop, "Coop", 80.0)));
        verify(economy).withdrawPlayer(player, 20.0);
        assertEquals(100.0, database.getAccount(coop).orElseThrow().balance());
        assertEquals(messages.get("account.deposit.bank-full"), run(service.accountDepositAsync(player, coop, "Coop", 1.0)));
        assertEquals(100.0, run(service.getAccountViewAsync(coop, "Coop")).maxBalance());
    }

    @Test
    void anOfflineRecipientsPlaytimeIsReadOffTheMainThread() {
        config.set("settings.transfer.min-playtime-hours", 1.0);
        assertTrue(database.saveAccount(new BankAccount(player.getUniqueId(), "Steve", 100.0, 1, 0L, true)));
        when(player.getStatistic(Statistic.PLAY_ONE_MINUTE)).thenReturn(20 * 3600);
        OfflinePlayer bob = mock(OfflinePlayer.class);
        when(bob.getUniqueId()).thenReturn(UUID.randomUUID());
        when(bob.getName()).thenReturn("Bob");
        Thread main = Thread.currentThread();
        when(bob.getStatistic(Statistic.PLAY_ONE_MINUTE)).thenAnswer(i -> {
            assertNotSame(main, Thread.currentThread());
            return 20 * 60;
        });
        assertEquals("transfer.recipient-playtime", run(service.transfer(player, bob, 10.0)).key());
        assertEquals(100.0, database.getAccount(player.getUniqueId()).orElseThrow().balance());
    }

    @Test
    void adminChangesNameTheStaffMemberInTheNoteAndTheAudit() {
        assertTrue(database.saveAccount(new BankAccount(player.getUniqueId(), "Steve", 100.0, 1, 0L, true)));
        List<String> audit = new ArrayList<>();
        service.setAuditSink(new AuditSink() {
            @Override
            public void record(UUID uuid, String username, String action, double amount, double oldBalance, double newBalance,
                               boolean incoming, UUID counterparty, String counterpartyName) {
                audit.add("player action " + action);
            }

            @Override
            public void recordAdmin(UUID uuid, String username, String action, double oldBalance, double newBalance, String staff) {
                audit.add(username + " " + action + " " + oldBalance + " " + newBalance + " " + staff);
            }
        });
        assertTrue(run(service.addBalance(player, 50.0, "Alex")).success());
        assertTrue(run(service.resetAccount(player, "CONSOLE")).success());
        assertEquals(List.of("Steve admin-add 100.0 150.0 Alex", "Steve admin-reset 150.0 0.0 CONSOLE"), audit);
        assertEquals("Admin reset account by CONSOLE", database.getRecentTransactions(player.getUniqueId(), 1).getFirst().note());
    }

    @Test
    void anAccountThatNeverClaimedIsNotShownAsReady() {
        BankLevel earning = new BankLevel(1, "Starter Account", 50_000_000.0, 2.0, 250_000.0, 0.0, List.of(),
                List.of(new InterestTranche(0.0, 1_000_000.0, 2.0)));
        when(levels.getLevel(1)).thenReturn(Optional.of(earning));
        assertTrue(database.saveAccount(new BankAccount(player.getUniqueId(), "Steve", 1000.0, 1, 0L, true, 0.0)));
        run(service.loadAccount(player));
        assertEquals("After the next claim", service.getInterestTimeRemaining(player));
        assertTrue(database.saveAccount(new BankAccount(player.getUniqueId(), "Steve", 1000.0, 1, 0L, true, 500.0)));
        run(service.loadAccount(player));
        assertEquals("Ready now", service.getInterestTimeRemaining(player));
    }
}
