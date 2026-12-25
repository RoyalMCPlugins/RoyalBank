package com.mystipixel.royalbank.data;

import java.util.UUID;

/**
 * Money on its way between a purse and an account. The row exists from before the first side changes until
 * after the second one has, so a row that is still there names money that may be on neither side.
 *
 * @param server the server that started it
 * @param account the account it is paid into or out of
 * @param purseBefore the player's purse just before the payment
 * @param economy the name of the Vault economy the purse belongs to
 * @param levelFrom with levelTo: an upgrade that also costs items, taken after it is saved; both 0 for anything else
 */
public record Payment(UUID id, String server, UUID account, UUID player, String playerName, Kind kind, State state,
                      double amount, double purseBefore, String economy, long createdAt, int levelFrom, int levelTo) {

    public Payment(UUID id, String server, UUID account, UUID player, String playerName, Kind kind, State state,
                   double amount, double purseBefore, String economy, long createdAt) {
        this(id, server, account, player, playerName, kind, state, amount, purseBefore, economy, createdAt, 0, 0);
    }

    public enum Kind {
        DEPOSIT(true, false), UPGRADE(true, false), SHARED_DEPOSIT(true, true), SHARED_UPGRADE(true, true),
        WITHDRAW(false, false), INTEREST(false, false), SHARED_WITHDRAW(false, true);

        private final boolean fromPurse;
        private final boolean shared;

        Kind(boolean fromPurse, boolean shared) {
            this.fromPurse = fromPurse;
            this.shared = shared;
        }

        /** The purse pays first; otherwise the account does. */
        public boolean fromPurse() {
            return fromPurse;
        }

        public boolean shared() {
            return shared;
        }

        public boolean upgrade() {
            return this == UPGRADE || this == SHARED_UPGRADE;
        }
    }

    /**
     * REFUND: the account did not take the money, so the purse gets it back. OWED: the purse refused that refund.
     * HELD: nobody can tell from here where the money is. ITEMS: the upgrade is saved, its items are not taken yet;
     * ITEMS_HELD: nobody can tell whether they were. OWED, HELD and ITEMS_HELD are for staff only.
     * SETTLED: staff decided while the server that started it may still be working on it; the row tells that server.
     */
    public enum State {
        OPEN, REFUND, OWED, HELD, ITEMS, ITEMS_HELD, SETTLED;

        /** The server that started it goes on with it by itself. */
        public boolean running() {
            return this == OPEN || this == REFUND || this == ITEMS;
        }

        public boolean items() {
            return this == ITEMS || this == ITEMS_HELD;
        }
    }

    /** What a purse seen after a restart says about a payment the server never finished. */
    public enum Verdict { NOTHING_MISSING, MISSING, UNCLEAR }

    public Payment withAmount(double newAmount) {
        return new Payment(id, server, account, player, playerName, kind, state, newAmount, purseBefore, economy, createdAt,
                levelFrom, levelTo);
    }

    public Payment withState(State newState) {
        return new Payment(id, server, account, player, playerName, kind, newState, amount, purseBefore, economy, createdAt,
                levelFrom, levelTo);
    }

    public Payment withLevels(int from, int to) {
        return new Payment(id, server, account, player, playerName, kind, state, amount, purseBefore, economy, createdAt, from, to);
    }

    /**
     * Compares the purse as the economy saved it with the purse before the payment. Only an exact match counts:
     * either way purse and bank then add up to what the player had before the payment.
     */
    public Verdict judge(double purseNow, String economyNow) {
        if (state.items()) {
            return Verdict.UNCLEAR;
        }
        if (amount <= 0.0) {
            return Verdict.NOTHING_MISSING;
        }
        if (state == State.OWED || state == State.HELD || !economy.equals(economyNow)) {
            return Verdict.UNCLEAR;
        }
        double tolerance = Math.min(0.005, amount / 4.0);
        double whole = kind.fromPurse() ? purseBefore : purseBefore + amount;
        if (Math.abs(purseNow - whole) < tolerance) {
            return Verdict.NOTHING_MISSING;
        }
        // an economy may also answer 0 for a purse it has not loaded, so an empty purse proves nothing
        return purseNow > 0.0 && Math.abs(purseNow - (whole - amount)) < tolerance ? Verdict.MISSING : Verdict.UNCLEAR;
    }
}
