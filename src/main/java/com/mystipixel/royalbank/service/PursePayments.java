package com.mystipixel.royalbank.service;

import com.mystipixel.royalbank.data.BankAccount;
import com.mystipixel.royalbank.data.BankDatabase;
import com.mystipixel.royalbank.data.Payment;
import com.mystipixel.royalbank.hooks.VaultHook;
import com.mystipixel.royalcommon.storage.DbExecutor;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Moves money between purses and accounts. The purse belongs to another plugin and cannot take part in a
 * database transaction, so every payment is recorded in bank_payments before its first side changes and
 * removed in the same transaction as, or right after, its second. What the database does not answer is
 * tried again; what a stopped server left behind is compared with the purse at the next start.
 *
 * <p>Main thread only. A purse call that throws may or may not have moved the money, so it is never repeated:
 * the record stays for staff (/bank admin payments).
 */
final class PursePayments {

    /** Runs database work; blocking for the synchronous API. */
    interface Db {
        <T> CompletableFuture<T> run(boolean blocking, String label, Callable<T> work);
    }

    /** A payment out of a purse that has been taken but is not in the account yet. */
    record Charge(Payment payment, Economy economy, Player player, String operation, boolean blocking) {
    }

    /**
     * How a charge ended.
     *
     * @param saved the account has it; result is then what the rule returned
     * @param result also the rule's when it turned the money down; null when the database failed
     * @param refunded for a charge that was not saved: whether the purse has its money back
     * @param earlierUpgrade not saved because an earlier upgrade of the account may still be taken back
     */
    record Settled<R>(boolean saved, BankAccount account, R result, boolean refunded, boolean earlierUpgrade) {

        Settled(boolean saved, BankAccount account, R result, boolean refunded) {
            this(saved, account, result, refunded, false);
        }
    }

    /** Paid says whether the purse took the money; empty when that is not known. */
    record Payout(Optional<Boolean> paid, String error) {
    }

    // step: one attempt, blocking or not; empty when the database did not answer
    private record Retry(UUID player, Function<Boolean, CompletableFuture<Optional<OperationResult>>> step) {
    }

    // a payment this young may still be running on another server
    private static final long LISTED_AFTER_SECONDS = 60L;
    // for this long after it was last seen, a server may come back to its own payments
    private static final long SERVER_GONE_AFTER_SECONDS = 600L;
    private static final int SHARED_DAYS = 7;
    // a payment that a stopping server interrupted started no longer than this before the stop
    private static final long INTERRUPTED_WITHIN_SECONDS = 3L;

    private final BankDatabase database;
    private final VaultHook vault;
    private final Db db;
    private final Logger logger;
    private final Function<Double, String> money;
    private final BiConsumer<Player, OperationResult> tell;
    private final String run = UUID.randomUUID().toString();
    private String server = "server";
    private boolean seen;
    private boolean beating;
    private boolean sameIdElsewhere;
    private final Map<UUID, Retry> retries = new LinkedHashMap<>();
    private int waitingForStaff;

    PursePayments(BankDatabase database, VaultHook vault, Db db, Logger logger, Function<Double, String> money,
                  BiConsumer<Player, OperationResult> tell) {
        this.database = database;
        this.vault = vault;
        this.db = db;
        this.logger = logger;
        this.money = money;
        this.tell = tell;
    }

    Payment payment(Payment.Kind kind, UUID account, Player player, double amount, Economy economy) {
        return new Payment(UUID.randomUUID(), server, account, player.getUniqueId(), player.getName(), kind, Payment.State.OPEN,
                amount, economy.getBalance(player), economyName(economy), Instant.now().getEpochSecond());
    }

    private static String economyName(Economy economy) {
        return String.valueOf(economy.getName());
    }

