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
 */
public record Payment(UUID id, String server, UUID account, UUID player, String playerName, Kind kind, State state,
                      double amount, double purseBefore, String economy, long createdAt) {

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
    }

    /**
     * REFUND: the account did not take the money, so the purse gets it back. OWED: the purse refused that refund.
     * HELD: nobody can tell from here where the money is. OWED and HELD are for staff only.
     */
    public enum State { OPEN, REFUND, OWED, HELD }

    /** What a purse seen after a restart says about a payment the server never finished. */
    public enum Verdict { NOTHING_MISSING, MISSING, UNCLEAR }

    public Payment withAmount(double newAmount) {
        return new Payment(id, server, account, player, playerName, kind, state, newAmount, purseBefore, economy, createdAt);
    }

    /** A second payment that gives the first one back. */
    public Payment refund() {
        return new Payment(UUID.randomUUID(), server, account, player, playerName, kind, State.REFUND, amount, purseBefore,
                economy, createdAt);
    }

    /**
     * Compares the purse as the economy saved it with the purse before the payment. Only an exact match counts:
     * either way purse and bank then add up to what the player had before the payment.
     */
    public Verdict judge(double purseNow, String economyNow) {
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
