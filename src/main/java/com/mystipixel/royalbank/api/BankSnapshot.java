package com.mystipixel.royalbank.api;

/**
 * An account's mutable state, without its id or owner name. A profile plugin can store one per profile
 * and swap it in on a profile switch.
 */
public record BankSnapshot(double balance, int level, long lastInterestClaim, boolean bonusClaimed) {
}