    /** Records the charge, then takes it from the purse. Empty when that worked, otherwise the player's answer. */
    CompletableFuture<Optional<OperationResult>> take(Charge charge, OperationResult tooPoor,
                                                      Function<String, OperationResult> refused) {
        Payment payment = charge.payment();
        return db.run(charge.blocking(), "record " + describe(payment), () -> {
            database.openPayment(payment);
            return true;
        }).handle((opened, failure) -> {
            if (failure != null) {
                // the row may be there all the same, but no money moved
                close(payment);
                return Optional.of(OperationResult.fail("account.unavailable"));
            }
            if (!charge.player().isOnline()) {
                close(payment);
                return Optional.of(OperationResult.fail("account.unavailable"));
            }
            // an item-only upgrade costs nothing, and some economies reject a zero amount
            if (payment.amount() <= 0.0) {
                return Optional.empty();
            }
            // the purse may have changed since the caller looked, and some economies take what is not there
            boolean enough;
            try {
                enough = charge.economy().has(charge.player(), payment.amount());
            } catch (RuntimeException | LinkageError e) {
                close(payment);
                logger.log(Level.SEVERE, "The economy plugin failed; nothing was taken for the " + describe(payment), e);
                return Optional.of(refused.apply(String.valueOf(e.getMessage())));
            }
            if (!enough) {
                close(payment);
                return Optional.of(tooPoor);
            }
            EconomyResponse response;
            try {
                response = Objects.requireNonNull(charge.economy().withdrawPlayer(charge.player(), payment.amount()), "no response");
            } catch (RuntimeException | LinkageError e) {
                hold(payment, "the economy plugin failed while taking it from the purse", e);
                return Optional.of(OperationResult.fail("payment.held", "amount", money.apply(payment.amount())));
            }
            if (!response.transactionSuccess()) {
                close(payment);
                return Optional.of(refused.apply(String.valueOf(response.errorMessage)));
            }
            return Optional.empty();
        });
    }

    /**
     * Puts a taken charge into the account as rule decides, or back into the purse when it cannot be saved. then
     * gives the player's answer. When the database does not even say whether it was saved, the player is told to
     * wait and then runs once the answer is known.
     */
    <R> CompletableFuture<OperationResult> settle(Charge charge, BankDatabase.NewAccount key, BankDatabase.CoopRule<R> rule,
                                                  Function<Settled<R>, CompletableFuture<OperationResult>> then) {
        Payment payment = charge.payment();
        // the last decision is the one that was saved, if any was
        AtomicReference<BankDatabase.Change<R>> decided = new AtomicReference<>();
        return db.run(charge.blocking(), "settle " + describe(payment), () -> database.settlePayment(payment.id(), key,
                (current, depositors, nextSeq) -> {
                    BankDatabase.Change<R> change = rule.decide(current, depositors, nextSeq);
                    decided.set(change);
                    return change;
                })).handle((settlement, failure) -> {
            if (failure != null) {
                return orLater(payment, charge.blocking(), blocking -> giveUp(charge, key, decided, then, blocking));
            }
            if (!settlement.open()) {
                return CompletableFuture.completedFuture(closedElsewhere(payment));
            }
            if (settlement.change().written()) {
                return then.apply(new Settled<>(true, settlement.account(), settlement.change().result(), false));
            }
            return then.apply(new Settled<>(false, settlement.account(), settlement.change().result(), refund(charge),
                    settlement.change().result() == null));
        }).thenCompose(result -> result);
    }

    // the settlement failed: find out whether it was saved all the same, and refund the purse if not
    private <R> CompletableFuture<Optional<OperationResult>> giveUp(Charge charge, BankDatabase.NewAccount key,
            AtomicReference<BankDatabase.Change<R>> decided, Function<Settled<R>, CompletableFuture<OperationResult>> then, boolean blocking) {
        Payment payment = charge.payment();
        return db.run(blocking, "cancel " + describe(payment), () -> database.<R>cancelPayment(payment.id(), key))
                .handle((settlement, failure) -> {
                    if (failure != null) {
                        return CompletableFuture.completedFuture(Optional.<OperationResult>empty());
                    }
                    CompletableFuture<OperationResult> answer;
                    if (settlement.byStaff()) {
                        answer = CompletableFuture.completedFuture(closedElsewhere(payment));
                    } else if (settlement.open()) {
                        answer = then.apply(new Settled<>(false, settlement.account(), null, refund(charge)));
                    } else if (decided.get() != null && decided.get().written()) {
                        answer = then.apply(new Settled<>(true, settlement.account(), decided.get().result(), false));
                    } else {
                        answer = CompletableFuture.completedFuture(closedElsewhere(payment));
                    }
                    return answer.thenApply(Optional::of);
                }).thenCompose(result -> result);
    }

