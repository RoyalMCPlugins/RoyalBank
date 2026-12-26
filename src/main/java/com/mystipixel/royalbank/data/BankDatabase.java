package com.mystipixel.royalbank.data;

import com.mystipixel.royalbank.security.AbuseMonitor;
import com.mystipixel.royalbank.service.Leaderboard;
import com.mystipixel.royalcommon.storage.Database;
import com.mystipixel.royalcommon.storage.DatabaseSettings;
import com.mystipixel.royalcommon.storage.Dialect;
import com.mystipixel.royalcommon.storage.SchemaVersion;
import com.mystipixel.royalcommon.storage.Tx;
import com.mystipixel.royalcommon.storage.TxRunner;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;
import javax.sql.DataSource;

/**
 * SQLite or MySQL through royal-common's {@link Database}. Driver and pool come from Paper's library loader
 * (plugin.yml {@code libraries}), nothing is shaded.
 *
 * <p>Every money change is one transaction that locks the account row, re-reads it and lets a rule decide
 * on that fresh row, so a change made by another server on the same database is never overwritten.
 */
public final class BankDatabase {

    public enum Type { SQLITE, MYSQL }

    static final int SCHEMA_VERSION = 1;
    // a deadlock, lock wait timeout or busy database is retried this often before the action fails
    static final int TRANSACTION_ATTEMPTS = 3;
    private static final String DEFAULT_SQLITE_FILE = "bank.db";

    private static final double CONTRIBUTION_EPSILON = 1e-6;

    private static final String INSERT_TRANSACTION_SQL =
            "INSERT INTO bank_transactions (uuid, type, amount, balance_after, created_at, note) VALUES (?, ?, ?, ?, ?, ?)";
    private static final String SELECT_ACCOUNT_COLUMNS =
            "SELECT uuid, username, balance, level, last_interest_claim, bonus_claimed,"
                    + " COALESCE(min_balance_since_claim, balance) AS min_balance, version FROM player_banks";
    private static final String SELECT_ACCOUNT_SQL = SELECT_ACCOUNT_COLUMNS + " WHERE uuid = ?";
    private static final int ACCOUNTS_PER_QUERY = 500;
    private static final String UPDATE_ACCOUNT_SQL =
            "UPDATE player_banks SET username = ?, balance = ?, level = ?, last_interest_claim = ?, bonus_claimed = ?,"
                    + " min_balance_since_claim = ?, version = version + 1 WHERE uuid = ?";
    private static final String SELECT_VERSION_SQL = "SELECT version FROM player_banks WHERE uuid = ?";

    /** The row to create when an account does not exist yet; rename also updates the stored name. */
    public record NewAccount(UUID uuid, String username, int level, boolean rename) {
    }

    /** A {@code bank_transactions} row. */
    public record Ledger(UUID account, String type, double amount, double balanceAfter, String note) {
    }

    /**
     * What a rule decided after reading the locked rows: the rows to write (none when it turned the action
     * down) and a result for the caller. payment: recorded together with a change that owes money to a purse,
     * or null.
     */
    public record Change<R>(List<BankAccount> accounts, List<Ledger> ledger, List<CoopContribution> contributions, R result,
                            Payment payment) {

        public Change(List<BankAccount> accounts, List<Ledger> ledger, List<CoopContribution> contributions, R result) {
            this(accounts, ledger, contributions, result, null);
        }

        public Change<R> withPayment(Payment owed) {
            return new Change<>(accounts, ledger, contributions, result, owed);
        }

        public static <R> Change<R> none(R result) {
            return new Change<>(List.of(), List.of(), List.of(), result);
        }

        public static <R> Change<R> write(BankAccount account, List<Ledger> ledger, R result) {
            return new Change<>(List.of(account), ledger, List.of(), result);
        }

        public boolean written() {
            return !accounts.isEmpty();
        }

        public BankAccount account() {
            return accounts.getFirst();
        }
    }

    /** Decides a change from the locked, current row. May run more than once, so it must not touch anything else. */
    @FunctionalInterface
    public interface Rule<R> {
        Change<R> decide(BankAccount current);
    }

    @FunctionalInterface
    public interface PairRule<R> {
        Change<R> decide(BankAccount first, BankAccount second);
    }

    /**
     * depositors: the account's coop_contributions rows in the order they first paid in; nextSeq orders a new
     * depositor after them.
     */
    @FunctionalInterface
    public interface CoopRule<R> {
        Change<R> decide(BankAccount current, List<CoopContribution> depositors, long nextSeq);
    }

    /**
     * The answer of {@link #settlePayment}, {@link #cancelPayment}, {@link #undoUpgrade} and {@link #decidePayment}.
     *
     * @param open whether the payment was still there to be worked on
     * @param byStaff not open because staff decided about it
     * @param account the account as it is stored now
     * @param change what the rule decided; null when the payment was not open or was cancelled
     */
    public record Settlement<R>(boolean open, boolean byStaff, BankAccount account, Change<R> change) {
    }

    private final JavaPlugin plugin;
    private final UnaryOperator<DataSource> wrap;

    private Type type;
    private Database pool;
    // the pool's connections, or what wrap made of it; every query goes through this
    private DataSource dataSource;
    private TxRunner db;
    private File databaseFile; // null when MYSQL

    public BankDatabase(JavaPlugin plugin) {
        this(plugin, UnaryOperator.identity());
    }

    /** wrap sees the pool before anything uses it; tests use it to watch which thread opens connections. */
    public BankDatabase(JavaPlugin plugin, UnaryOperator<DataSource> wrap) {
        this.plugin = plugin;
        this.wrap = wrap;
    }

    public boolean connect() {
        try {
            DatabaseSettings settings = DatabaseSettings.from(plugin.getConfig().getConfigurationSection("storage"))
                    .poolName("RoyalBank")
                    .sqliteFile(DEFAULT_SQLITE_FILE)
                    .mysqlDatabase("royalbank")
                    .mysqlPoolSize(10)
                    .build();
            this.type = settings.isMysql() ? Type.MYSQL : Type.SQLITE;
            this.pool = Database.open(settings, plugin.getDataFolder(), plugin.getLogger());
            if (type == Type.SQLITE) {
                databaseFile = new File(plugin.getDataFolder(),
                        plugin.getConfig().getString("storage.sqlite-file", DEFAULT_SQLITE_FILE));
            }
            this.dataSource = wrap.apply(pool.dataSource());
            this.db = new TxRunner(dataSource, TRANSACTION_ATTEMPTS);
            migrate();
            createExtraTables();
            return true;
        } catch (SQLException | RuntimeException exception) {
            plugin.getLogger().severe("RoyalBank storage init failed: " + exception.getMessage());
            if (pool != null) {
                pool.close();
                pool = null;
                dataSource = null;
            }
            return false;
        }
    }

