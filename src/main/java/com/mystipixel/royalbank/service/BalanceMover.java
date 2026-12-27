package com.mystipixel.royalbank.service;

import com.mystipixel.royalbank.data.BankDatabase;
import com.mystipixel.royalbank.data.Payment;
import com.mystipixel.royalbank.data.WaitingBalance;
import com.mystipixel.royalbank.data.WaitingBalances;
import com.mystipixel.royalbank.hooks.SkyblockBank;
import com.mystipixel.royalbank.message.MessageManager;
import com.mystipixel.royalcommon.profile.ProfileAnswer;
import com.mystipixel.royalcommon.profile.ProfileKey;
import com.mystipixel.royalcommon.profile.ProfileListener;
import com.mystipixel.royalcommon.profile.ProfileRows;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.SkyblockProfile;
import com.mystipixel.royalcommon.storage.DbExecutor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleFunction;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * RoyalBank next to RoyalSkyblock. RoyalSkyblock has a bank of its own with an account per profile, so RoyalBank's is
 * closed there, and each player's old balance goes to the Skyblock bank of their oldest own profile that is not
 * Ironman, the next time they are on it. {@link ProfileScope} decides whether RoyalSkyblock is here, who moves old
 * balances and to which profile; {@link WaitingBalances} holds the money in between.
 *
 * <p>Main thread, unless a method says otherwise.
 */
public final class BalanceMover implements ProfileListener {

    // an open bank says so every 10 seconds (since 2026.52.1), a closed one doesn't
    private static final long OPEN_BANK_SECONDS = 120L;
    private static final long PAYMENT_SERVER_GONE_SECONDS = 600L;
    private static final long ANSWER_TIMEOUT_SECONDS = 30L;
    private static final long UNCLEAR_AFTER_MILLIS = TimeUnit.MINUTES.toMillis(10);
    private static final int MAX_LISTED = 100_000;

    /** What the player is told; more than one can apply. */
    private static final class News {
        double paid;
        double full;
        double noProfile;
        double elsewhere;
        String profileName;
    }

    /** @param old accounts with money still in them; @param waiting money on its way */
    public record Totals(WaitingBalances.Total old, WaitingBalances.Total waiting) {
    }

    /** @param moved accounts emptied; @param left accounts that keep their money for now */
    public record MovedAll(int moved, int left) {
    }

    public enum Decision { DONE, CHANGED, BUSY, RUNNING_ELSEWHERE, FAILED }

    private final BankDatabase database;
    private final WaitingBalances balances;
    private final SkyblockBank bank;
    private final DbExecutor db;
    private final MessageManager messages;
    private final Logger logger;
    private final String server;
    private final DoubleFunction<String> money;
    private final ProfileScope scope;

    // players whose waiting money is being worked on
    private final Set<UUID> busy = new HashSet<>();
    // since when RoyalSkyblock gives no answer about a payment, and whether staff know
    private final Map<UUID, Long> unclearSince = new HashMap<>();
    private final Set<UUID> unclearTold = new HashSet<>();
    private final Set<UUID> byStaff = ConcurrentHashMap.newKeySet();
    private boolean movingAll;

    public BalanceMover(BankDatabase database, SkyblockBank bank, DbExecutor db, MessageManager messages, Logger logger,
                        String server, DoubleFunction<String> money, ProfileScope.Builder builder) {
        this.database = database;
        this.balances = new WaitingBalances(database, server);
        this.bank = bank;
        this.db = db;
        this.messages = messages;
        this.logger = logger;
        this.server = server;
        this.money = money;
        this.scope = builder.rows(balances, database.tx(), db, "royalbank", server).listener(this).build();
        balances.gate(this::mayLeave);
    }

    /** See {@link ProfileScope#start}. Once the tables exist, before anybody can use the bank. */
    public void start() throws SQLException, IOException {
        scope.start();
    }

    public void stop() {
        scope.stop();
    }

    /** Whether RoyalBank's own bank is open here: there is no RoyalSkyblock, and there wasn't, or it was removed for good. */
    public boolean bankIsOpen() {
        return scope.isPerPlayer();
    }

    /** RoyalSkyblock runs, rather than being switched off or missing. */
    public boolean skyblockRuns() {
        return scope.skyblock().state() == Skyblock.State.RUNNING;
    }

    /** Whether RoyalSkyblock runs but has to be updated before it can take old balances. */
    public boolean skyblockTooOld() {
        return scope.skyblock().state() == Skyblock.State.TOO_OLD || skyblockRuns() && !bank.canTake();
    }

    /** Tells other servers on the database, once a day, that this one still has its bank open. */
    public void stillOpen() {
        scope.now(new UUID(0L, 0L));
    }