    // staff closed it while it was waiting for the database
    private OperationResult closedElsewhere(Payment payment) {
        logger.warning("The " + describe(payment) + " was closed by staff before it was finished; nothing more is done with it.");
        return OperationResult.fail("payment.held", "amount", money.apply(payment.amount()));
    }

    /** Gives a payment marked REFUND back to the purse. False when the purse did not take it. */
    boolean refund(Charge charge) {
        Payment payment = charge.payment();
        Payout payout = pay(payment, charge.economy(), charge.player());
        if (payout.paid().isPresent() && !payout.paid().get()) {
            logger.severe("RoyalBank: could not refund the " + describe(payment) + " after its " + charge.operation()
                    + " was not saved. Vault: " + payout.error() + ". See /bank admin payments.");
            leaveToStaff(payment, Payment.State.OWED);
        }
        return payout.paid().orElse(false);
    }

    /** Pays the recorded amount into the purse, once, and removes the record when the purse took it. */
    Payout pay(Payment payment, Economy economy, Player player) {
        if (payment.amount() <= 0.0) {
            close(payment);
            return new Payout(Optional.of(true), null);
        }
        EconomyResponse response;
        try {
            response = Objects.requireNonNull(economy.depositPlayer(player, payment.amount()), "no response");
        } catch (RuntimeException | LinkageError e) {
            hold(payment, "the economy plugin failed while paying it to the purse", e);
            return new Payout(Optional.empty(), String.valueOf(e.getMessage()));
        }
        if (response.transactionSuccess()) {
            close(payment);
            return new Payout(Optional.of(true), null);
        }
        return new Payout(Optional.of(false), String.valueOf(response.errorMessage));
    }

    /**
     * Undoes a payout that did not reach the purse: rule puts the money back into the account. onReturned runs
     * when that was saved. A payment that is no longer recorded was never saved or is back already.
     */
    CompletableFuture<OperationResult> takeBack(Payment payment, BankDatabase.NewAccount key, BankDatabase.CoopRule<Boolean> rule,
                                                boolean blockFirst, Consumer<BankAccount> onReturned,
                                                OperationResult returned, OperationResult refused) {
        return orLater(payment, blockFirst, blocking -> db.run(blocking, "put back " + describe(payment),
                () -> database.settlePayment(payment.id(), key, rule)).handle((settlement, failure) -> {
            if (failure != null) {
                return Optional.empty();
            }
            if (settlement.byStaff()) {
                return Optional.of(closedElsewhere(payment));
            }
            if (settlement.open() && !settlement.change().written()) {
                logger.severe("RoyalBank: the " + describe(payment) + " did not reach the purse and could not be put back."
                        + " See /bank admin payments.");
                leaveToStaff(payment, Payment.State.HELD);
                return Optional.of(refused);
            }
            onReturned.accept(settlement.account());
            return Optional.of(returned);
        }));
    }

    /**
     * Takes back a saved upgrade whose items are gone: rule reverses it, then the purse is refunded. undone gets
     * nothing when the rule turned it down, and otherwise whether the purse has its money.
     */
    CompletableFuture<OperationResult> undoUpgrade(Charge charge, BankDatabase.NewAccount key, BankDatabase.Rule<Boolean> rule,
                                                   BiFunction<BankAccount, Optional<Boolean>, OperationResult> undone) {
        Payment payment = charge.payment();
        return orLater(payment, charge.blocking(), blocking -> db.run(blocking, "undo " + describe(payment),
                () -> database.undoUpgrade(payment.id(), key, rule)).handle((settlement, failure) -> {
            if (failure != null) {
                return CompletableFuture.completedFuture(Optional.<OperationResult>empty());
            }
            if (!settlement.open()) {
                return CompletableFuture.completedFuture(Optional.of(closedElsewhere(payment)));
            }
            boolean refused = settlement.change() != null && !settlement.change().written();
            if (refused) {
                waitingForStaff++;
            }
            return CompletableFuture.completedFuture(Optional.of(undone.apply(settlement.account(),
                    refused ? Optional.empty() : Optional.of(refund(charge)))));
        }).thenCompose(result -> result));
    }