    private boolean mysql() {
        return type == Type.MYSQL;
    }

    public Type type() {
        return type;
    }

    /** The pool, for read-only queries such as the version poll. Null before connect() or after close(). */
    public DataSource dataSource() {
        return dataSource;
    }

    /** For work that spans several of these tables. Database thread only. */
    public TxRunner tx() {
        return db;
    }

    // each step checks before it changes anything: on MySQL a server that dies half way runs it again
    private void migrate() throws SQLException {
        boolean firstStart = !hasAccountsTable();
        int before = new SchemaVersion(db, "royalbank").ensure(SCHEMA_VERSION, (connection, dialect, from, to) -> {
            if (from < 1) {
                createTables(connection);
                addMissingColumns(connection);
            }
        });
        if (before < SCHEMA_VERSION) {
            plugin.getLogger().info("Database schema migrated from version " + before + " to " + SCHEMA_VERSION + ".");
        }
        warnAboutLeftBehindFile(firstStart);
        // NULL means "not known yet" (a row written without the column) and starts at the current balance
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE player_banks SET min_balance_since_claim = balance WHERE min_balance_since_claim IS NULL");
        }
    }

    private boolean hasAccountsTable() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            return hasColumn(connection, "player_banks", "uuid");
        }
    }

    // "mariadb" used to be read as SQLite, and a switch to MySQL starts empty; either looks like lost balances
    private void warnAboutLeftBehindFile(boolean firstStart) {
        File file = new File(plugin.getDataFolder(), DEFAULT_SQLITE_FILE);
        if (mysql() && firstStart && file.length() > 0) {
            plugin.getLogger().warning("This MySQL database had no RoyalBank tables, so every account starts empty."
                    + " The accounts in " + file.getName() + " are not copied over; set storage.type to sqlite to use them again.");
        }
    }

    private void createTables(Connection connection) throws SQLException {
        String banksDdl = mysql() ? """
                CREATE TABLE IF NOT EXISTS player_banks (
                    uuid VARCHAR(36) PRIMARY KEY,
                    username VARCHAR(32) NOT NULL,
                    balance DOUBLE NOT NULL DEFAULT 0,
                    level INT NOT NULL DEFAULT 1,
                    last_interest_claim BIGINT NOT NULL DEFAULT 0,
                    bonus_claimed TINYINT NOT NULL DEFAULT 0,
                    min_balance_since_claim DOUBLE NULL,
                    version BIGINT NOT NULL DEFAULT 0
                )
                """ : """
                CREATE TABLE IF NOT EXISTS player_banks (
                    uuid TEXT PRIMARY KEY,
                    username TEXT NOT NULL,
                    balance REAL NOT NULL DEFAULT 0,
                    level INTEGER NOT NULL DEFAULT 1,
                    last_interest_claim INTEGER NOT NULL DEFAULT 0,
                    bonus_claimed INTEGER NOT NULL DEFAULT 0,
                    min_balance_since_claim REAL,
                    version INTEGER NOT NULL DEFAULT 0
                )
                """;
        String transactionsDdl = mysql() ? """
                CREATE TABLE IF NOT EXISTS bank_transactions (
                    id BIGINT PRIMARY KEY AUTO_INCREMENT,
                    uuid VARCHAR(36) NOT NULL,
                    type VARCHAR(32) NOT NULL,
                    amount DOUBLE NOT NULL,
                    balance_after DOUBLE NOT NULL,
                    created_at BIGINT NOT NULL,
                    note VARCHAR(255) NOT NULL DEFAULT '',
                    KEY idx_bank_transactions_uuid_created (uuid, created_at)
                )
                """ : """
                CREATE TABLE IF NOT EXISTS bank_transactions (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    uuid TEXT NOT NULL,
                    type TEXT NOT NULL,
                    amount REAL NOT NULL,
                    balance_after REAL NOT NULL,
                    created_at INTEGER NOT NULL,
                    note TEXT NOT NULL DEFAULT ''
                )
                """;
        String sharedDdl = mysql() ? """
                CREATE TABLE IF NOT EXISTS shared_banks (
                    id VARCHAR(36) PRIMARY KEY,
                    label VARCHAR(48) NOT NULL DEFAULT '',
                    balance DOUBLE NOT NULL DEFAULT 0
                )
                """ : """
                CREATE TABLE IF NOT EXISTS shared_banks (
                    id TEXT PRIMARY KEY,
                    label TEXT NOT NULL DEFAULT '',
                    balance REAL NOT NULL DEFAULT 0
                )
                """;
        String contributionsDdl = mysql() ? """
                CREATE TABLE IF NOT EXISTS coop_contributions (
                    account_id VARCHAR(36) NOT NULL,
                    member_uuid VARCHAR(36) NOT NULL,
                    member_name VARCHAR(32) NOT NULL DEFAULT '',
                    amount DOUBLE NOT NULL,
                    seq BIGINT NOT NULL,
                    PRIMARY KEY (account_id, member_uuid)
                )
                """ : """
                CREATE TABLE IF NOT EXISTS coop_contributions (
                    account_id TEXT NOT NULL,
                    member_uuid TEXT NOT NULL,
                    member_name TEXT NOT NULL DEFAULT '',
                    amount REAL NOT NULL,
                    seq INTEGER NOT NULL,
                    PRIMARY KEY (account_id, member_uuid)
                )
                """;
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(banksDdl);
            statement.executeUpdate(transactionsDdl);
            statement.executeUpdate(sharedDdl);
            statement.executeUpdate(contributionsDdl);
            if (!mysql()) {
                statement.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS idx_bank_transactions_uuid_created ON bank_transactions(uuid, created_at DESC)");
            }
        }
    }

    // Not part of the versioned schema: older builds ignore these tables, so going back to one stays possible.
    private void createExtraTables() throws SQLException {
        String id = mysql() ? "BIGINT PRIMARY KEY AUTO_INCREMENT" : "INTEGER PRIMARY KEY AUTOINCREMENT";
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS bank_transfer_notices (id " + id
                    + ", uuid VARCHAR(36) NOT NULL, sender VARCHAR(32) NOT NULL, amount DOUBLE NOT NULL,"
                    + " created_at BIGINT NOT NULL" + (mysql() ? ", KEY idx_bank_transfer_notices_uuid (uuid)" : "") + ")");
            if (!mysql()) {
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_bank_transfer_notices_uuid ON bank_transfer_notices(uuid)");
            }
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS bank_preferences (uuid VARCHAR(36) PRIMARY KEY,"
                    + " accept_transfers INTEGER NOT NULL DEFAULT 1)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS bank_payments (id VARCHAR(36) PRIMARY KEY,"
                    + " server VARCHAR(64) NOT NULL, account VARCHAR(36) NOT NULL, player VARCHAR(36) NOT NULL,"
                    + " player_name VARCHAR(32) NOT NULL, kind VARCHAR(16) NOT NULL, state VARCHAR(16) NOT NULL,"
                    + " amount DOUBLE NOT NULL, purse_before DOUBLE NOT NULL, economy VARCHAR(64) NOT NULL,"
                    + " created_at BIGINT NOT NULL, level_from INTEGER NOT NULL DEFAULT 0, level_to INTEGER NOT NULL DEFAULT 0)");
            // the table without them only exists where a development build has run
            for (String column : List.of("level_from", "level_to")) {
                if (!hasColumn(connection, "bank_payments", column)) {
                    statement.executeUpdate("ALTER TABLE bank_payments ADD COLUMN " + column + " INTEGER NOT NULL DEFAULT 0");
                }
            }
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS bank_servers (id VARCHAR(64) PRIMARY KEY,"
                    + " run VARCHAR(36) NOT NULL, last_seen BIGINT NOT NULL)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS bank_flags (uuid VARCHAR(36) PRIMARY KEY,"
                    + " username VARCHAR(32) NOT NULL, reason VARCHAR(255) NOT NULL, created_at BIGINT NOT NULL)");
            WaitingBalances.createTable(statement);
        }
    }

    /** Records a payment before its purse is touched. */
    public void openPayment(Payment payment) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            insertPayment(connection, payment);
        }
    }

    private static void insertPayment(Connection connection, Payment payment) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO bank_payments (id, server, account, player,"
                + " player_name, kind, state, amount, purse_before, economy, created_at, level_from, level_to)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, payment.id().toString());
            statement.setString(2, payment.server());
            statement.setString(3, payment.account().toString());
            statement.setString(4, payment.player().toString());
            statement.setString(5, payment.playerName());
            statement.setString(6, payment.kind().name());
            statement.setString(7, payment.state().name());
            statement.setDouble(8, payment.amount());
            statement.setDouble(9, payment.purseBefore());
            statement.setString(10, payment.economy());
            statement.setLong(11, payment.createdAt());
            statement.setInt(12, payment.levelFrom());
            statement.setInt(13, payment.levelTo());
            statement.executeUpdate();
        }
    }

    /** Both sides are right, so the record goes. False when it was gone already. */
    public boolean closePayment(UUID id) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            return deletePayment(connection, id);
        }
    }

    private static boolean deletePayment(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM bank_payments WHERE id = ?")) {
            statement.setString(1, id.toString());
            return statement.executeUpdate() == 1;
        }
    }

    public void markPayment(UUID id, Payment.State state) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            markPayment(connection, id, state);
        }
    }

    /** Nothing when the payment is in another state by now. */
    public void markPayment(Payment seen, Payment.State state) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("UPDATE bank_payments SET state = ? WHERE id = ? AND state = ?")) {
            statement.setString(1, state.name());
            statement.setString(2, seen.id().toString());
            statement.setString(3, seen.state().name());
            statement.executeUpdate();
        }
    }

    private static Optional<Payment> lockPayment(Tx tx, UUID id) throws SQLException {
        try (PreparedStatement statement = tx.connection().prepareStatement(
                "SELECT * FROM bank_payments WHERE id = ?" + tx.dialect().forUpdate())) {
            statement.setString(1, id.toString());
            try (ResultSet row = statement.executeQuery()) {
                return row.next() ? Optional.of(payment(row)) : Optional.empty();
            }
        }
    }

    // staff's decision stays as it is
    private static void markPayment(Connection connection, UUID id, Payment.State state) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE bank_payments SET state = ? WHERE id = ? AND state <> 'SETTLED'")) {
            statement.setString(1, state.name());
            statement.setString(2, id.toString());
            statement.executeUpdate();
        }
    }

    private static Payment payment(ResultSet row) throws SQLException {
        return new Payment(UUID.fromString(row.getString("id")), row.getString("server"),
                UUID.fromString(row.getString("account")), UUID.fromString(row.getString("player")),
                row.getString("player_name"), Payment.Kind.valueOf(row.getString("kind")),
                Payment.State.valueOf(row.getString("state")), row.getDouble("amount"),
                row.getDouble("purse_before"), row.getString("economy"), row.getLong("created_at"),
                row.getInt("level_from"), row.getInt("level_to"));
    }

    /** Every payment that is not finished, oldest first; the ones running right now included. */
    public List<Payment> openPayments() throws SQLException {
        List<Payment> payments = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT * FROM bank_payments WHERE state <> 'SETTLED' ORDER BY created_at, id");
             ResultSet row = statement.executeQuery()) {
            while (row.next()) {
                payments.add(payment(row));
            }
        }
        return payments;
    }

    /**
     * Closes the payment and writes what the rule decides in one transaction, at most once: a payment that is no
     * longer recorded changes nothing. When the rule turns it down the payment stays, marked for a refund. An
     * upgrade that also costs items stays as well, marked ITEMS, until they are taken; the account gets no other
     * upgrade before that, because this one may still have to be taken back.
     */
    public <R> Settlement<R> settlePayment(UUID id, NewAccount key, CoopRule<R> rule) throws SQLException {
        return db.inTransaction(tx -> {
            BankAccount current = lockOrCreate(tx, key);
            Optional<Payment> row = lockPayment(tx, id);
            if (row.isEmpty() || row.get().state() == Payment.State.SETTLED) {
                return new Settlement<>(false, row.isPresent(), current, null);
            }
            Payment payment = row.get();
            Change<R> change = payment.kind().upgrade() && upgradeWaits(tx, key.uuid())
                    ? Change.none(null) : apply(tx, decide(tx, key, current, rule));
            if (!change.written()) {
                markPayment(tx.connection(), id, Payment.State.REFUND);
                return new Settlement<>(true, false, current, change);
            }
            if (payment.levelTo() > 0) {
                markPayment(tx.connection(), id, Payment.State.ITEMS);
            } else {
                deletePayment(tx.connection(), id);
            }
            return new Settlement<>(true, false, change.account(), change);
        });
    }

    private static boolean upgradeWaits(Tx tx, UUID account) throws SQLException {
        try (PreparedStatement statement = tx.connection().prepareStatement(
                "SELECT 1 FROM bank_payments WHERE account = ? AND state IN ('ITEMS', 'ITEMS_HELD')")) {
            statement.setString(1, account.toString());
            try (ResultSet row = statement.executeQuery()) {
                return row.next();
            }
        }
    }

    /**
     * After a settlement whose outcome is not known: waits for it to end, then marks the payment for a refund if
     * it is still open. Not open means the settlement was saved after all, unless staff decided meanwhile.
     */
    public <R> Settlement<R> cancelPayment(UUID id, NewAccount key) throws SQLException {
        return db.inTransaction(tx -> {
            BankAccount current = lockOrCreate(tx, key);
            Optional<Payment.State> state = lockPayment(tx, id).map(Payment::state);
            if (state.isEmpty() || state.get().items() || state.get() == Payment.State.SETTLED) {
                return new Settlement<>(false, state.isPresent() && state.get() == Payment.State.SETTLED, current, null);
            }
            markPayment(tx.connection(), id, Payment.State.REFUND);
            return new Settlement<>(true, false, current, null);
        });
    }

    /**
     * Takes back an upgrade whose items could not be taken, at most once however often it is asked for, and marks its
     * payment for a refund. When the rule turns it down the payment is left to staff.
     */
    public <R> Settlement<R> undoUpgrade(UUID id, NewAccount key, Rule<R> rule) throws SQLException {
        return db.inTransaction(tx -> {
            BankAccount current = lockOrCreate(tx, key);
            Optional<Payment.State> state = lockPayment(tx, id).map(Payment::state);
            if (state.isEmpty() || state.get() == Payment.State.SETTLED) {
                return new Settlement<>(false, true, current, null);
            }
            // undone before, without an answer
            if (state.get() == Payment.State.REFUND || state.get() == Payment.State.OWED) {
                return new Settlement<>(true, false, current, null);
            }
            Change<R> change = apply(tx, rule.decide(current));
            markPayment(tx.connection(), id, change.written() ? Payment.State.REFUND : Payment.State.ITEMS_HELD);
            return new Settlement<>(true, false, change.written() ? change.account() : current, change);
        });
    }

    /**
     * Writes a decision about a payment that its own server did not finish. Not open when the payment is gone or in
     * another state than the decision was made for. When the rule turns it down nothing changes.
     */
    public <R> Settlement<R> decidePayment(Payment seen, NewAccount key, CoopRule<R> rule) throws SQLException {
        return db.inTransaction(tx -> {
            BankAccount current = lockOrCreate(tx, key);
            if (lockPayment(tx, seen.id()).filter(row -> row.state() == seen.state()).isEmpty()) {
                return new Settlement<>(false, false, current, null);
            }
            Change<R> change = apply(tx, decide(tx, key, current, rule));
            if (!change.written()) {
                return new Settlement<>(true, false, current, change);
            }
            finish(tx, seen);
            return new Settlement<>(true, false, change.account(), change);
        });
    }

    /** Nothing is missing. False when the payment is gone or in another state than the decision was made for. */
    public boolean decidePaymentClosed(Payment seen) throws SQLException {
        return db.inTransaction(tx -> {
            return finishPayment(tx, seen);
        });
    }

    boolean finishPayment(Tx tx, Payment seen) throws SQLException {
        if (lockPayment(tx, seen.id()).filter(row -> row.state() == seen.state()).isEmpty()) {
            return false;
        }
        finish(tx, seen);
        return true;
    }

    /**
     * Puts money that did not reach RoyalSkyblock's bank back into the account it came from. Not open when it
     * changed since staff looked at it.
     */
    public Settlement<Boolean> returnWaiting(WaitingBalances balances, WaitingBalance seen, NewAccount key, String note)
            throws SQLException {
        return db.inTransaction(tx -> {
            BankAccount current = lockOrCreate(tx, key);
            if (!balances.unchanged(tx, seen) || !balances.remove(tx, seen)) {
                return new Settlement<>(false, false, current, null);
            }
            Change<Boolean> change = apply(tx, WaitingBalances.returned(current, seen, note));
            return new Settlement<>(true, false, change.account(), change);
        });
    }

    private static void finish(Tx tx, Payment payment) throws SQLException {
        if (payment.state().running()) {
            markPayment(tx.connection(), payment.id(), Payment.State.SETTLED);
        } else {
            deletePayment(tx.connection(), payment.id());
        }
    }

    // --- servers on this database. The database's clock, so the servers' own clocks don't matter.

    private String now() {
        return mysql() ? "UNIX_TIMESTAMP()" : "CAST(strftime('%s', 'now') AS INTEGER)";
    }

    /**
     * Says that this server is running. run is new at every start.
     *
     * @return false when another run has used the same id since this one's last call
     */
    public boolean beat(String server, String run, boolean first) throws SQLException {
        return db.inTransaction(tx -> {
            String known = null;
            try (PreparedStatement statement = tx.connection().prepareStatement(
                    "SELECT run FROM bank_servers WHERE id = ?" + tx.dialect().forUpdate())) {
                statement.setString(1, server);
                try (ResultSet row = statement.executeQuery()) {
                    if (row.next()) {
                        known = row.getString(1);
                    }
                }
            }
            try (PreparedStatement statement = tx.connection().prepareStatement(
                    "REPLACE INTO bank_servers (id, run, last_seen) VALUES (?, ?, " + now() + ")")) {
                statement.setString(1, server);
                statement.setString(2, run);
                statement.executeUpdate();
            }
            return first || known == null || known.equals(run);
        });
    }

    /** Whether any other server used this database within the last days. */
    public boolean sharedWithOthers(String server, int days) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            return otherServerSeenWithin(connection, server, days * 86_400L);
        }
    }

    /** Whether the bank of any other server on this database has been open within the last seconds. */
    public boolean otherServerSeenWithin(Connection connection, String server, long seconds) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                     "SELECT 1 FROM bank_servers WHERE id <> ? AND last_seen >= " + now() + " - ?")) {
            statement.setString(1, server);
            statement.setLong(2, seconds);
            try (ResultSet row = statement.executeQuery()) {
                return row.next();
            }
        }
    }

    public boolean serverSeenWithin(String server, long seconds) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT 1 FROM bank_servers WHERE id = ? AND last_seen >= " + now() + " - ?")) {
            statement.setString(1, server);
            statement.setLong(2, seconds);
            try (ResultSet row = statement.executeQuery()) {
                return row.next();
            }
        }
    }

    /** Servers and staff decisions nobody has needed for 30 days. */
    public void prunePaymentRecords() throws SQLException {
        long keep = 30 * 86_400L;
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM bank_servers WHERE last_seen < " + now() + " - " + keep);
            statement.executeUpdate("DELETE FROM bank_payments WHERE state = 'SETTLED' AND created_at < " + now() + " - " + keep);
        }
    }

    /** Flags of the built-in anti-abuse check, oldest first. */
    public List<AbuseMonitor.Flag> flags() throws SQLException {
        List<AbuseMonitor.Flag> flags = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT uuid, username, reason, created_at FROM bank_flags ORDER BY created_at");
             ResultSet row = statement.executeQuery()) {
            while (row.next()) {
                flags.add(new AbuseMonitor.Flag(UUID.fromString(row.getString(1)), row.getString(2), row.getString(3), row.getLong(4)));
            }
        }
        return flags;
    }

    /** Keeps the first flag of a player until staff clear it. */
    public void addFlag(AbuseMonitor.Flag flag) throws SQLException {
        String insert = (mysql() ? "INSERT IGNORE" : "INSERT OR IGNORE") + " INTO bank_flags (uuid, username, reason, created_at)"
                + " VALUES (?, ?, ?, ?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(insert)) {
            statement.setString(1, flag.uuid().toString());
            statement.setString(2, flag.username());
            statement.setString(3, flag.reason().length() > 255 ? flag.reason().substring(0, 255) : flag.reason());
            statement.setLong(4, flag.timestamp());
            statement.executeUpdate();
        }
    }

    public void clearFlags() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM bank_flags");
        }
    }

    /** A transfer the recipient has not been told about yet. */
    public record Notice(String sender, double amount) {
    }

    public void addNotice(UUID recipient, Notice notice) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO bank_transfer_notices (uuid, sender, amount, created_at) VALUES (?, ?, ?, ?)")) {
            statement.setString(1, recipient.toString());
            statement.setString(2, notice.sender());
            statement.setDouble(3, notice.amount());
            statement.setLong(4, Instant.now().getEpochSecond());
            statement.executeUpdate();
        }
    }

    /** The player's notices, oldest first, removed so they are shown once. */
    public List<Notice> takeNotices(UUID player) throws SQLException {
        return db.inTransaction(tx -> {
            List<Notice> notices = new ArrayList<>();
            long last = 0L;
            try (PreparedStatement statement = tx.connection().prepareStatement(
                    "SELECT id, sender, amount FROM bank_transfer_notices WHERE uuid = ? ORDER BY id")) {
                statement.setString(1, player.toString());
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        last = rows.getLong("id");
                        notices.add(new Notice(rows.getString("sender"), rows.getDouble("amount")));
                    }
                }
            }
            if (!notices.isEmpty()) {
                try (PreparedStatement statement = tx.connection().prepareStatement(
                        "DELETE FROM bank_transfer_notices WHERE uuid = ? AND id <= ?")) {
                    statement.setString(1, player.toString());
                    statement.setLong(2, last);
                    statement.executeUpdate();
                }
            }
            return notices;
        });
    }

    public void pruneNotices(long olderThanEpochSecond) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("DELETE FROM bank_transfer_notices WHERE created_at < ?")) {
            statement.setLong(1, olderThanEpochSecond);
            statement.executeUpdate();
        }
    }

    /** False when the player turned incoming transfers off. */
    public boolean acceptsTransfers(UUID player) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT accept_transfers FROM bank_preferences WHERE uuid = ?")) {
            statement.setString(1, player.toString());
            try (ResultSet row = statement.executeQuery()) {
                return !row.next() || row.getInt(1) != 0;
            }
        }
    }

    /** Flips the setting and returns the new value. */
    public boolean toggleAcceptsTransfers(UUID player) throws SQLException {
        boolean accept = !acceptsTransfers(player);
        String upsert = mysql()
                ? "INSERT INTO bank_preferences (uuid, accept_transfers) VALUES (?, ?)"
                + " ON DUPLICATE KEY UPDATE accept_transfers = VALUES(accept_transfers)"
                : "INSERT INTO bank_preferences (uuid, accept_transfers) VALUES (?, ?)"
                + " ON CONFLICT(uuid) DO UPDATE SET accept_transfers = excluded.accept_transfers";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(upsert)) {
            statement.setString(1, player.toString());
            statement.setInt(2, accept ? 1 : 0);
            statement.executeUpdate();
        }
        return accept;
    }

    /**
     * The richest personal accounts. Shared (coop) accounts live in the same table and are told apart by their
     * depositors and transaction types.
     */
    public List<Leaderboard.Entry> richest(int limit) throws SQLException {
        // the shared-account checks run on a few more rows than needed instead of on every account
        String sql = "SELECT uuid, username, balance FROM (SELECT uuid, username, balance FROM player_banks"
                + " WHERE balance > 0 ORDER BY balance DESC, uuid LIMIT ?) b"
                + " WHERE NOT EXISTS (SELECT 1 FROM coop_contributions c WHERE c.account_id = b.uuid)"
                + " AND NOT EXISTS (SELECT 1 FROM shared_banks s WHERE s.id = b.uuid)"
                + " AND NOT EXISTS (SELECT 1 FROM bank_transactions t WHERE t.uuid = b.uuid AND t.type LIKE 'COOP%')"
                + " ORDER BY balance DESC, uuid LIMIT ?";
        List<Leaderboard.Entry> entries = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, limit * 2 + 50);
            statement.setInt(2, limit);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    entries.add(new Leaderboard.Entry(UUID.fromString(rows.getString("uuid")), rows.getString("username"),
                            rows.getDouble("balance")));
                }
            }
        }
        return entries;
    }

    // player_banks files from older builds; MySQL tables were always created with bonus_claimed
    private void addMissingColumns(Connection connection) throws SQLException {
        addColumn(connection, "bonus_claimed", mysql() ? "TINYINT NOT NULL DEFAULT 0" : "INTEGER NOT NULL DEFAULT 0");
        addColumn(connection, "min_balance_since_claim", mysql() ? "DOUBLE NULL" : "REAL");
        addColumn(connection, "version", mysql() ? "BIGINT NOT NULL DEFAULT 0" : "INTEGER NOT NULL DEFAULT 0");
    }

    private void addColumn(Connection connection, String column, String definition) throws SQLException {
        if (hasColumn(connection, "player_banks", column)) {
            return;
        }
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("ALTER TABLE player_banks ADD COLUMN " + column + " " + definition);
        }
        plugin.getLogger().info("Migrated player_banks: added " + column + " column.");
    }

    private static boolean hasColumn(Connection connection, String table, String column) throws SQLException {
        try (ResultSet columns = connection.getMetaData().getColumns(connection.getCatalog(), null, table, null)) {
            while (columns.next()) {
                if (column.equalsIgnoreCase(columns.getString("COLUMN_NAME"))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Creates the account if it is missing and never overwrites one that exists; a changed name only updates
     * the username. On a database failure it logs and throws {@link AccountLoadException}, so a failed read is
     * never mistaken for an empty account.
     */
    public BankAccount getOrCreateAccount(OfflinePlayer player, int startingLevel) {
        String name = player.getName();
        return getOrCreateAccount(new NewAccount(player.getUniqueId(), name == null ? "Unknown" : name, startingLevel, name != null));
    }

    public BankAccount getOrCreateAccount(NewAccount key) {
        try {
            return db.inTransaction(tx -> lockOrCreate(tx, key));
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not load bank account " + key.uuid() + ": " + exception.getMessage());
            throw new AccountLoadException(key.uuid(), exception);
        }
    }

    /** The account row could not be read or created. */
    public static final class AccountLoadException extends RuntimeException {
        public AccountLoadException(UUID uuid, Throwable cause) {
            super("Could not load bank account " + uuid, cause);
        }
    }

    public Optional<BankAccount> getAccount(UUID uuid) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(SELECT_ACCOUNT_SQL)) {
            statement.setString(1, uuid.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? Optional.of(readAccount(resultSet)) : Optional.empty();
            }
        } catch (SQLException exception) {
            // a failed read must not look like "no account": an export would then hand out an empty snapshot
            plugin.getLogger().severe("Could not load bank account " + uuid + ": " + exception.getMessage());
            throw new AccountLoadException(uuid, exception);
        }
    }

    /** The stored rows of these accounts in one connection; ids without a row are left out. */
    public List<BankAccount> getAccounts(Collection<UUID> ids) throws SQLException {
        List<BankAccount> accounts = new ArrayList<>(ids.size());
        List<UUID> idList = new ArrayList<>(ids);
        try (Connection connection = dataSource.getConnection()) {
            for (int from = 0; from < idList.size(); from += ACCOUNTS_PER_QUERY) {
                List<UUID> chunk = idList.subList(from, Math.min(idList.size(), from + ACCOUNTS_PER_QUERY));
                String sql = SELECT_ACCOUNT_COLUMNS + " WHERE uuid IN (" + String.join(", ", Collections.nCopies(chunk.size(), "?")) + ")";
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    for (int i = 0; i < chunk.size(); i++) {
                        statement.setString(i + 1, chunk.get(i).toString());
                    }
                    try (ResultSet resultSet = statement.executeQuery()) {
                        while (resultSet.next()) {
                            accounts.add(readAccount(resultSet));
                        }
                    }
                }
            }
        }
        return accounts;
    }

    /** Replaces every field of the account, as a profile swap does. Returns false (and logs) on failure. */
    public boolean saveAccount(BankAccount account) {
        NewAccount key = new NewAccount(account.uuid(), account.username(), account.level(), false);
        return change(key, current -> Change.write(account, List.of(), Boolean.TRUE)).isPresent();
    }

    /**
     * Runs a rule against one locked account row (created first when missing) and writes what it decided,
     * with its ledger rows, in the same transaction. Empty when the database failed; that is logged.
     */
    public <R> Optional<Change<R>> change(NewAccount key, Rule<R> rule) {
        return run(key.uuid().toString(), tx -> {
            return apply(tx, rule.decide(lockOrCreate(tx, key)));
        });
    }

    <R> Change<R> change(Tx tx, NewAccount key, Rule<R> rule) throws SQLException {
        return apply(tx, rule.decide(lockOrCreate(tx, key)));
    }

    /** Two accounts, locked in uuid order so two transfers in opposite directions cannot deadlock. */
    public <R> Optional<Change<R>> transfer(NewAccount first, NewAccount second, PairRule<R> rule) {
        return run(first.uuid() + " -> " + second.uuid(), tx -> {
            List<NewAccount> lockOrder = new ArrayList<>(List.of(first, second));
            lockOrder.sort(Comparator.comparing(key -> key.uuid().toString()));
            BankAccount lockedFirst = null;
            BankAccount lockedSecond = null;
            for (NewAccount key : lockOrder) {
                BankAccount locked = lockOrCreate(tx, key);
                if (key == first) {
                    lockedFirst = locked;
                } else {
                    lockedSecond = locked;
                }
            }
            return apply(tx, rule.decide(lockedFirst, lockedSecond));
        });
    }

    /** A shared account with its depositors, read inside the same locked transaction. */
    public <R> Optional<Change<R>> changeCoop(NewAccount key, CoopRule<R> rule) {
        return run(key.uuid().toString(), tx -> {
            return apply(tx, decide(tx, key, lockOrCreate(tx, key), rule));
        });
    }

    private <R> Change<R> decide(Tx tx, NewAccount key, BankAccount current, CoopRule<R> rule) throws SQLException {
        List<CoopContribution> depositors = depositors(tx, key.uuid());
        long nextSeq = depositors.stream().mapToLong(CoopContribution::seq).max().orElse(0L) + 1;
        return rule.decide(current, depositors.stream().filter(d -> d.amount() > CONTRIBUTION_EPSILON).toList(), nextSeq);
    }

    private <R> Optional<Change<R>> run(String what, TxRunner.Work<Change<R>> work) {
        try {
            return Optional.of(db.inTransaction(work));
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not save bank change for " + what + ": " + exception.getMessage());
            return Optional.empty();
        }
    }

    private BankAccount lockOrCreate(Tx tx, NewAccount key) throws SQLException {
        Optional<BankAccount> row = selectForUpdate(tx, key.uuid());
        if (row.isEmpty()) {
            String insert = tx.dialect().insertIgnore() + " INTO player_banks (uuid, username, balance, level,"
                    + " last_interest_claim, bonus_claimed, min_balance_since_claim, version) VALUES (?, ?, 0, ?, 0, 0, 0, 0)";
            try (PreparedStatement statement = tx.connection().prepareStatement(insert)) {
                statement.setString(1, key.uuid().toString());
                statement.setString(2, key.username());
                statement.setInt(3, key.level());
                statement.executeUpdate();
            }
            row = selectForUpdate(tx, key.uuid());
        }
        BankAccount account = row.orElseThrow(() -> new SQLException("Bank account " + key.uuid() + " is missing after insert"));
        if (key.rename() && !account.username().equalsIgnoreCase(key.username())) {
            try (PreparedStatement statement = tx.connection().prepareStatement(
                    "UPDATE player_banks SET username = ?, version = version + 1 WHERE uuid = ?")) {
                statement.setString(1, key.username());
                statement.setString(2, key.uuid().toString());
                statement.executeUpdate();
            }
            account = account.withUsername(key.username()).withVersion(account.version() + 1);
        }
        return account;
    }

    private Optional<BankAccount> selectForUpdate(Tx tx, UUID uuid) throws SQLException {
        try (PreparedStatement statement = tx.connection().prepareStatement(SELECT_ACCOUNT_SQL + tx.dialect().forUpdate())) {
            statement.setString(1, uuid.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? Optional.of(readAccount(resultSet)) : Optional.empty();
            }
        }
    }

    private static BankAccount readAccount(ResultSet resultSet) throws SQLException {
        return new BankAccount(
                UUID.fromString(resultSet.getString("uuid")),
                resultSet.getString("username"),
                resultSet.getDouble("balance"),
                resultSet.getInt("level"),
                resultSet.getLong("last_interest_claim"),
                resultSet.getInt("bonus_claimed") != 0,
                resultSet.getDouble("min_balance"),
                resultSet.getLong("version"));
    }

    // a locking read, so on MySQL it sees the last committed rows rather than the transaction's snapshot
    private List<CoopContribution> depositors(Tx tx, UUID account) throws SQLException {
        String sql = "SELECT account_id, member_uuid, member_name, amount, seq FROM coop_contributions"
                + " WHERE account_id = ? ORDER BY seq" + tx.dialect().forUpdate();
        List<CoopContribution> rows = new ArrayList<>();
        try (PreparedStatement statement = tx.connection().prepareStatement(sql)) {
            statement.setString(1, account.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    rows.add(new CoopContribution(
                            UUID.fromString(resultSet.getString("account_id")),
                            UUID.fromString(resultSet.getString("member_uuid")),
                            resultSet.getString("member_name"),
                            resultSet.getDouble("amount"),
                            resultSet.getLong("seq")));
                }
            }
        }
        return rows;
    }

    // returns the change with each written account carrying its new stored version
    private <R> Change<R> apply(Tx tx, Change<R> change) throws SQLException {
        if (!change.written()) {
            return change;
        }
        Connection connection = tx.connection();
        List<BankAccount> stored = new ArrayList<>(change.accounts().size());
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_ACCOUNT_SQL);
             PreparedStatement versionStatement = connection.prepareStatement(SELECT_VERSION_SQL)) {
            for (BankAccount account : change.accounts()) {
                statement.setString(1, account.username());
                statement.setDouble(2, account.balance());
                statement.setInt(3, account.level());
                statement.setLong(4, account.lastInterestClaim());
                statement.setInt(5, account.bonusClaimed() ? 1 : 0);
                statement.setDouble(6, account.minBalanceSinceClaim());
                statement.setString(7, account.uuid().toString());
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("Bank account " + account.uuid() + " was not locked before writing");
                }
                versionStatement.setString(1, account.uuid().toString());
                try (ResultSet row = versionStatement.executeQuery()) {
                    if (!row.next()) {
                        throw new SQLException("Bank account " + account.uuid() + " is missing after writing");
                    }
                    stored.add(account.withVersion(row.getLong(1)));
                }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(INSERT_TRANSACTION_SQL)) {
            for (Ledger row : change.ledger()) {
                bindTransaction(statement, row.account(), row.type(), row.amount(), row.balanceAfter(), row.note());
                statement.executeUpdate();
            }
        }
        applyContributionChanges(connection, tx.dialect(), change.contributions());
        if (change.payment() != null) {
            insertPayment(connection, change.payment());
        }
        return new Change<>(List.copyOf(stored), change.ledger(), change.contributions(), change.result(), change.payment());
    }

    private void applyContributionChanges(Connection connection, Dialect dialect, List<CoopContribution> changes) throws SQLException {
        if (changes.isEmpty()) {
            return;
        }
        String add = dialect == Dialect.MYSQL
                ? "INSERT INTO coop_contributions (account_id, member_uuid, member_name, amount, seq) VALUES (?, ?, ?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE amount = amount + VALUES(amount), member_name = VALUES(member_name)"
                : "INSERT INTO coop_contributions (account_id, member_uuid, member_name, amount, seq) VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT(account_id, member_uuid) DO UPDATE SET amount = coop_contributions.amount + excluded.amount, "
                + "member_name = excluded.member_name";
        String subtract = "UPDATE coop_contributions SET amount = amount + ? WHERE account_id = ? AND member_uuid = ?";
        String dropEmpty = "DELETE FROM coop_contributions WHERE account_id = ? AND member_uuid = ? AND amount <= ?";
        try (PreparedStatement addStatement = connection.prepareStatement(add);
             PreparedStatement subtractStatement = connection.prepareStatement(subtract);
             PreparedStatement dropStatement = connection.prepareStatement(dropEmpty)) {
            for (CoopContribution change : changes) {
                String accountId = change.account().toString();
                String member = change.member().toString();
                if (change.amount() > 0.0) {
                    addStatement.setString(1, accountId);
                    addStatement.setString(2, member);
                    addStatement.setString(3, change.memberName() == null ? "" : change.memberName());
                    addStatement.setDouble(4, change.amount());
                    addStatement.setLong(5, change.seq());
                    addStatement.executeUpdate();
                } else {
                    subtractStatement.setDouble(1, change.amount());
                    subtractStatement.setString(2, accountId);
                    subtractStatement.setString(3, member);
                    subtractStatement.executeUpdate();
                    dropStatement.setString(1, accountId);
                    dropStatement.setString(2, member);
                    dropStatement.setDouble(3, CONTRIBUTION_EPSILON);
                    dropStatement.executeUpdate();
                }
            }
        }
    }

    /** Copies legacy {@code shared_banks} rows into {@code player_banks}. Idempotent. */
    public void migrateSharedAccountsToPlayerBanks(int startingLevel) {
        String sql = "INSERT INTO player_banks (uuid, username, balance, level, last_interest_claim, bonus_claimed, min_balance_since_claim) "
                + "SELECT id, label, balance, ?, 0, 0, balance FROM shared_banks "
                + "WHERE id NOT IN (SELECT uuid FROM player_banks)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, startingLevel);
            int moved = statement.executeUpdate();
            if (moved > 0) {
                plugin.getLogger().info("Migrated " + moved + " shared bank account(s) into player_banks.");
            }
        } catch (SQLException exception) {
            // shared_banks does not exist on a fresh install
            plugin.getLogger().fine("No shared_banks migration needed: " + exception.getMessage());
        }
    }

    public double getSharedBalance(UUID id) {
        String sql = "SELECT balance FROM shared_banks WHERE id = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, id.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getDouble("balance") : 0.0;
            }
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not load shared bank " + id + ": " + exception.getMessage());
            return 0.0;
        }
    }

    /** Shared balance and its ledger row in one DB transaction. */
    public boolean saveSharedWithTransaction(UUID id, String label, double newBalance,
                                             String type, double amount, String note) {
        String upsert = mysql()
                ? "INSERT INTO shared_banks (id, label, balance) VALUES (?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE label = VALUES(label), balance = VALUES(balance)"
                : "INSERT INTO shared_banks (id, label, balance) VALUES (?, ?, ?) "
                + "ON CONFLICT(id) DO UPDATE SET label = excluded.label, balance = excluded.balance";
        try {
            return db.inTransaction(tx -> {
                try (PreparedStatement statement = tx.connection().prepareStatement(upsert)) {
                    statement.setString(1, id.toString());
                    statement.setString(2, label == null ? "" : label);
                    statement.setDouble(3, newBalance);
                    statement.executeUpdate();
                }
                try (PreparedStatement transactionStatement = tx.connection().prepareStatement(INSERT_TRANSACTION_SQL)) {
                    bindTransaction(transactionStatement, id, type, amount, newBalance, note);
                    transactionStatement.executeUpdate();
                }
                return true;
            });
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not save shared bank " + id + ": " + exception.getMessage());
            return false;
        }
    }

    private void bindTransaction(PreparedStatement statement, UUID uuid, String type, double amount, double balanceAfter, String note) throws SQLException {
        statement.setString(1, uuid.toString());
        statement.setString(2, type);
        statement.setDouble(3, amount);
        statement.setDouble(4, balanceAfter);
        statement.setLong(5, Instant.now().getEpochSecond());
        statement.setString(6, note == null ? "" : note);
    }

    public List<BankTransaction> getRecentTransactions(UUID uuid, int limit) {
        return getRecentTransactions(uuid, null, limit, 0);
    }

    /** Newest first. type: a stored type id such as DEPOSIT, or null for all. */
    public List<BankTransaction> getRecentTransactions(UUID uuid, String type, int limit, int offset) {
        String sql = "SELECT id, type, amount, balance_after, created_at, note FROM bank_transactions WHERE uuid = ?"
                + (type == null ? "" : " AND type = ?") + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?";
        List<BankTransaction> transactions = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            int parameter = 1;
            statement.setString(parameter++, uuid.toString());
            if (type != null) {
                statement.setString(parameter++, type);
            }
            statement.setInt(parameter++, Math.max(1, limit));
            statement.setInt(parameter, Math.max(0, offset));
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    transactions.add(new BankTransaction(
                            resultSet.getLong("id"),
                            resultSet.getString("type"),
                            resultSet.getDouble("amount"),
                            resultSet.getDouble("balance_after"),
                            resultSet.getLong("created_at"),
                            resultSet.getString("note")
                    ));
                }
            }
        } catch (SQLException exception) {
            plugin.getLogger().severe("Could not load recent bank transactions for " + uuid + ": " + exception.getMessage());
        }
        return transactions;
    }

    /** Accounts with more than maxPerPlayer ledger rows. */
    public List<String> accountsOverTransactionLimit(int maxPerPlayer) {
        List<String> accounts = new ArrayList<>();
        if (maxPerPlayer <= 0) {
            return accounts;
        }
        String sql = "SELECT uuid FROM bank_transactions GROUP BY uuid HAVING COUNT(*) > ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, maxPerPlayer);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    accounts.add(resultSet.getString(1));
                }
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not find bank transactions to prune: " + exception.getMessage());
        }
        return accounts;
    }

    // keeps each account's newest maxPerPlayer rows; one short delete per account instead of one over the whole table
    public int pruneTransactions(List<String> accounts, int maxPerPlayer) {
        if (maxPerPlayer <= 0 || accounts.isEmpty()) {
            return 0;
        }
        String cutoffSql = "SELECT created_at, id FROM bank_transactions WHERE uuid = ?"
                + " ORDER BY created_at DESC, id DESC LIMIT 1 OFFSET ?";
        String deleteSql = "DELETE FROM bank_transactions WHERE uuid = ?"
                + " AND (created_at < ? OR (created_at = ? AND id <= ?))";
        int removed = 0;
        try (Connection connection = dataSource.getConnection();
             PreparedStatement cutoff = connection.prepareStatement(cutoffSql);
             PreparedStatement delete = connection.prepareStatement(deleteSql)) {
            for (String account : accounts) {
                cutoff.setString(1, account);
                cutoff.setInt(2, maxPerPlayer);
                long createdAt;
                long id;
                try (ResultSet resultSet = cutoff.executeQuery()) {
                    if (!resultSet.next()) {
                        continue;
                    }
                    createdAt = resultSet.getLong(1);
                    id = resultSet.getLong(2);
                }
                delete.setString(1, account);
                delete.setLong(2, createdAt);
                delete.setLong(3, createdAt);
                delete.setLong(4, id);
                removed += delete.executeUpdate();
            }
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not prune bank transactions: " + exception.getMessage());
        }
        return removed;
    }

    /** {@code null} on MySQL. */
    public File getDatabaseFile() {
        return databaseFile;
    }

    /** SQLite backup via VACUUM INTO. Returns false on MySQL. */
    public boolean backupTo(Path targetPath) {
        if (targetPath == null) {
            return false;
        }
        if (mysql()) {
            plugin.getLogger().warning("'/bank admin backup' is only available on SQLite storage; use your MySQL tooling instead.");
            return false;
        }
        String escapedPath = targetPath.toAbsolutePath().toString().replace("'", "''");
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("VACUUM INTO '" + escapedPath + "'");
            return true;
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not create SQLite backup: " + exception.getMessage());
            return false;
        }
    }

    public void close() {
        if (pool == null) {
            return;
        }
        if (!mysql()) {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            } catch (SQLException ignored) {
                // best effort: keep the -wal file from growing
            }
        }
        pool.close();
        pool = null;
        dataSource = null;
    }
}
