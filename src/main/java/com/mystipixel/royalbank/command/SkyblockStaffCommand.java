package com.mystipixel.royalbank.command;

import com.mystipixel.royalbank.data.Payment;
import com.mystipixel.royalbank.data.WaitingBalance;
import com.mystipixel.royalbank.data.WaitingBalances;
import com.mystipixel.royalbank.message.MessageManager;
import com.mystipixel.royalbank.service.BalanceMover;
import com.mystipixel.royalbank.service.BankService;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * What is left of RoyalBank's commands while its bank is closed. Players are sent to RoyalSkyblock's bank; staff look
 * after the old balances with {@code /royalbankadmin}, a name of its own because RoyalSkyblock may take {@code /bank}
 * and with it every other name of that command.
 */
public final class SkyblockStaffCommand implements CommandExecutor, TabCompleter {

    private static final int PAGE_SIZE = 10;
    private static final List<String> SUBCOMMANDS = List.of("status", "balances", "move", "waiting", "payments",
            "confirm-removal", "reload");

    private final BalanceMover mover;
    private final MessageManager messages;
    private final Logger logger;

    public SkyblockStaffCommand(BalanceMover mover, MessageManager messages, Logger logger) {
        this.mover = mover;
        this.messages = messages;
        this.logger = logger;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String[] rest = args;
        if (!command.getName().equalsIgnoreCase("royalbankadmin")) {
            boolean staff = args.length > 0 && (args[0].equalsIgnoreCase("admin") || args[0].equalsIgnoreCase("reload"));
            if (!staff) {
                messages.send(sender, mover.skyblockRuns() ? "skyblock.use-skyblock-bank" : "skyblock.closed");
                return true;
            }
            rest = args[0].equalsIgnoreCase("admin") ? Arrays.copyOfRange(args, 1, args.length) : args;
        }
        if (!sender.hasPermission("royalbank.admin")) {
            messages.send(sender, "permission.admin");
            return true;
        }
        switch (rest.length == 0 ? "" : rest[0].toLowerCase(Locale.ROOT)) {
            case "status" -> status(sender);
            case "balances" -> oldBalances(sender, rest);
            case "move" -> move(sender, rest);
            case "waiting" -> waiting(sender, rest, null);
            case "payments" -> payments(sender, rest);
            case "confirm-removal" -> confirmRemoval(sender);
            case "reload" -> {
                var reload = messages.reload();
                if (reload.ok()) {
                    messages.send(sender, "skyblock.staff.reloaded");
                } else {
                    messages.send(sender, "reload-broken-file", "problem", reload.problem());
                }
            }
            default -> messages.sendLines(sender, "skyblock.staff.usage");
        }
        return true;
    }

    private void status(CommandSender sender) {
        if (!mover.skyblockRuns()) {
            messages.send(sender, "skyblock.staff.status-missing");
        } else if (mover.skyblockTooOld()) {
            messages.send(sender, "skyblock.staff.status-too-old");
        } else {
            messages.send(sender, "skyblock.staff.status-closed");
        }
        answer(sender, mover.totals(), totals -> messages.send(sender, "skyblock.staff.totals",
                "old_count", String.valueOf(totals.old().count()), "old_amount", mover.amount(totals.old().amount()),
                "waiting_count", String.valueOf(totals.waiting().count()),
                "waiting_amount", mover.amount(totals.waiting().amount())));
    }

    private void oldBalances(CommandSender sender, String[] args) {
        int page = args.length > 1 && args[1].matches("[1-9]\\d{0,5}") ? Integer.parseInt(args[1]) : 1;
        answer(sender, mover.oldBalances(PAGE_SIZE + 1, (page - 1) * PAGE_SIZE), found -> {
            if (found.isEmpty()) {
                messages.send(sender, "skyblock.staff.no-balances");
                return;
            }
            messages.send(sender, "skyblock.staff.balances-header");
            for (WaitingBalances.OldBalance old : found.subList(0, Math.min(PAGE_SIZE, found.size()))) {
                messages.send(sender, "skyblock.staff.balances-line", "player", old.playerName(),
                        "uuid", old.player().toString(), "amount", mover.amount(old.balance()));
            }
            if (found.size() > PAGE_SIZE) {
                messages.send(sender, "skyblock.staff.more", "command", "/royalbankadmin balances " + (page + 1));
            }
        });
    }

