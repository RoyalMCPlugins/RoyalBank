package com.mystipixel.royalbank.api.event;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

import java.util.UUID;

/** A bank account was upgraded and paid for. The player is the one who paid. */
public final class BankUpgradeEvent extends PlayerEvent {

    private static final HandlerList HANDLERS = new HandlerList();

    private final UUID accountId;
    private final int newLevel;
    private final double cost;

    public BankUpgradeEvent(Player player, UUID accountId, int newLevel, double cost) {
        super(player);
        this.accountId = accountId;
        this.newLevel = newLevel;
        this.cost = cost;
    }

    /** The player's own id, or the shared account's. */
    public UUID getAccountId() {
        return accountId;
    }

    public int getNewLevel() {
        return newLevel;
    }

    public double getCost() {
        return cost;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