    /** The items of a saved upgrade are taken, so it cannot be taken back any more. */
    void itemsTaken(Charge charge) {
        if (charge.payment().levelTo() > 0) {
            close(charge.payment());
        }
    }

    // runs step now; without an answer from the database it is repeated by retry() and the player is told to wait
    private CompletableFuture<OperationResult> orLater(Payment payment, boolean blocking,
                                                       Function<Boolean, CompletableFuture<Optional<OperationResult>>> step) {
        return step.apply(blocking).thenApply(answer -> answer.orElseGet(() -> {
            retries.put(payment.id(), new Retry(payment.player(), step));
            logger.warning("The database did not answer for the " + describe(payment) + "; trying again until it does.");
            return OperationResult.fail("payment.pending", "amount", money.apply(payment.amount()));
        }));
    }

    private void close(Payment payment) {
        keepTrying(payment, () -> db.run(false, "close " + describe(payment), () -> database.closePayment(payment.id())));
    }

    private void keepTrying(Payment payment, Supplier<CompletableFuture<Boolean>> work) {
        Function<Boolean, CompletableFuture<Optional<OperationResult>>> step = blocking -> work.get()
                .handle((done, failure) -> failure == null ? Optional.of(OperationResult.silent()) : Optional.empty());
        step.apply(false).thenAccept(answer -> {
            if (answer.isEmpty()) {
                retries.put(payment.id(), new Retry(payment.player(), step));
            }
        });
    }

    // marked, so that no later start decides about it from a purse that has changed since
    private void leaveToStaff(Payment payment, Payment.State state) {
        waitingForStaff++;
        keepTrying(payment, () -> db.run(false, "mark " + describe(payment) + " as " + state, () -> {
            database.markPayment(payment.id(), state);
            return true;
        }));
    }

    private void hold(Payment payment, String why, Throwable cause) {
        leaveToStaff(payment, Payment.State.HELD);
        logger.log(Level.SEVERE, "RoyalBank: the " + describe(payment) + " is on hold: " + why
                + ", so it is not known whether the purse changed. See /bank admin payments.", cause);
    }

    /** Another attempt at everything the database did not answer; every few seconds and once at shutdown. */
    void retry() {
        List<Map.Entry<UUID, Retry>> due = List.copyOf(new LinkedHashMap<>(retries).entrySet());
        retries.clear();
        for (Map.Entry<UUID, Retry> entry : due) {
            Retry retry = entry.getValue();
            retry.step().apply(false).whenComplete((answer, failure) -> {
                if (failure != null) {
                    logger.log(Level.SEVERE, "RoyalBank: payment " + entry.getKey() + " could not be finished."
                            + " See /bank admin payments.", failure);
                } else if (answer.isEmpty()) {
                    retries.put(entry.getKey(), retry);
                } else {
                    Player player = Bukkit.getPlayer(retry.player());
                    if (player != null) {
                        tell.accept(player, answer.get());
                    }
                }
            });
        }
    }

    /** At shutdown, when the last attempts are over. */
    void logUnanswered() {
        if (!retries.isEmpty()) {
            logger.severe("RoyalBank: the database did not answer for " + retries.size() + " payment(s) of players "
                    + retries.values().stream().map(retry -> retry.player().toString()).distinct().toList()
                    + ". Those that are recorded are looked at after the next start: /bank admin payments");
        }
    }

    boolean hasRetries() {
        return !retries.isEmpty();
    }

    // --- payments a stopped server left behind

    private record LeftBehind(List<Payment> payments, boolean shared) {
    }

    private record Seen(Payment payment, Payment.Verdict verdict) {
    }

