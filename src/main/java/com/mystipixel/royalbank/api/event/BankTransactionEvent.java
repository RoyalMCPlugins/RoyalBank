package com.mystipixel.royalbank.api.event;

import org.bukkit.Bukkit;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.UUID;

/** Money in a bank account changed. Fired after the change is saved, on the main thread; it cannot be undone. */
public final class BankTransactionEvent extends Event {

    /** SHARED_* are bank accounts run through the API, such as a coop's. */
    public enum Kind {
        DEPOSIT, FIRST_DEPOSIT_BONUS, WITHDRAW, TRANSFER_SENT, TRANSFER_RECEIVED, INTEREST, INTEREST_TO_PURSE,
        SHARED_DEPOSIT, SHARED_WITHDRAW, ADMIN
    }

    private static final HandlerList HANDLERS = new HandlerList();

    private final Kind kind;
    private final UUID accountId;
    private final UUID playerId;
    private final double amount;
    private final double balanceBefore;
    private final double balanceAfter;
    private final UUID otherPlayerId;

    public BankTransactionEvent(Kind kind, UUID accountId, UUID playerId, double amount, double balanceBefore,
                                double balanceAfter, UUID otherPlayerId) {
        super(!Bukkit.isPrimaryThread());
        this.kind = kind;
        this.accountId = accountId;
        this.playerId = playerId;
        this.amount = amount;
        this.balanceBefore = balanceBefore;
        this.balanceAfter = balanceAfter;
        this.otherPlayerId = otherPlayerId;
    }

    public Kind getKind() {
        return kind;
    }

    /** The account that changed: the player's own id, or the shared account's. */
    public UUID getAccountId() {
        return accountId;
    }

    /** The account's owner, or the member who moved money of a shared account. May be offline. */
    public UUID getPlayerId() {
        return playerId;
    }

    /** The money moved, never negative. */
    public double getAmount() {
        return amount;
    }

    public double getBalanceBefore() {
        return balanceBefore;
    }

    public double getBalanceAfter() {
        return balanceAfter;
    }

    /** The other side of a transfer, otherwise null. */
    public UUID getOtherPlayerId() {
        return otherPlayerId;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
