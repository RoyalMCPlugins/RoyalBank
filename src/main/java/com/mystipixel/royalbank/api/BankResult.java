package com.mystipixel.royalbank.api;

/**
 * @param key the messages.yml key of the answer, such as {@code deposit.bank-full}; stable, so code can compare it
 * @param message the same answer as colour-coded text for the player, without the plugin's prefix
 */
public record BankResult(boolean success, String key, String message) {
}
