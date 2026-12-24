package com.mystipixel.royalbank.hooks;

import com.mystipixel.royalbank.service.BankService;
import com.mystipixel.royalbank.service.Leaderboard;
import com.mystipixel.royalbank.config.BankLevel;
import com.mystipixel.royalbank.data.BankAccount;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class RoyalBankPlaceholderExpansion extends PlaceholderExpansion {
    private static final Pattern TOP = Pattern.compile("top_(\\d{1,4})_(name|balance|balance_short)");

    private final JavaPlugin plugin;
    private final BankService bankService;
    private final Leaderboard leaderboard;

    public RoyalBankPlaceholderExpansion(JavaPlugin plugin, BankService bankService, Leaderboard leaderboard) {
        this.plugin = plugin;
        this.leaderboard = leaderboard;
        this.bankService = bankService;
    }

    @Override
    public @NotNull String getIdentifier() {
        return "royalbank";
    }

    @Override
    public @NotNull String getAuthor() {
        return "Mystipixel";
    }

    @Override
    public @NotNull String getVersion() {
        return plugin.getDescription().getVersion();
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public @Nullable String onRequest(OfflinePlayer offlinePlayer, @NotNull String params) {
        Matcher top = TOP.matcher(params.toLowerCase(Locale.ROOT));
        if (top.matches()) {
            return top(Integer.parseInt(top.group(1)), top.group(2));
        }
        if (!(offlinePlayer instanceof Player player)) {
            return "";
        }

        // PlaceholderAPI may call this async, so only the cache is read; it is filled at login
        try {
            Optional<BankAccount> cached = bankService.getCachedAccount(player.getUniqueId());
            if (cached.isEmpty()) {
                return "";
            }
            BankAccount account = cached.get();
            BankLevel level = bankService.getEffectiveLevel(account.level());
            double bankSpace = Math.max(0.0, level.maxBalance() - account.balance());

            return switch (params.toLowerCase()) {
                case "balance" -> bankService.money(account.balance());
                case "balance_short" -> bankService.shortMoney(account.balance());
                case "rank" -> leaderboard.rank(player.getUniqueId()).stream().mapToObj(String::valueOf).findFirst().orElse("-");
                case "balance_raw" -> String.valueOf(account.balance());
                case "level" -> String.valueOf(level.level());
                case "level_name" -> level.name();
                case "max_balance" -> bankService.money(level.maxBalance());
                case "max_balance_raw" -> String.valueOf(level.maxBalance());
                case "bank_space" -> bankService.money(bankSpace);
                case "bank_space_raw" -> String.valueOf(bankSpace);
                case "next_interest" -> bankService.money(bankService.nextInterest(player, account, level));
                case "next_interest_raw" -> String.valueOf(bankService.nextInterest(player, account, level));
                case "interest_time" -> bankService.getInterestTimeRemaining(player);
                case "max_interest" -> bankService.money(level.maxInterest());
                // Vault read; common providers allow it async, and a failure renders as empty
                case "combined_balance" -> bankService.money(account.balance() + bankService.getWalletBalance(player));
                default -> null;
            };
        } catch (RuntimeException exception) {
            return "";
        }
    }

    // top_1_name, top_1_balance, top_1_balance_short; "-" for a place nobody holds
    private String top(int place, String what) {
        List<Leaderboard.Entry> entries = leaderboard.entries();
        if (place < 1 || place > entries.size()) {
            return "-";
        }
        Leaderboard.Entry entry = entries.get(place - 1);
        return switch (what) {
            case "name" -> entry.username();
            case "balance" -> bankService.money(entry.balance());
            default -> bankService.shortMoney(entry.balance());
        };
    }
}
