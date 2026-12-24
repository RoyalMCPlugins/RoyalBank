package com.mystipixel.royalbank.api.event;

import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

/**
 * An interest claim is about to run. Cancelling it pays nothing and leaves the claim available. The multiplier
 * scales the interest rate; the level's and the global interest caps still apply afterwards.
 */
public final class BankInterestEvent extends PlayerEvent implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final double expectedAmount;
    private final boolean manual;
    private double multiplier = 1.0;
    private boolean cancelled;

    public BankInterestEvent(Player player, double expectedAmount, boolean manual) {
        super(player);
        this.expectedAmount = expectedAmount;
        this.manual = manual;
    }

    /**
     * What the claim should pay before this event's multiplier. The amount paid is worked out from the stored
     * account, so it can differ when the balance changes at the same moment or the bank has less space.
     */
    public double getExpectedAmount() {
        return expectedAmount;
    }

    /** False for a claim made by joining or by the timer. */
    public boolean isManual() {
        return manual;
    }

    public double getMultiplier() {
        return multiplier;
    }

    /** @param multiplier 0 or more */
    public void setMultiplier(double multiplier) {
        if (!Double.isFinite(multiplier) || multiplier < 0.0) {
            throw new IllegalArgumentException("multiplier must be 0 or more: " + multiplier);
        }
        this.multiplier = multiplier;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