    // Database thread, inside the transaction that is about to empty an account.
    private void mayLeave(Connection connection, UUID player) throws SQLException {
        if (!bank.canTake()) {
            throw new ProfileRows.NotYetException("this RoyalSkyblock can't take balances");
        }
        if (!byStaff.contains(player) && database.otherServerSeenWithin(connection, server, OPEN_BANK_SECONDS)) {
            throw new ProfileRows.NotYetException("the bank of another server on this database is still open");
        }
    }

    // --- paying what waits ---

    /**
     * Every minute: a full bank may have room again, RoyalSkyblock may answer again, and staff on another server may
     * have moved something.
     */
    public void retry() {
        for (UUID player : scope.skyblock().online()) {
            scope.now(player);   // asking makes the helper try a move again that had to wait
        }
        db.submit("look for waiting balances", balances::players).thenAcceptAsync(players -> {
            Set<UUID> online = new HashSet<>(scope.skyblock().online());
            for (UUID player : players) {
                if (online.contains(player) && scope.now(player).ready()) {
                    work(player, false);
                }
            }
        }, db.mainThread());
    }

    @Override
    public void loaded(ProfileKey key, boolean join) {
        if (key.scope() != null) {
            work(key.player(), true);
        }
    }

    @Override
    public void oldDataWaits(UUID player) {
        Player online = Bukkit.getPlayer(player);
        if (online != null) {
            messages.send(online, "skyblock.no-profile-yet");
        }
    }

    private void work(UUID player, boolean tell) {
        if (!busy.add(player)) {
            return;   // the next round picks up what this one misses
        }
        News news = new News();
        db.submit("read waiting balances of " + player, () -> balances.of(player))
                .thenComposeAsync(rows -> pay(player, rows, news), db.mainThread())
                .whenCompleteAsync((nothing, failure) -> {
                    busy.remove(player);
                    if (failure != null) {
                        logger.log(Level.WARNING, "Could not pay the old balance of " + player + " into their Skyblock bank"
                                + " yet; it is safe and tried again", failure);
                    }
                    tell(player, news, tell);
                }, db.mainThread());
    }

