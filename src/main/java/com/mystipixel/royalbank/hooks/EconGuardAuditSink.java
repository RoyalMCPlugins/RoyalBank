package com.mystipixel.royalbank.hooks;

import com.mystipixel.royalbank.service.AuditSink;
import com.mystipixel.royalcommon.hooks.EconGuardReporter;

import java.util.UUID;
import java.util.logging.Logger;

public final class EconGuardAuditSink implements AuditSink {

    private static final String SOURCE_BANK = "bank";

    private final EconGuardReporter econGuard;

    public EconGuardAuditSink(Logger logger) {
        this.econGuard = new EconGuardReporter(logger);
    }

    /** False when EconGuard is missing or has no matching record(...) bridge, so nothing would be reported. */
    public boolean isBound() {
        return econGuard.isPresent();
    }

    @Override
    public void record(UUID uuid, String username, String action, double amount, double oldBalance, double newBalance,
                       boolean incoming, UUID counterparty, String counterpartyName) {
        econGuard.record(uuid, username, SOURCE_BANK, action, amount, incoming, newBalance,
                counterparty, counterpartyName, null, null);
    }

    // never incoming: EconGuard would count a refund by staff as the player's own fast growth
    @Override
    public void recordAdmin(UUID uuid, String username, String action, double oldBalance, double newBalance, String staff) {
        econGuard.record(uuid, username, SOURCE_BANK, action, Math.abs(newBalance - oldBalance), false,
                newBalance, null, null, null, "by " + staff);
    }
}