    /**
     * Compares what this server left behind with the purses. Call it right after the start, before anyone joins
     * and changes a purse: each payment gets one look, and what that does not settle is marked for staff. later
     * runs the second half: at once on SQLite, after a while on a shared database, where a copied server id could
     * make another server's running payment look like one of ours. When other servers use the database, the purse
     * may be theirs as well and have changed there, so staff decide.
     *
     * @param aliveUntil when this server last ran, in epoch seconds. The purse may have changed after a payment
     *                   that is older than that, so it says nothing about it.
     */
    CompletableFuture<Integer> checkLeftBehind(String serverId, long aliveUntil, Executor later,
                                               Function<Payment, CompletableFuture<Boolean>> putIntoBank) {
        server = serverId;
        long now = Instant.now().getEpochSecond();
        CompletableFuture<Integer> result = new CompletableFuture<>();
        db.run(false, "read unfinished payments", () -> new LeftBehind(database.openPayments(),
                database.sharedWithOthers(serverId, SHARED_DAYS))).thenCompose(found -> {
            List<Payment> payments = found.payments();
            List<Seen> seen = payments.stream().filter(payment -> payment.server().equals(serverId))
                    .map(payment -> new Seen(payment, payment.amount() > 0.0 && (found.shared() || payment.createdAt() + INTERRUPTED_WITHIN_SECONDS < aliveUntil)
                            ? Payment.Verdict.UNCLEAR : judge(payment))).toList();
            int others = (int) payments.stream().filter(payment -> !payment.server().equals(serverId)
                    && payment.createdAt() <= now - LISTED_AFTER_SECONDS).count();
            return db.run(false, "mark unfinished payments", () -> {
                holdForStaff(seen.stream().map(Seen::payment).toList());
                return true;
            }).thenAccept(marked -> later.execute(() -> resolve(seen, putIntoBank).thenAccept(left -> {
                waitingForStaff += others + left;
                if (waitingForStaff > 0) {
                    logger.warning(waitingForStaff + " bank payment(s) were not finished when a server stopped and need"
                            + " a look: /bank admin payments");
                }
                result.complete(waitingForStaff);
            })));
        }).exceptionally(failure -> {
            logger.log(Level.SEVERE, "RoyalBank: could not look at payments left unfinished by the last stop."
                    + " They are left to staff: /bank admin payments", failure);
            leaveAllToStaff(serverId, now);
            result.complete(waitingForStaff);
            return null;
        });
        return result;
    }

    // the purses are changing by the time the database is back, so nothing can be compared any more
    private void leaveAllToStaff(String serverId, long startedAt) {
        Function<Boolean, CompletableFuture<Optional<OperationResult>>> step = blocking -> db.run(false, "mark unfinished payments", () -> {
            List<Payment> left = database.openPayments().stream()
                    .filter(payment -> payment.server().equals(serverId) && payment.createdAt() < startedAt).toList();
            holdForStaff(left);
            return left.size();
        }).handle((count, failure) -> {
            if (failure != null) {
                return Optional.empty();
            }
            waitingForStaff += count;
            return Optional.of(OperationResult.silent());
        });
        UUID id = UUID.randomUUID();
        retries.put(id, new Retry(id, step));
    }

    private static Payment held(Payment payment) {
        return !payment.state().running() ? payment
                : payment.withState(payment.state().items() ? Payment.State.ITEMS_HELD : Payment.State.HELD);
    }

    private void holdForStaff(List<Payment> payments) throws SQLException {
        for (Payment payment : payments) {
            if (payment.state().running()) {
                database.markPayment(payment, held(payment).state());
            }
        }
    }

    private Payment.Verdict judge(Payment payment) {
        try {
            Economy economy = vault.getEconomy();
            OfflinePlayer player = Bukkit.getOfflinePlayer(payment.player());
            return economy.hasAccount(player) ? payment.judge(economy.getBalance(player), economyName(economy))
                    : Payment.Verdict.UNCLEAR;
        } catch (RuntimeException | LinkageError e) {
            logger.log(Level.WARNING, "Could not read the purse of " + payment.playerName(), e);
            return Payment.Verdict.UNCLEAR;
        }
    }

    // how many are left for staff
    private CompletableFuture<Integer> resolve(List<Seen> seen, Function<Payment, CompletableFuture<Boolean>> putIntoBank) {
        CompletableFuture<Integer> left = CompletableFuture.completedFuture(0);
        for (Seen one : seen) {
            left = left.thenCompose(count -> resolve(one, putIntoBank).handle((done, failure) ->
                    failure == null && done ? count : count + 1));
        }
        return left;
    }

