package com.mystipixel.royalbank.command;

import com.mystipixel.royalbank.RoyalBankPlugin;
import com.mystipixel.royalbank.config.LevelManager;
import com.mystipixel.royalbank.data.BankTransaction;
import com.mystipixel.royalbank.data.Payment;
import com.mystipixel.royalbank.gui.BankGui;
import com.mystipixel.royalbank.message.MessageManager;
import com.mystipixel.royalbank.security.AbuseMonitor;
import com.mystipixel.royalbank.service.BalanceRefresher;
import com.mystipixel.royalbank.service.BankService;
import com.mystipixel.royalbank.service.Leaderboard;
import com.mystipixel.royalbank.service.OperationResult;
import com.mystipixel.royalbank.util.Amounts;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.io.File;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

public final class BankCommand implements CommandExecutor, TabCompleter {
    private static final DateTimeFormatter BACKUP_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    private static final int PAGE_SIZE = 10;

    private final RoyalBankPlugin plugin;
    private final BankService bankService;
    private final LevelManager levelManager;
    private final BankGui bankGui;
    private final Leaderboard leaderboard;
    private final SkyblockStaffCommand skyblockStaff;
    private final MessageManager messages;

    // keyed by sender; expired entries are ignored
    private final Map<UUID, PendingTransfer> pendingTransfers = new ConcurrentHashMap<>();
    private final Map<String, OfflinePlayer> lookedUp = new ConcurrentHashMap<>();

    private record PendingTransfer(UUID recipient, double amount, long createdAt) {
    }

