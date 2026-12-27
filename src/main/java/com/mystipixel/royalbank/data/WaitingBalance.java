package com.mystipixel.royalbank.data;

import java.util.UUID;

/**
 * Money that has left a player's RoyalBank account and is not in RoyalSkyblock's bank yet.
 *
 * @param profile   the profile it goes to; null while there is none for it
 * @param reference what RoyalSkyblock knows this payment by. It credits one reference at most once, so asking again
 *                  with the same one is safe, and it only changes once an answer is written down here
 * @param asked     RoyalSkyblock was asked to credit it and its answer is not written down: it may be in the bank
 * @param server    the server that last worked on it
 * @param createdAt epoch seconds
 */
public record WaitingBalance(UUID id, UUID player, String playerName, UUID profile, double amount, String reference,
                             boolean asked, String server, long createdAt) {

    public String shortId() {
        return id.toString().substring(0, 8);
    }
}