    private void move(CommandSender sender, String[] args) {
        if (args.length < 2) {
            messages.sendLines(sender, "skyblock.staff.usage");
            return;
        }
        if (args[1].equalsIgnoreCase("all")) {
            moveAll(sender, args.length > 2 && args[2].equalsIgnoreCase("confirm"));
            return;
        }
        UUID player = player(args[1]);
        if (player == null) {
            messages.send(sender, "skyblock.staff.unknown-player", "player", args[1]);
            return;
        }
        answer(sender, mover.move(player), outcome -> {
            switch (outcome) {
                case MOVED -> messages.send(sender, "skyblock.staff.move.moved", "player", args[1]);
                case NOTHING_THERE -> messages.send(sender, "skyblock.staff.move.nothing", "player", args[1]);
                case NO_PROFILE_FOR_IT -> messages.send(sender, "skyblock.staff.move.no-profile", "player", args[1]);
                case BUSY, ON_ANOTHER_SERVER -> messages.send(sender, "skyblock.staff.move.busy");
                case NOT_NOW -> messages.send(sender, "skyblock.staff.move.not-now");
                case FAILED -> messages.send(sender, "skyblock.staff.failed");
            }
        });
    }

    private void moveAll(CommandSender sender, boolean confirmed) {
        if (!mover.skyblockRuns() || mover.skyblockTooOld()) {
            messages.send(sender, "skyblock.staff.move.not-now");
            return;
        }
        if (!confirmed) {
            messages.send(sender, "skyblock.staff.move.confirm-all");
            return;
        }
        CompletableFuture<BalanceMover.MovedAll> moving = mover.moveAll();
        if (moving == null) {
            messages.send(sender, "skyblock.staff.move.busy");
            return;
        }
        messages.send(sender, "skyblock.staff.move.started");
        answer(sender, moving, result -> messages.send(sender, "skyblock.staff.move.finished",
                "moved", String.valueOf(result.moved()), "left", String.valueOf(result.left())));
    }