    public BankCommand(RoyalBankPlugin plugin, BankService bankService, LevelManager levelManager, BankGui bankGui,
                       Leaderboard leaderboard, SkyblockStaffCommand skyblockStaff) {
        this.plugin = plugin;
        this.bankService = bankService;
        this.levelManager = levelManager;
        this.bankGui = bankGui;
        this.leaderboard = leaderboard;
        this.skyblockStaff = skyblockStaff;
        this.messages = plugin.getMessageManager();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] typed) {
        String[] args = asBank(command, typed);
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            return handleReload(sender);
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("admin")) {
            return handleAdmin(sender, args);
        }

        if (!(sender instanceof Player player)) {
            messages.send(sender, "player-only");
            return true;
        }

        if (!player.hasPermission("royalbank.use")) {
            messages.send(player, "permission.bank");
            return true;
        }

        if (args.length == 0) {
            withFreshAccount(player, () -> bankGui.openMain(player));
            return true;
        }

        if (args[0].equalsIgnoreCase("balance")) {
            withFreshAccount(player, () -> {
                messages.sendEach(player, bankService.describeBalance(player));
                messages.send(player, "info.balance-hint");
            });
            return true;
        }

        switch (args[0].toLowerCase()) {
            case "deposit" -> handleDeposit(player, args);
            case "withdraw" -> handleWithdraw(player, args);
            case "transfer" -> handleTransfer(player, args);
            case "top" -> handleTop(player, args);
            case "upgrade" -> handleUpgrade(player);
            case "interest" -> handleInterest(player);
            case "info" -> withFreshAccount(player, () -> messages.sendEach(player, bankService.describeNextUpgrade(player)));
            default -> messages.send(player, "unknown-command");
        }
        return true;
    }

    // /royalbankadmin is /bank admin under a name no other plugin takes
    private static String[] asBank(Command command, String[] typed) {
        if (!command.getName().equalsIgnoreCase("royalbankadmin")) {
            return typed;
        }
        if (typed.length > 0 && typed[0].equalsIgnoreCase("reload")) {
            return typed;
        }
        String[] args = new String[typed.length + 1];
        args[0] = "admin";
        System.arraycopy(typed, 0, args, 1, typed.length);
        return args;
    }

    // on a shared database the cached row may be a few seconds old, so re-read it before showing it
    private void withFreshAccount(Player player, Runnable show) {
        BalanceRefresher refresher = plugin.getBalanceRefresher();
        if (refresher == null) {
            bankService.ensureLoaded(player, show);
        } else {
            // the refresh only re-reads rows already stored; an account that never loaded is loaded here
            refresher.refresh(player, () -> bankService.ensureLoaded(player, show));
        }
    }

    private boolean handleReload(CommandSender sender) {
        if (!sender.hasPermission("royalbank.admin")) {
            messages.send(sender, "permission.admin");
            return true;
        }
        RoyalBankPlugin.ReloadResult result = plugin.reloadRoyalBank();
        for (String problem : result.brokenFiles()) {
            messages.send(sender, "reload-broken-file", "problem", problem);
        }
        if (!result.levelsLoaded()) {
            messages.send(sender, "reload-kept-levels", "levels", String.valueOf(levelManager.getOrderedLevelNumbers()));
        } else if (result.brokenFiles().isEmpty()) {
            messages.send(sender, "reload-success", "levels", String.valueOf(levelManager.getOrderedLevelNumbers()));
        }
        // the console already has these in the log
        if (sender instanceof Player) {
            for (String problem : levelManager.getProblems()) {
                messages.send(sender, "reload-problem", "problem", problem);
            }
        }
        return true;
    }

    private boolean handleAdmin(CommandSender sender, String[] args) {
        if (!sender.hasPermission("royalbank.admin")) {
            messages.send(sender, "permission.admin");
            return true;
        }

        if (args.length < 2) {
            sendAdminUsage(sender);
            return true;
        }

        switch (args[1].toLowerCase()) {
            case "balance" -> handleAdminBalance(sender, args);
            case "setbalance" -> handleAdminSetBalance(sender, args);
            case "addbalance" -> handleAdminAddBalance(sender, args);
            case "removebalance" -> handleAdminRemoveBalance(sender, args);
            case "setlevel" -> handleAdminSetLevel(sender, args);
            case "reset" -> handleAdminReset(sender, args);
            case "transactions" -> handleAdminTransactions(sender, args);
            case "backup" -> handleAdminBackup(sender);
            case "flags" -> handleAdminFlags(sender, args);
            case "view" -> handleAdminView(sender, args);
            case "payments" -> handleAdminPayments(sender, args);
            case "waiting" -> skyblockStaff.waiting(sender, Arrays.copyOfRange(args, 1, args.length), bankService);
            default -> sendAdminUsage(sender);
        }
        return true;
    }

    private void handleDeposit(Player player, String[] args) {
        if (!player.hasPermission("royalbank.deposit")) {
            messages.send(player, "permission.deposit");
            return;
        }
        Double amount = parseAmount(player, args, "deposit.usage", bankService.getWalletBalance(player));
        if (amount == null) {
            return;
        }
        reply(player, bankService.deposit(player, amount));
    }

    private void handleWithdraw(Player player, String[] args) {
        if (!player.hasPermission("royalbank.withdraw")) {
            messages.send(player, "permission.withdraw");
            return;
        }
        // "all" and "half" need the stored balance
        withFreshAccount(player, () -> {
            Double amount = parseAmount(player, args, "withdraw.usage", bankService.getAccount(player).balance());
            if (amount != null) {
                reply(player, bankService.withdraw(player, amount));
            }
        });
    }

    private void handleTop(Player player, String[] args) {
        if (!leaderboard.isEnabled()) {
            messages.send(player, "unknown-command");
            return;
        }
        if (!player.hasPermission("royalbank.top")) {
            messages.send(player, "permission.top");
            return;
        }
        List<Leaderboard.Entry> entries = leaderboard.entries();
        if (entries.isEmpty()) {
            messages.send(player, "top.empty");
            return;
        }
        int pages = (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE;
        int page = Math.min(pages, args.length < 2 ? 1 : pageNumber(args[1]));
        messages.send(player, "top.header", "page", String.valueOf(page), "pages", String.valueOf(pages));
        for (int i = (page - 1) * PAGE_SIZE; i < Math.min(entries.size(), page * PAGE_SIZE); i++) {
            Leaderboard.Entry entry = entries.get(i);
            messages.send(player, "top.line", "rank", String.valueOf(i + 1), "player", entry.username(),
                    "balance", bankService.money(entry.balance()), "balance_short", bankService.shortMoney(entry.balance()));
        }
        leaderboard.rank(player.getUniqueId()).ifPresent(rank -> messages.send(player, "top.own-rank", "rank", String.valueOf(rank)));
    }

    // 1 for anything that is not a page number
    private static int pageNumber(String text) {
        return text.matches("[1-9]\\d{0,5}") ? Integer.parseInt(text) : 1;
    }

    private void handleInterest(Player player) {
        withFreshAccount(player, () -> reply(player, bankService.claimInterest(player, true)));
    }

    private void handleTransfer(Player player, String[] args) {
        if (!player.hasPermission("royalbank.transfer")) {
            messages.send(player, "permission.transfer");
            return;
        }
        if (args.length == 2 && args[1].equalsIgnoreCase("confirm")) {
            confirmTransfer(player);
            return;
        }
        if (args.length == 2 && args[1].equalsIgnoreCase("toggle")) {
            reply(player, bankService.toggleTransfers(player));
            return;
        }
        if (args.length == 2 && args[1].equalsIgnoreCase("cancel")) {
            if (pendingTransfers.remove(player.getUniqueId()) != null) {
                messages.send(player, "transfer.cancelled");
            } else {
                messages.send(player, "transfer.cancel-nothing-pending");
            }
            return;
        }
        if (args.length < 3) {
            messages.send(player, "transfer.usage");
            return;
        }
        Lookup lookup = knownPlayer(args[1], () -> {
            if (player.isOnline()) {
                handleTransfer(player, args);
            }
        });
        if (lookup.pending()) {
            return;
        }
        OfflinePlayer target = lookup.player();
        // Reject names that have never joined, so a typo cannot silently create a junk "ghost" account.
        if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) {
            messages.send(player, "admin.unknown-player", "player", args[1]);
            return;
        }
        Double amount = Amounts.parse(plugin, args[2]);
        if (amount == null) {
            sendInvalidAmount(player);
            return;
        }

        // catches a fat-fingered amount (5b instead of 5m)
        double threshold = plugin.getConfig().getDouble("settings.transfer.confirm-threshold", 100_000_000.0);
        if (threshold > 0 && amount >= threshold) {
            pendingTransfers.put(player.getUniqueId(), new PendingTransfer(target.getUniqueId(), amount, System.currentTimeMillis()));
            String targetName = target.getName() == null ? args[1] : target.getName();
            messages.send(player, "transfer.confirm-large", "amount", bankService.money(amount), "player", targetName);
            messages.send(player, "transfer.confirm-hint", "seconds", String.valueOf(confirmTimeoutSeconds()));
            return;
        }
        reply(player, bankService.transfer(player, target, amount));
    }

    private void confirmTransfer(Player player) {
        PendingTransfer pending = pendingTransfers.remove(player.getUniqueId());
        if (pending == null) {
            messages.send(player, "transfer.confirm-nothing-pending");
            return;
        }
        if (System.currentTimeMillis() - pending.createdAt() > confirmTimeoutSeconds() * 1000L) {
            messages.send(player, "transfer.confirm-expired");
            return;
        }
        // full transfer path again so balance and cap are re-validated at confirm time
        reply(player, bankService.transfer(player, Bukkit.getOfflinePlayer(pending.recipient()), pending.amount()));
    }

    private long confirmTimeoutSeconds() {
        return Math.max(5L, plugin.getConfig().getLong("settings.transfer.confirm-timeout-seconds", 30L));
    }

    private void handleUpgrade(Player player) {
        if (!player.hasPermission("royalbank.upgrade")) {
            messages.send(player, "permission.upgrade");
            return;
        }
        bankGui.openConfirmUpgrade(player);
    }

    private void handleAdminBalance(CommandSender sender, String[] args) {
        OfflinePlayer target = target(sender, args, 2, () -> handleAdminBalance(sender, args));
        if (target == null) {
            return;
        }
        bankService.adminAccount(target).whenComplete((account, failure) -> {
            if (failure != null) {
                messages.send(sender, "admin.account-unavailable", "player", String.valueOf(target.getName()));
                return;
            }
            messages.send(sender, "admin.balance-line",
                    "player", String.valueOf(account.username()),
                    "balance", bankService.money(account.balance()),
                    "level", String.valueOf(account.level()));
        });
    }

    private void handleAdminSetBalance(CommandSender sender, String[] args) {
        OfflinePlayer target = target(sender, args, 2, () -> handleAdminSetBalance(sender, args));
        if (target == null) {
            return;
        }
        Double amount = parseAdminAmount(sender, args, 3, "admin.usage.setbalance", true);
        if (amount == null) {
            return;
        }
        reply(sender, bankService.setBalance(target, amount, sender.getName()));
    }

    private void handleAdminAddBalance(CommandSender sender, String[] args) {
        OfflinePlayer target = target(sender, args, 2, () -> handleAdminAddBalance(sender, args));
        if (target == null) {
            return;
        }
        Double amount = parseAdminAmount(sender, args, 3, "admin.usage.addbalance", false);
        if (amount == null) {
            return;
        }
        reply(sender, bankService.addBalance(target, amount, sender.getName()));
    }

    private void handleAdminRemoveBalance(CommandSender sender, String[] args) {
        OfflinePlayer target = target(sender, args, 2, () -> handleAdminRemoveBalance(sender, args));
        if (target == null) {
            return;
        }
        Double amount = parseAdminAmount(sender, args, 3, "admin.usage.removebalance", false);
        if (amount == null) {
            return;
        }
        reply(sender, bankService.removeBalance(target, amount, sender.getName()));
    }

    private void handleAdminSetLevel(CommandSender sender, String[] args) {
        OfflinePlayer target = target(sender, args, 2, () -> handleAdminSetLevel(sender, args));
        if (target == null) {
            return;
        }
        if (args.length < 4) {
            messages.send(sender, "admin.usage.setlevel");
            return;
        }
        try {
            reply(sender, bankService.setLevel(target, Integer.parseInt(args[3]), sender.getName()));
        } catch (NumberFormatException exception) {
            messages.send(sender, "admin.level-number");
        }
    }

    private void handleAdminReset(CommandSender sender, String[] args) {
        OfflinePlayer target = target(sender, args, 2, () -> handleAdminReset(sender, args));
        if (target == null) {
            return;
        }
        // the console and command blocks run it at once, as scripts expect
        if (sender instanceof Player && (args.length < 4 || !args[3].equalsIgnoreCase("confirm"))) {
            bankService.adminAccount(target).whenComplete((account, failure) -> messages.send(sender,
                    failure == null ? "admin.reset-confirm" : "admin.account-unavailable",
                    "player", String.valueOf(target.getName()),
                    "balance", failure == null ? bankService.money(account.balance()) : ""));
            return;
        }
        reply(sender, bankService.resetAccount(target, sender.getName()));
    }

    private void handleAdminTransactions(CommandSender sender, String[] args) {
        OfflinePlayer target = target(sender, args, 2, () -> handleAdminTransactions(sender, args));
        if (target == null) {
            return;
        }
        // [page] and [type] in either order
        int page = 1;
        String type = null;
        for (String arg : Arrays.asList(args).subList(3, args.length)) {
            if (Character.isDigit(arg.charAt(0))) {
                page = pageNumber(arg);
            } else {
                type = arg.toUpperCase(Locale.ROOT);
            }
        }
        int shown = page;
        String filter = type;
        // one row more than a page, to know whether there is a next one
        bankService.getRecentTransactions(target.getUniqueId(), type, PAGE_SIZE + 1, (page - 1) * PAGE_SIZE)
                .thenAccept(rows -> {
                    sendTransactions(sender, target, rows.subList(0, Math.min(PAGE_SIZE, rows.size())));
                    if (rows.size() > PAGE_SIZE) {
                        messages.send(sender, "admin.transactions-more", "command", "/bank admin transactions " + args[2]
                                + " " + (shown + 1) + (filter == null ? "" : " " + filter));
                    }
                });
    }

    private void sendTransactions(CommandSender sender, OfflinePlayer target, List<BankTransaction> transactions) {
        if (transactions.isEmpty()) {
            messages.send(sender, "admin.transactions-empty", "player", String.valueOf(target.getName()));
            return;
        }
        messages.send(sender, "admin.transactions-header", "player", String.valueOf(target.getName()));
        for (BankTransaction transaction : transactions) {
            messages.send(sender, "admin.transactions-line",
                    "id", String.valueOf(transaction.id()),
                    "type", transaction.type(),
                    "amount", bankService.money(transaction.amount()),
                    "balance_after", bankService.money(transaction.balanceAfter()),
                    "note", String.valueOf(transaction.note()));
        }
    }

    private void handleAdminView(CommandSender sender, String[] args) {
        if (!(sender instanceof Player staff)) {
            messages.send(sender, "admin.view.player-only");
            return;
        }
        OfflinePlayer target = target(sender, args, 2, () -> handleAdminView(sender, args));
        if (target != null) {
            bankGui.openView(staff, target);
        }
    }

    // payments that stopped half way: a list, or staff's decision about one of them
    private void handleAdminPayments(CommandSender sender, String[] args) {
        bankService.unfinishedPayments().whenComplete((payments, failure) -> {
            if (failure != null) {
                messages.send(sender, "admin.payments.not-saved");
                return;
            }
            if (args.length < 3) {
                listPayments(sender, payments);
                return;
            }
            List<Payment> matching = payments.stream()
                    .filter(payment -> payment.id().toString().startsWith(args[2].toLowerCase(Locale.ROOT))).toList();
            if (matching.size() != 1) {
                messages.send(sender, "admin.payments.gone");
                return;
            }
            String decision = args.length < 4 ? "" : args[3].toLowerCase(Locale.ROOT);
            if (!decision.equals("bank") && !decision.equals("close")) {
                messages.send(sender, "admin.payments.usage");
                return;
            }
            reply(sender, bankService.finishPayment(matching.getFirst(), decision.equals("bank"), sender.getName()));
        });
    }

    private void listPayments(CommandSender sender, List<Payment> payments) {
        if (payments.isEmpty()) {
            messages.send(sender, "admin.payments.empty");
            return;
        }
        messages.send(sender, "admin.payments.header", "count", String.valueOf(payments.size()));
        long now = Instant.now().getEpochSecond();
        for (Payment payment : payments) {
            if (payment.state().items()) {
                messages.send(sender, "admin.payments.line-items",
                        "id", payment.id().toString().substring(0, 8),
                        "player", payment.playerName(),
                        "amount", bankService.money(payment.amount()),
                        "minutes", String.valueOf(Math.max(0L, (now - payment.createdAt()) / 60L)));
                noteOtherServer(sender, payment);
                continue;
            }
            double before = payment.purseBefore();
            // the purse if this payment is all that happened to it and the money is missing, and if it is not
            double missing = payment.kind().fromPurse() ? before - payment.amount() : before;
            messages.send(sender, "admin.payments.line",
                    "id", payment.id().toString().substring(0, 8),
                    "player", payment.playerName(),
                    "type", payment.kind().name(),
                    "amount", bankService.money(payment.amount()),
                    "minutes", String.valueOf(Math.max(0L, (now - payment.createdAt()) / 60L)),
                    "purse", bankService.purseOf(payment).map(bankService::money).orElse("?"),
                    "purse_missing", bankService.money(missing),
                    "purse_complete", bankService.money(missing + payment.amount()));
            noteOtherServer(sender, payment);
        }
        messages.send(sender, "admin.payments.usage");
    }

    private void noteOtherServer(CommandSender sender, Payment payment) {
        if (bankService.runsElsewhere(payment)) {
            messages.send(sender, "admin.payments.line-other-server");
        }
    }

    private void handleAdminFlags(CommandSender sender, String[] args) {
        if (bankService.usesExternalAudit()) {
            messages.send(sender, "admin.flags-external");
            return;
        }
        AbuseMonitor monitor = bankService.getAbuseMonitor();
        if (args.length >= 3 && args[2].equalsIgnoreCase("clear")) {
            monitor.clearFlags();
            messages.send(sender, "admin.flags-cleared");
            return;
        }
        Collection<AbuseMonitor.Flag> flags = monitor.getFlags();
        if (flags.isEmpty()) {
            messages.send(sender, "admin.flags-empty");
            return;
        }
        messages.send(sender, "admin.flags-header", "count", String.valueOf(flags.size()));
        long now = Instant.now().getEpochSecond();
        for (AbuseMonitor.Flag flag : flags) {
            long minutesAgo = Math.max(0, (now - flag.timestamp()) / 60L);
            messages.send(sender, "admin.flags-line", "player", flag.username(), "reason", flag.reason(),
                    "minutes", String.valueOf(minutesAgo));
        }
    }

    private void handleAdminBackup(CommandSender sender) {
        File databaseFile = plugin.getDatabase().getDatabaseFile();
        if (databaseFile == null || !databaseFile.exists()) {
            messages.send(sender, "admin.backup-missing-db");
            return;
        }

        File backupFolder = new File(plugin.getDataFolder(), "backups");
        if (!backupFolder.exists() && !backupFolder.mkdirs()) {
            messages.send(sender, "admin.backup-folder-failed");
            return;
        }

        File backupFile = new File(backupFolder, "bank-" + BACKUP_TIME.format(Instant.now()) + "-" + System.currentTimeMillis() + ".db");
        // VACUUM INTO can take a while on a large database; bank actions queue behind it meanwhile
        bankService.backup(backupFile.toPath()).thenAccept(ok -> {
            if (ok) {
                messages.send(sender, "admin.backup-success", "path", backupFile.getAbsolutePath());
            } else {
                messages.send(sender, "admin.backup-failed");
            }
        });
    }

    // the result arrives on the main thread a tick or two later, or at once when nothing reached the database
    private void reply(CommandSender sender, CompletableFuture<OperationResult> result) {
        result.thenAccept(outcome -> messages.sendResult(sender, outcome));
    }

    private OfflinePlayer target(CommandSender sender, String[] args, int index, Runnable retry) {
        if (args.length <= index) {
            messages.send(sender, "admin.missing-player");
            return null;
        }
        Lookup lookup = knownPlayer(args[index], retry);
        if (lookup.pending()) {
            return null;
        }
        OfflinePlayer player = lookup.player();
        // Reject names that have never joined, so a typo cannot silently create a junk "ghost" account.
        if (player == null || (!player.hasPlayedBefore() && !player.isOnline())) {
            messages.send(sender, "admin.unknown-player", "player", args[index]);
            return null;
        }
        return player;
    }

    // getOfflinePlayer(String) blocks on a Mojang lookup for a name missing from the user cache, and
    // players can type any name. Online and cached names resolve at once; anything else is looked up off
    // the main thread and the command runs again with the result (pending until then).
    private Lookup knownPlayer(String name, Runnable retry) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return new Lookup(online, false);
        }
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null) {
            return new Lookup(cached, false);
        }
        String key = name.toLowerCase(Locale.ROOT);
        OfflinePlayer looked = lookedUp.remove(key);
        if (looked != null) {
            return new Lookup(looked, false);
        }
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            OfflinePlayer found = Bukkit.getOfflinePlayer(name);
            Bukkit.getScheduler().runTask(plugin, () -> {
                lookedUp.put(key, found);
                retry.run();
                lookedUp.remove(key);
            });
        });
        return new Lookup(null, true);
    }

    private record Lookup(OfflinePlayer player, boolean pending) {
    }

    private Double parseAmount(Player player, String[] args, String usageKey, double available) {
        if (args.length < 2) {
            messages.send(player, usageKey);
            return null;
        }
        Double amount = bankService.amountOf(args[1], available);
        if (amount == null) {
            sendInvalidAmount(player);
        }
        return amount;
    }

    private void sendInvalidAmount(Player player) {
        messages.send(player, "amount.invalid",
                "minimum", bankService.money(plugin.getConfig().getDouble("settings.amount-limits.min-transaction", 0.01)));
    }

    private Double parseAdminAmount(CommandSender sender, String[] args, int index, String usageKey, boolean allowZero) {
        if (args.length <= index) {
            messages.send(sender, usageKey);
            return null;
        }
        Double amount = Amounts.parse(plugin, args[index], allowZero);
        if (amount == null) {
            messages.send(sender, "admin.invalid-number");
        }
        return amount;
    }

    private void sendAdminUsage(CommandSender sender) {
        messages.send(sender, "admin.usage-header");
        messages.sendLines(sender, "admin.usage-lines");
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] typed) {
        // what is being typed right now is an argument too, so an empty one still counts
        String[] args = asBank(command, typed);
        if (args.length == 1) {
            List<String> options = new ArrayList<>(Arrays.asList("balance", "deposit", "withdraw", "transfer", "upgrade", "interest", "info"));
            if (leaderboard.isEnabled() && sender.hasPermission("royalbank.top")) {
                options.add("top");
            }
            if (sender.hasPermission("royalbank.admin")) {
                options.add("reload");
                options.add("admin");
            }
            return filter(options, args[0]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("admin") && sender.hasPermission("royalbank.admin")) {
            return filter(Arrays.asList("balance", "setbalance", "addbalance", "removebalance", "setlevel", "reset", "transactions", "view", "backup", "flags", "payments"), args[1]);
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("admin") && args[1].equalsIgnoreCase("flags") && sender.hasPermission("royalbank.admin")) {
            return filter(Collections.singletonList("clear"), args[2]);
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("deposit") || args[0].equalsIgnoreCase("withdraw"))) {
            return filter(Arrays.asList("all", "half", "1000", "100000", "1m", "10m", "100m"), args[1]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("transfer")) {
            List<String> options = new ArrayList<>(Bukkit.getOnlinePlayers().stream().map(Player::getName).toList());
            if (sender instanceof Player p && pendingTransfers.containsKey(p.getUniqueId())) {
                options.add("confirm");
                options.add("cancel");
            }
            options.add("toggle");
            return filter(options, args[1]);
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("transfer")) {
            return filter(Arrays.asList("1000", "100000", "1m", "10m", "100m"), args[2]);
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("admin") && args[1].equalsIgnoreCase("reset") && sender.hasPermission("royalbank.admin")) {
            return filter(Collections.singletonList("confirm"), args[3]);
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("admin") && args[1].equalsIgnoreCase("setlevel")) {
            return filter(levelManager.getOrderedLevelNumbers().stream().map(String::valueOf).toList(), args[3]);
        }
        return Collections.emptyList();
    }

    private List<String> filter(List<String> options, String prefix) {
        String lower = prefix.toLowerCase();
        return options.stream().filter(option -> option.toLowerCase().startsWith(lower)).toList();
    }
}