    private CompletableFuture<Boolean> resolve(Seen seen, Function<Payment, CompletableFuture<Boolean>> putIntoBank) {
        Payment payment = held(seen.payment());
        // whoever has our id may be the one still working on these
        return switch (sameIdElsewhere ? Payment.Verdict.UNCLEAR : seen.verdict()) {
            case UNCLEAR -> CompletableFuture.completedFuture(false);
            case NOTHING_MISSING -> db.run(false, "close " + describe(payment), () -> {
                database.closePayment(payment.id());
                return true;
            }).thenApply(closed -> {
                logger.info("The unfinished " + describe(payment) + " is closed: the purse has the money.");
                return true;
            });
            case MISSING -> putIntoBank.apply(payment).thenApply(paid -> {
                if (paid) {
                    logger.info("The unfinished " + describe(payment) + " went into the bank: the purse did not have the money.");
                }
                return true;
            });
        };
    }

    // --- staff

    /** Payments that are not finished and are not just running right now. */
    CompletableFuture<List<Payment>> unfinished() {
        long before = Instant.now().getEpochSecond() - LISTED_AFTER_SECONDS;
        return db.run(false, "read unfinished payments", database::openPayments).thenApply(payments -> {
            List<Payment> old = payments.stream()
                    .filter(payment -> (payment.createdAt() <= before || !payment.state().running()) && !retries.containsKey(payment.id())).toList();
            waitingForStaff = old.size();
            return old;
        });
    }

    int waitingForStaff() {
        return waitingForStaff;
    }

    void finishedByStaff() {
        waitingForStaff = Math.max(0, waitingForStaff - 1);
    }

    CompletableFuture<Boolean> closeByStaff(Payment payment) {
        return db.run(false, "close " + describe(payment), () -> database.decidePaymentClosed(payment));
    }

    /** Started by another server that has not handed it over to staff. */
    boolean runsElsewhere(Payment payment) {
        return payment.state().running() && !payment.server().equals(server);
    }

    /** Whether that other server may still finish it by itself. */
    CompletableFuture<Boolean> stillWorkedOn(Payment payment) {
        return !runsElsewhere(payment) ? CompletableFuture.completedFuture(false)
                : db.run(false, "look for server " + payment.server(),
                        () -> database.serverSeenWithin(payment.server(), SERVER_GONE_AFTER_SECONDS));
    }

    /** Tells the other servers on this database that this one runs. Every few seconds, from {@link #checkLeftBehind} on. */
    void beat() {
        // a database that is away is reported by whoever needs it; beats must not queue up behind it
        if (beating) {
            return;
        }
        beating = true;
        boolean first = !seen;
        db.run(false, "tell other servers that this one runs", () -> {
            try {
                return Optional.of(database.beat(server, run, first));
            } catch (SQLException e) {
                return Optional.<Boolean>empty();
            }
        }).whenComplete((alone, failure) -> {
            beating = false;
            if (failure != null || alone.isEmpty()) {
                return;
            }
            seen = true;
            if (!alone.get() && !sameIdElsewhere) {
                sameIdElsewhere = true;
                logger.severe("RoyalBank: another running server has the same server-id.txt. Stop one of them, delete that file"
                        + " from its plugins/RoyalBank folder and start it again.");
            }
        });
    }

    /** The player's purse now, for staff to compare; empty when the economy cannot say. */
    Optional<Double> purse(Payment payment) {
        try {
            OfflinePlayer player = Bukkit.getOfflinePlayer(payment.player());
            return Optional.of(vault.getEconomy().getBalance(player));
        } catch (RuntimeException | LinkageError e) {
            return Optional.empty();
        }
    }

    String describe(Payment payment) {
        return payment.kind().name().toLowerCase(Locale.ROOT).replace('_', ' ') + " of " + money.apply(payment.amount())
                + " for " + payment.playerName() + " (" + payment.player() + ", payment " + payment.id().toString().substring(0, 8) + ")";
    }
}