    // a name from the user cache, so nothing is looked up at Mojang on the main thread; the list shows the ids
    private static UUID player(String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException name) {
            OfflinePlayer online = Bukkit.getPlayerExact(text);
            OfflinePlayer known = online != null ? online : Bukkit.getOfflinePlayerIfCached(text);
            return known == null ? null : known.getUniqueId();
        }
    }

    /**
     * {@code waiting [id] [again|close|bank]}: old balances that have left RoyalBank and are not in the Skyblock bank.
     *
     * @param open RoyalBank's bank where it is open again, or null while it is closed
     */
    public void waiting(CommandSender sender, String[] args, BankService open) {
        answer(sender, mover.waitingBalances(), all -> {
            if (args.length < 2) {
                listWaiting(sender, all, open != null);
                return;
            }
            List<WaitingBalance> matching = all.stream()
                    .filter(row -> row.id().toString().startsWith(args[1].toLowerCase(Locale.ROOT))).toList();
            if (matching.size() != 1) {
                messages.send(sender, "skyblock.staff.waiting.gone");
                return;
            }
            WaitingBalance row = matching.getFirst();
            String decision = args.length < 3 ? "" : args[2].toLowerCase(Locale.ROOT);
            boolean close = decision.equals("close");
            boolean pay = decision.equals(open == null ? "again" : "bank");
            if (!close && !pay) {
                usage(sender, open != null);
                return;
            }
            if ((close || row.asked() && !mover.worksOn(row)) && (args.length < 4 || !args[3].equalsIgnoreCase("confirm"))) {
                String again = "/royalbankadmin waiting " + row.shortId() + " " + decision + " confirm";
                if (close) {
                    messages.send(sender, "skyblock.staff.waiting.confirm-close", "command", again,
                            "amount", mover.amount(row.amount()), "player", row.playerName());
                } else {
                    messages.send(sender, "skyblock.staff.waiting.confirm-pay", "command", again,
                            "amount", mover.amount(row.amount()), "player", row.playerName(),
                            "profile", String.valueOf(row.profile()));
                }
                return;
            }
            answer(sender, close ? mover.close(row, sender.getName()) : open == null ? mover.again(row, sender.getName())
                    : mover.giveBack(row, sender.getName(), open), outcome -> decided(sender, outcome));
        });
    }

    private void listWaiting(CommandSender sender, List<WaitingBalance> all, boolean open) {
        if (all.isEmpty()) {
            messages.send(sender, "skyblock.staff.waiting.empty");
            return;
        }
        messages.send(sender, "skyblock.staff.waiting.header", "count", String.valueOf(all.size()));
        for (WaitingBalance row : all) {
            messages.send(sender, "skyblock.staff.waiting.line", "id", row.shortId(), "player", row.playerName(),
                    "amount", mover.amount(row.amount()), "profile", row.profile() == null ? "-" : row.profile().toString());
            if (row.asked()) {
                messages.send(sender, "skyblock.staff.waiting.line-asked");
            }
        }
        usage(sender, open);
    }

    private void usage(CommandSender sender, boolean open) {
        messages.send(sender, open ? "skyblock.staff.waiting.usage-open" : "skyblock.staff.waiting.usage");
    }

    private void payments(CommandSender sender, String[] args) {
        answer(sender, mover.payments(), all -> {
            if (args.length < 2) {
                listPayments(sender, all);
                return;
            }
            List<Payment> matching = all.stream()
                    .filter(payment -> payment.id().toString().startsWith(args[1].toLowerCase(Locale.ROOT))).toList();
            if (matching.size() != 1) {
                messages.send(sender, "admin.payments.gone");
                return;
            }
            String decision = args.length < 3 ? "" : args[2].toLowerCase(Locale.ROOT);
            if (!decision.equals("pay") && !decision.equals("close")) {
                messages.send(sender, "skyblock.staff.payments.usage");
                return;
            }
            answer(sender, mover.decide(matching.getFirst(), decision.equals("pay"), sender.getName()),
                    outcome -> decided(sender, outcome));
        });
    }

    private void listPayments(CommandSender sender, List<Payment> all) {
        if (all.isEmpty()) {
            messages.send(sender, "admin.payments.empty");
            return;
        }
        messages.send(sender, "admin.payments.header", "count", String.valueOf(all.size()));
        long now = Instant.now().getEpochSecond();
        for (Payment payment : all) {
            messages.send(sender, "skyblock.staff.payments.line",
                    "id", payment.id().toString().substring(0, 8),
                    "player", payment.playerName(),
                    "type", payment.kind().name(),
                    "amount", mover.amount(payment.amount()),
                    "minutes", String.valueOf(Math.max(0L, (now - payment.createdAt()) / 60L)),
                    "purse", mover.amount(payment.purseBefore()));
        }
        messages.send(sender, "skyblock.staff.payments.usage");
    }

    private void decided(CommandSender sender, BalanceMover.Decision decision) {
        switch (decision) {
            case DONE -> messages.send(sender, "skyblock.staff.done");
            case CHANGED -> messages.send(sender, "skyblock.staff.changed");
            case BUSY -> messages.send(sender, "skyblock.staff.move.busy");
            case RUNNING_ELSEWHERE -> messages.send(sender, "admin.payments.other-server");
            case FAILED -> messages.send(sender, "skyblock.staff.failed");
        }
    }

    private void confirmRemoval(CommandSender sender) {
        try {
            messages.send(sender, mover.confirmRemoval(sender.getName()) ? "skyblock.staff.removal-confirmed"
                    : "skyblock.staff.removal-refused");
        } catch (IOException exception) {
            logger.log(Level.SEVERE, "Could not write down that RoyalSkyblock was removed", exception);
            messages.send(sender, "skyblock.staff.failed");
        }
    }

    private <T> void answer(CommandSender sender, CompletableFuture<T> result, Consumer<T> then) {
        result.whenCompleteAsync((value, failure) -> {
            if (failure != null) {
                logger.log(Level.WARNING, "A RoyalBank staff command failed", failure);
                messages.send(sender, "skyblock.staff.failed");
            } else {
                then.accept(value);
            }
        }, mover.mainThread());
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("royalbank.admin")) {
            return List.of();
        }
        boolean own = command.getName().equalsIgnoreCase("royalbankadmin");
        if (!own && (args.length < 2 || !args[0].equalsIgnoreCase("admin"))) {
            return args.length == 1 ? filter(List.of("admin"), args[0]) : List.of();
        }
        String[] rest = own ? args : Arrays.copyOfRange(args, 1, args.length);
        if (rest.length == 1) {
            return filter(SUBCOMMANDS, rest[0]);
        }
        if (rest.length == 2 && rest[0].equalsIgnoreCase("move")) {
            return null;   // player names
        }
        if (rest.length == 3 && rest[0].equalsIgnoreCase("waiting")) {
            return filter(List.of("again", "close"), rest[2]);
        }
        if (rest.length == 3 && rest[0].equalsIgnoreCase("payments")) {
            return filter(List.of("pay", "close"), rest[2]);
        }
        return List.of();
    }

    private static List<String> filter(List<String> options, String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        return options.stream().filter(option -> option.startsWith(lower)).toList();
    }
}
