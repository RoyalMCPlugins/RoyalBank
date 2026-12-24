package com.mystipixel.royalbank.service;

import com.mystipixel.royalbank.data.BankDatabase;
import com.mystipixel.royalcommon.storage.DbExecutor;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;

/** The richest personal accounts, read every few minutes so /bank top and placeholders cost nothing. */
public final class Leaderboard {

    public record Entry(UUID uuid, String username, double balance) {
    }

    private static final int MAX_SIZE = 1000;

    private final JavaPlugin plugin;
    private final BankDatabase database;
    private final DbExecutor db;
    private volatile List<Entry> entries = List.of();
    private volatile boolean enabled;
    private BukkitTask timer;

    public Leaderboard(JavaPlugin plugin, BankDatabase database, DbExecutor db) {
        this.plugin = plugin;
        this.database = database;
        this.db = db;
    }

    /** Starts it as config.yml says; again after a reload. */
    public void start() {
        stop();
        FileConfiguration config = plugin.getConfig();
        enabled = config.getBoolean("leaderboard.enabled", false);
        if (!enabled) {
            entries = List.of();
            return;
        }
        long ticks = Math.max(10L, config.getLong("leaderboard.refresh-seconds", 300L)) * 20L;
        timer = plugin.getServer().getScheduler().runTaskTimer(plugin, this::refresh, 20L, ticks);
    }

    public void stop() {
        if (timer != null) {
            timer.cancel();
            timer = null;
        }
    }

    void refresh() {
        int size = Math.max(1, Math.min(MAX_SIZE, plugin.getConfig().getInt("leaderboard.size", 100)));
        db.submit("read the richest bank accounts", () -> database.richest(size)).whenComplete((read, failure) -> {
            // a failed read is logged by the database thread and keeps the last list
            if (failure == null && enabled) {
                entries = List.copyOf(read);
            }
        });
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Richest first. Safe from any thread. */
    public List<Entry> entries() {
        return entries;
    }

    /** 1 for the richest; empty for a player below the last place. */
    public OptionalInt rank(UUID player) {
        List<Entry> current = entries;
        for (int i = 0; i < current.size(); i++) {
            if (current.get(i).uuid().equals(player)) {
                return OptionalInt.of(i + 1);
            }
        }
        return OptionalInt.empty();
    }
}
