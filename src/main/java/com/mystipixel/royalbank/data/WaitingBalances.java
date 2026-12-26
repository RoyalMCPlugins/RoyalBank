package com.mystipixel.royalbank.data;

import com.mystipixel.royalcommon.profile.ProfileKey;
import com.mystipixel.royalcommon.profile.ProfileRows;
import com.mystipixel.royalcommon.storage.Tx;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The way of an old balance to RoyalSkyblock's bank. The two banks have separate databases, so each balance takes
 * three steps, and a crash between any two of them loses nothing:
 * <ol>
 *   <li>{@link #move}: in one transaction the account is emptied and a {@code bank_waiting} row holds the money.</li>
 *   <li>{@link #ask}: the row says that RoyalSkyblock is being asked. Then it is asked, with the row's reference.</li>
 *   <li>{@link #answered}: what was credited leaves the row; the rest waits under a new reference.</li>
 * </ol>
 * A row that still says "asked" is asked again with the same reference, which RoyalSkyblock credits only once.
 *
 * <p>Database thread only.
 */
public final class WaitingBalances implements ProfileRows {

    /** Below this RoyalSkyblock credits nothing. */
    static final double SMALLEST = 0.01;

    // shared accounts live in the same table and belong to no player
    private static final String OLD_BALANCES = " FROM player_banks b WHERE balance >= " + SMALLEST
            + " AND NOT EXISTS (SELECT 1 FROM coop_contributions c WHERE c.account_id = b.uuid)"
            + " AND NOT EXISTS (SELECT 1 FROM shared_banks s WHERE s.id = b.uuid)"
            + " AND NOT EXISTS (SELECT 1 FROM bank_transactions t WHERE t.uuid = b.uuid AND t.type LIKE 'COOP%')";

    /**
     * Has the last word before a balance leaves its account; throws {@link ProfileRows.NotYetException} to wait. Runs
     * inside the transaction, so it may use only this connection: SQLite has no second one.
     */
    @FunctionalInterface
    public interface Gate {
        void check(Connection connection, UUID player) throws SQLException;
    }

    /** An account with money in it. */
    public record OldBalance(UUID player, String playerName, double balance) {
    }

    public record Total(int count, double amount) {
    }

    private final BankDatabase database;
    private final String server;
    private volatile Gate gate = (connection, player) -> { };

    public WaitingBalances(BankDatabase database, String server) {
        this.database = database;
        this.server = server;
    }

    public void gate(Gate check) {
        this.gate = check;
    }

    static void createTable(Statement statement) throws SQLException {
        statement.executeUpdate("CREATE TABLE IF NOT EXISTS bank_waiting (id VARCHAR(36) PRIMARY KEY,"
                + " player VARCHAR(36) NOT NULL, player_name VARCHAR(32) NOT NULL, profile VARCHAR(36) NULL,"
                + " amount DOUBLE NOT NULL, reference VARCHAR(64) NOT NULL, asked INTEGER NOT NULL DEFAULT 0,"
                + " server VARCHAR(64) NOT NULL, created_at BIGINT NOT NULL)");
    }

    // --- ProfileRows: old balances under the per-player key, waiting ones under a profile ---

    @Override
    public List<String> tables() {
        return List.of("player_banks", "bank_payments");
    }

    @Override
    public boolean anyProfileRows(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("SELECT 1 FROM bank_waiting LIMIT 1")) {
            return row.next();
        }
    }

    @Override
    public boolean hasRows(Connection connection, ProfileKey key) throws SQLException {
        String sql = key.scope() == null ? "SELECT 1" + OLD_BALANCES + " AND uuid = ?"
                : "SELECT 1 FROM bank_waiting WHERE player = ? AND profile = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key.player().toString());
            if (key.scope() != null) {
                statement.setString(2, key.scope());
            }
            try (ResultSet row = statement.executeQuery()) {
                return row.next();
            }
        }
    }

    @Override
    public List<UUID> playersWithOldRows(Connection connection, int limit) throws SQLException {
        return oldBalances(connection, limit, 0).stream().map(OldBalance::player).toList();
    }

    @Override
    public void move(Tx tx, ProfileKey from, ProfileKey to, Why why) throws SQLException {
        if (from.scope() == null) {
            gate.check(tx.connection(), from.player());
            takeOut(tx, from.player(), UUID.fromString(to.scope()));
        } else if (to.scope() == null) {
            putBack(tx, from);
        } else {
            // Coop events name the profile the player is on, which can be somebody else's coop, or another member who
            // claims what they left. This money never was on the coop: it gets a new profile of its owner's.
            assign(tx, from, why == Why.OLD_DATA ? to.scope() : null);
        }
    }

    /** The profile is gone, the money is not: it goes to another profile of the player. */
    @Override
    public void delete(Tx tx, ProfileKey key) throws SQLException {
        assign(tx, key, null);
    }

    private void takeOut(Tx tx, UUID player, UUID profile) throws SQLException {
        BankDatabase.Change<Double> taken = database.change(tx, new BankDatabase.NewAccount(player, "Unknown", 1, false),
                current -> {
                    double amount = wholeCents(current.balance());
                    if (amount < SMALLEST) {
                        return BankDatabase.Change.none(0.0);
                    }
                    double left = Math.max(0.0, BigDecimal.valueOf(current.balance()).subtract(BigDecimal.valueOf(amount))
                            .doubleValue());
                    return BankDatabase.Change.write(current.withBalance(left), List.of(new BankDatabase.Ledger(player,
                            "TO_SKYBLOCK", amount, left, "To the Skyblock bank, profile " + profile)), amount);
                });
        if (taken.written()) {
            insert(tx, player, taken.account().username(), profile, taken.result());
        }
    }

    private void putBack(Tx tx, ProfileKey from) throws SQLException {
        for (WaitingBalance waiting : lock(tx, from)) {
            if (waiting.asked()) {
                throw new NotYetException("RoyalSkyblock's answer about " + waiting.id() + " is not known yet");
            }
            remove(tx, waiting);
            database.change(tx, new BankDatabase.NewAccount(waiting.player(), waiting.playerName(), 1, false),
                    current -> returned(current, waiting, "Not moved to the Skyblock bank"));
        }
    }

    static BankDatabase.Change<Boolean> returned(BankAccount current, WaitingBalance waiting, String note) {
        double balance = BigDecimal.valueOf(current.balance()).add(BigDecimal.valueOf(waiting.amount())).doubleValue();
        return BankDatabase.Change.write(current.withBalance(balance), List.of(new BankDatabase.Ledger(waiting.player(),
                "FROM_SKYBLOCK", waiting.amount(), balance, note)), Boolean.TRUE);
    }

    private void assign(Tx tx, ProfileKey from, String profile) throws SQLException {
        for (WaitingBalance waiting : lock(tx, from)) {
            if (waiting.asked()) {
                throw new NotYetException("RoyalSkyblock's answer about " + waiting.id() + " is not known yet");
            }
            try (PreparedStatement statement = tx.connection().prepareStatement(
                    "UPDATE bank_waiting SET profile = ? WHERE id = ?")) {
                statement.setString(1, profile);
                statement.setString(2, waiting.id().toString());
                statement.executeUpdate();
            }
        }
    }

    private List<WaitingBalance> lock(Tx tx, ProfileKey key) throws SQLException {
        try (PreparedStatement statement = tx.connection().prepareStatement(
                "SELECT * FROM bank_waiting WHERE player = ? AND profile = ?" + tx.dialect().forUpdate())) {
            statement.setString(1, key.player().toString());
            statement.setString(2, key.scope());
            return read(statement);
        }
    }

    // --- the steps after that ---

    /** New money for a player; it finds its profile the next time they are here. */
    void insert(Tx tx, UUID player, String playerName, UUID profile, double amount) throws SQLException {
        try (PreparedStatement statement = tx.connection().prepareStatement("INSERT INTO bank_waiting (id, player, player_name,"
                + " profile, amount, reference, asked, server, created_at) VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?)")) {
            statement.setString(1, UUID.randomUUID().toString());
            statement.setString(2, player.toString());
            statement.setString(3, playerName);
            statement.setString(4, profile == null ? null : profile.toString());
            statement.setDouble(5, amount);
            statement.setString(6, newReference());
            statement.setString(7, server);
            statement.setLong(8, Instant.now().getEpochSecond());
            statement.executeUpdate();
        }
    }

    private static String newReference() {
        return "royalbank:" + UUID.randomUUID();
    }

    /** Gives money without a profile one. False when it changed meanwhile, or RoyalSkyblock was asked about it. */
    public boolean assign(WaitingBalance seen, UUID profile) throws SQLException {
        return update(seen, "profile = ?, server = ?", " AND asked = 0", profile == null ? null : profile.toString(), server);
    }

    /** Has to be saved before RoyalSkyblock is asked. False when it changed meanwhile: don't ask. */
    public boolean ask(WaitingBalance seen) throws SQLException {
        // money another server asked about stays with that server: its request may still be under way
        return seen.asked() ? update(seen, "asked = 1", " AND asked = 1")
                : update(seen, "asked = 1, server = ?", " AND asked = 0", server);
    }

    /**
     * Writes down RoyalSkyblock's answer: what it has credited under the reference.
     *
     * @return what still waits; negative when the answer was written down before
     */
    public double answered(WaitingBalance seen, double credited) throws SQLException {
        return database.tx().inTransaction(tx -> {
            if (credited <= 0.0) {
                if (seen.asked() && !seen.server().equals(server)) {
                    return seen.amount();   // nothing yet, but only the server that asked first knows it stays that way
                }
                return update(tx, seen, "asked = 0", "") ? seen.amount() : -1.0;
            }
            double left = wholeCents(BigDecimal.valueOf(seen.amount()).subtract(BigDecimal.valueOf(credited)).doubleValue());
            boolean open = left < SMALLEST ? remove(tx, seen)
                    : update(tx, seen, "amount = ?, reference = ?, asked = 0", "", left, newReference());
            return open ? Math.max(0.0, left) : -1.0;
        });
    }

    // --- staff ---

    /** Staff say that nothing of it is owed any more. False when it changed meanwhile. */
    public boolean close(WaitingBalance seen) throws SQLException {
        return database.tx().inTransaction(tx -> unchanged(tx, seen) && remove(tx, seen));
    }

    /**
     * This server goes on with it instead of the one that did. The reference stays, so RoyalSkyblock still credits it
     * only once, even when it is working on it right now.
     */
    public boolean takeOver(WaitingBalance seen) throws SQLException {
        return database.tx().inTransaction(tx -> unchanged(tx, seen) && update(tx, seen, "server = ?", "", server));
    }

    /** What an unfinished payment moved goes to the player's Skyblock bank instead of the bank that is closed. */
    public boolean fromPayment(Payment payment) throws SQLException {
        BankDatabase.NewAccount key = new BankDatabase.NewAccount(payment.account(), payment.playerName(), 1, false);
        return database.tx().inTransaction(tx -> {
            if (payment.state().items()) {
                database.change(tx, key, BankDatabase.Change::none);   // the account is always locked before the payment
            }
            if (!database.finishPayment(tx, payment)) {
                return false;
            }
            if (payment.state().items()) {
                // the money comes back, so the upgrade goes
                database.change(tx, key, current -> current.level() != payment.levelTo() ? BankDatabase.Change.none(false)
                        : BankDatabase.Change.write(current.withLevel(payment.levelFrom()), List.of(), true));
            }
            double amount = wholeCents(payment.amount());
            if (amount >= SMALLEST) {
                insert(tx, payment.player(), payment.playerName(), null, amount);
            }
            return true;
        });
    }

    boolean unchanged(Tx tx, WaitingBalance seen) throws SQLException {
        try (PreparedStatement statement = tx.connection().prepareStatement(
                "SELECT asked, server FROM bank_waiting WHERE id = ? AND reference = ?" + tx.dialect().forUpdate())) {
            statement.setString(1, seen.id().toString());
            statement.setString(2, seen.reference());
            try (ResultSet row = statement.executeQuery()) {
                return row.next() && (row.getInt(1) != 0) == seen.asked() && row.getString(2).equals(seen.server());
            }
        }
    }

    boolean remove(Tx tx, WaitingBalance seen) throws SQLException {
        try (PreparedStatement statement = tx.connection().prepareStatement(
                "DELETE FROM bank_waiting WHERE id = ? AND reference = ?")) {
            statement.setString(1, seen.id().toString());
            statement.setString(2, seen.reference());
            return statement.executeUpdate() == 1;
        }
    }

    private boolean update(WaitingBalance seen, String set, String and, Object... values) throws SQLException {
        return database.tx().inTransaction(tx -> update(tx, seen, set, and, values));
    }

    // the reference and the profile decide where the money goes, so neither may have changed
    private static boolean update(Tx tx, WaitingBalance seen, String set, String and, Object... values) throws SQLException {
        String profile = seen.profile() == null ? " AND profile IS NULL" : " AND profile = ?";
        try (PreparedStatement statement = tx.connection().prepareStatement(
                "UPDATE bank_waiting SET " + set + " WHERE id = ? AND reference = ?" + profile + and)) {
            int parameter = 1;
            for (Object value : values) {
                statement.setObject(parameter++, value);
            }
            statement.setString(parameter++, seen.id().toString());
            statement.setString(parameter++, seen.reference());
            if (seen.profile() != null) {
                statement.setString(parameter, seen.profile().toString());
            }
            return statement.executeUpdate() == 1;
        }
    }

    // --- reading ---

    public List<WaitingBalance> of(UUID player) throws SQLException {
        try (Connection connection = database.dataSource().getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT * FROM bank_waiting WHERE player = ? ORDER BY created_at, id")) {
            statement.setString(1, player.toString());
            return read(statement);
        }
    }

    public List<WaitingBalance> all() throws SQLException {
        try (Connection connection = database.dataSource().getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT * FROM bank_waiting ORDER BY created_at, id")) {
            return read(statement);
        }
    }

    /** Players with at least one whole coin on its way; a fraction RoyalSkyblock doesn't keep would wait for ever. */
    public List<UUID> players() throws SQLException {
        List<UUID> found = new ArrayList<>();
        try (Connection connection = database.dataSource().getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT DISTINCT player FROM bank_waiting WHERE amount >= 1");
             ResultSet row = statement.executeQuery()) {
            while (row.next()) {
                found.add(UUID.fromString(row.getString(1)));
            }
        }
        return found;
    }

    private static List<WaitingBalance> read(PreparedStatement statement) throws SQLException {
        List<WaitingBalance> found = new ArrayList<>();
        try (ResultSet row = statement.executeQuery()) {
            while (row.next()) {
                String profile = row.getString("profile");
                found.add(new WaitingBalance(UUID.fromString(row.getString("id")), UUID.fromString(row.getString("player")),
                        row.getString("player_name"), profile == null ? null : UUID.fromString(profile), row.getDouble("amount"),
                        row.getString("reference"), row.getInt("asked") != 0, row.getString("server"), row.getLong("created_at")));
            }
        }
        return found;
    }

    /** Accounts that still have money in RoyalBank, the richest first. */
    public List<OldBalance> oldBalances(int limit, int offset) throws SQLException {
        try (Connection connection = database.dataSource().getConnection()) {
            return oldBalances(connection, limit, offset);
        }
    }

    private static List<OldBalance> oldBalances(Connection connection, int limit, int offset) throws SQLException {
        List<OldBalance> found = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT uuid, username, balance" + OLD_BALANCES + " ORDER BY balance DESC, uuid LIMIT ? OFFSET ?")) {
            statement.setInt(1, limit);
            statement.setInt(2, offset);
            try (ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    found.add(new OldBalance(UUID.fromString(row.getString(1)), row.getString(2), row.getDouble(3)));
                }
            }
        }
        return found;
    }

    public Total oldTotal() throws SQLException {
        return total("SELECT COUNT(*), COALESCE(SUM(balance), 0)" + OLD_BALANCES);
    }

    public Total waitingTotal() throws SQLException {
        return total("SELECT COUNT(*), COALESCE(SUM(amount), 0) FROM bank_waiting");
    }

    private Total total(String sql) throws SQLException {
        try (Connection connection = database.dataSource().getConnection();
             Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery(sql)) {
            row.next();
            return new Total(row.getInt(1), row.getDouble(2));
        }
    }

    /** What RoyalSkyblock can take of an amount: it keeps two decimals. */
    static double wholeCents(double amount) {
        return Double.isFinite(amount) ? BigDecimal.valueOf(amount).setScale(2, RoundingMode.DOWN).doubleValue() : 0.0;
    }
}