    private CompletableFuture<Void> pay(UUID player, List<WaitingBalance> rows, News news) {
        if (rows.isEmpty()) {
            return done(null);
        }
        ProfileAnswer now = scope.now(player);
        if (!now.ready() || now.key().scope() == null) {
            return done(null);
        }
        UUID active = UUID.fromString(now.key().scope());
        return scope.skyblock().profilesOf(player).orTimeout(ANSWER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .thenComposeAsync(list -> {
                    if (list.isEmpty()) {
                        throw new IllegalStateException("RoyalSkyblock knows no profiles of " + player);
                    }
                    return payEach(player, active, rows.iterator(), list, news);
                }, db.mainThread());
    }

    private CompletableFuture<Void> payEach(UUID player, UUID active, Iterator<WaitingBalance> rows,
                                            List<SkyblockProfile> profiles, News news) {
        if (!rows.hasNext()) {
            return done(null);
        }
        return payOne(player, active, rows.next(), profiles, news)
                .thenComposeAsync(nothing -> payEach(player, active, rows, profiles, news), db.mainThread());
    }

    private CompletableFuture<Void> payOne(UUID player, UUID active, WaitingBalance row, List<SkyblockProfile> profiles,
                                           News news) {
        boolean ours = row.server().equals(server);
        if (row.asked()) {
            // Only the RoyalSkyblock that was asked can say what became of it. What it says about a profile that is not in
            // use, not the player's any more or gone is final all the same.
            if (ours || active.equals(row.profile())) {
                return ask(row, news);
            }
            leftToStaff(row);
            return done(null);
        }
        SkyblockProfile goal = profiles.stream().filter(profile -> profile.id().equals(row.profile())).findFirst().orElse(null);
        if (goal == null && row.profile() != null && !ours) {
            // it may belong to another RoyalSkyblock whose server shares RoyalBank's database
            leftToStaff(row);
            return done(null);
        }
        if (goal != null && canTake(player, goal)) {
            if (goal.id().equals(active)) {
                return ask(row, news);
            }
            news.elsewhere += row.amount();
            news.profileName = goal.name();
            return done(null);
        }
        SkyblockProfile target = choose(player, profiles);
        if (target == null) {
            news.noProfile += row.amount();
            return done(null);
        }
        return db.submit("give a waiting balance of " + player + " a profile", () -> balances.assign(row, target.id()))
                .thenComposeAsync(assigned -> {
                    WaitingBalance now = new WaitingBalance(row.id(), player, row.playerName(), target.id(), row.amount(),
                            row.reference(), false, server, row.createdAt());
                    return assigned ? payOne(player, active, now, profiles, news) : done(null);
                }, db.mainThread());
    }

    // the same choice ProfileScope makes: the oldest profile they own that is not Ironman
    private static SkyblockProfile choose(UUID player, List<SkyblockProfile> profiles) {
        return profiles.stream().filter(profile -> canTake(player, profile)).findFirst().orElse(null);
    }

    // asked every time: a coop can have been handed to somebody else since
    private static boolean canTake(UUID player, SkyblockProfile profile) {
        return player.equals(profile.owner()) && !profile.ironman();
    }

    private void leftToStaff(WaitingBalance row) {
        if (unclearTold.add(row.id())) {
            logger.warning(row.playerName() + "'s old balance of " + money.apply(row.amount()) + " waits for server "
                    + row.server() + " to go on with it. If that server is gone: /royalbankadmin waiting " + row.shortId() + " again");
        }
    }

    private CompletableFuture<Void> ask(WaitingBalance row, News news) {
        return db.submit("about to pay a waiting balance", () -> balances.ask(row)).thenComposeAsync(saved -> {
            if (!saved) {
                return done(null);
            }
            return bank.pay(row.player(), row.profile(), row.amount(), row.reference())
                    .completeOnTimeout(-1.0, ANSWER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .thenComposeAsync(credited -> {
                        if (credited < 0.0) {
                            unclear(row);
                            return done(null);
                        }
                        unclearSince.remove(row.id());
                        return db.submit("a waiting balance is paid", () -> balances.answered(row, credited))
                                .thenAcceptAsync(left -> paid(row, credited, left, news), db.mainThread());
                    }, db.mainThread());
        }, db.mainThread());
    }

    private void paid(WaitingBalance row, double credited, double left, News news) {
        if (left < 0.0) {
            return;   // another server wrote the answer down first, and says so
        }
        if (credited > 0.0) {
            news.paid += credited;
            logger.info("Paid " + money.apply(credited) + " of " + row.playerName() + "'s (" + row.player()
                    + ") old balance into their Skyblock bank, profile " + row.profile()
                    + (left > 0.0 ? "; " + money.apply(left) + " did not fit and waits" : "") + ".");
        }
        news.full += left >= 1.0 ? left : 0.0;
    }

    private void unclear(WaitingBalance row) {
        long now = System.currentTimeMillis();
        long since = unclearSince.computeIfAbsent(row.id(), id -> now);
        if (now - since >= UNCLEAR_AFTER_MILLIS && unclearTold.add(row.id())) {
            logger.severe("RoyalSkyblock has given no answer about " + row.playerName() + "'s old balance of "
                    + money.apply(row.amount()) + " (" + row.shortId() + ") for some time. Is its bank switched off, or its"
                    + " database away? The money is safe and it is asked again, but have a look.");
        }
    }

    private void tell(UUID id, News news, boolean everything) {
        Player player = Bukkit.getPlayer(id);
        if (player == null) {
            return;
        }
        if (news.paid > 0.0) {
            messages.send(player, "skyblock.paid", "amount", money.apply(news.paid));
        }
        if (news.full > 0.0 && (everything || news.paid > 0.0)) {
            messages.send(player, "skyblock.bank-full", "amount", money.apply(news.full));
        }
        if (!everything) {
            return;
        }
        if (news.noProfile > 0.0) {
            messages.send(player, "skyblock.no-profile-yet");
        }
        if (news.elsewhere > 0.0 && news.profileName != null) {
            messages.send(player, "skyblock.other-profile", "amount", money.apply(news.elsewhere), "profile", news.profileName);
        }
    }

    // --- staff ---

    public Executor mainThread() {
        return db.mainThread();
    }

    public String amount(double sum) {
        return money.apply(sum);
    }

    public CompletableFuture<Totals> totals() {
        return db.submit("count old balances", () -> new Totals(balances.oldTotal(), balances.waitingTotal()));
    }

    public CompletableFuture<List<WaitingBalances.OldBalance>> oldBalances(int limit, int offset) {
        return db.submit("list old balances", () -> balances.oldBalances(limit, offset));
    }

    public CompletableFuture<List<WaitingBalance>> waitingBalances() {
        return db.submit("list waiting balances", balances::all);
    }

    /** The profile is chosen by the same rule as without staff, so never an Ironman one. */
    public CompletableFuture<ProfileScope.Outcome> move(UUID player) {
        if (!skyblockRuns() || !bank.canTake()) {
            return done(ProfileScope.Outcome.NOT_NOW);
        }
        byStaff.add(player);
        return scope.moveOldData(player).whenComplete((outcome, failure) -> byStaff.remove(player));
    }

    /** Null when it is running already. */
    public CompletableFuture<MovedAll> moveAll() {
        if (movingAll) {
            return null;
        }
        movingAll = true;
        return db.submit("list old balances", () -> balances.oldBalances(MAX_LISTED, 0))
                .thenComposeAsync(list -> moveNext(list.iterator(), new ArrayList<>()), db.mainThread())
                .thenApplyAsync(outcomes -> {
                    int moved = (int) outcomes.stream().filter(outcome -> outcome == ProfileScope.Outcome.MOVED).count();
                    return new MovedAll(moved, outcomes.size() - moved);
                }, db.mainThread())
                .whenComplete((result, failure) -> movingAll = false);
    }

    private CompletableFuture<List<ProfileScope.Outcome>> moveNext(Iterator<WaitingBalances.OldBalance> left,
                                                                   List<ProfileScope.Outcome> outcomes) {
        if (!left.hasNext()) {
            return done(outcomes);
        }
        return move(left.next().player()).thenComposeAsync(outcome -> {
            outcomes.add(outcome);
            return moveNext(left, outcomes);
        }, db.mainThread());
    }

    /** Nothing of it is owed any more. */
    public CompletableFuture<Decision> close(WaitingBalance seen, String staff) {
        return decide(seen, "closed without paying", staff, () -> balances.close(seen));
    }

    /** Whether this server is the one that goes on with it. */
    public boolean worksOn(WaitingBalance row) {
        return row.server().equals(server);
    }

    /** For money whose server is gone: this one goes on with it. */
    public CompletableFuture<Decision> again(WaitingBalance seen, String staff) {
        return decide(seen, "taken over by this server", staff, () -> balances.takeOver(seen)).thenApply(decision -> {
            if (decision == Decision.DONE && scope.now(seen.player()).ready()) {
                work(seen.player(), true);
            }
            return decision;
        });
    }

    /** With RoyalSkyblock gone for good: back into the RoyalBank account. */
    public CompletableFuture<Decision> giveBack(WaitingBalance seen, String staff, BankService open) {
        return busy.contains(seen.player()) ? done(Decision.BUSY)
                : decided(open.returnWaiting(balances, seen, staff), seen, "put back into the bank", staff);
    }

    private CompletableFuture<Decision> decide(WaitingBalance seen, String what, String staff, Callable<Boolean> work) {
        return busy.contains(seen.player()) ? done(Decision.BUSY)
                : decided(db.submit("staff decide about a waiting balance", work), seen, what, staff);
    }

    private CompletableFuture<Decision> decided(CompletableFuture<Boolean> answer, WaitingBalance seen, String what,
                                                String staff) {
        return answer.handleAsync((changed, failure) -> {
            if (failure != null) {
                return Decision.FAILED;
            }
            if (changed) {
                logger.info(staff + ": " + seen.playerName() + "'s old balance of " + money.apply(seen.amount()) + " ("
                        + seen.player() + ", " + seen.id() + ") " + what + ".");
            }
            return changed ? Decision.DONE : Decision.CHANGED;
        }, db.mainThread());
    }

    /** Payments between purse and bank from before RoyalSkyblock that were never finished. */
    public CompletableFuture<List<Payment>> payments() {
        return db.submit("list unfinished payments", database::openPayments);
    }

    /** @param pay the money is missing: it goes to the player's Skyblock bank. Otherwise nothing is missing. */
    public CompletableFuture<Decision> decide(Payment payment, boolean pay, String staff) {
        return db.submit("staff decide about a payment", () -> {
            if (payment.state().running() && !payment.server().equals(server)
                    && database.serverSeenWithin(payment.server(), PAYMENT_SERVER_GONE_SECONDS)) {
                return Decision.RUNNING_ELSEWHERE;
            }
            return (pay ? balances.fromPayment(payment) : database.decidePaymentClosed(payment)) ? Decision.DONE : Decision.CHANGED;
        }).handleAsync((decision, failure) -> {
            if (failure != null) {
                return Decision.FAILED;
            }
            if (decision == Decision.DONE) {
                logger.info(staff + (pay ? " sent to the Skyblock bank: " : " closed: ") + money.apply(payment.amount()) + " of "
                        + payment.playerName() + " (" + payment.player() + ", payment " + payment.id() + ").");
                if (pay && scope.now(payment.player()).ready()) {
                    work(payment.player(), true);
                }
            }
            return decision;
        }, db.mainThread());
    }

    /** False when RoyalSkyblock is still on the server. */
    public boolean confirmRemoval(String staff) throws IOException {
        return scope.confirmRemoval(staff);
    }

    private static <T> CompletableFuture<T> done(T value) {
        return CompletableFuture.completedFuture(value);
    }
}
