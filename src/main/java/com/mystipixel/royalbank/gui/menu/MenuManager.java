package com.mystipixel.royalbank.gui.menu;

import com.mystipixel.royalbank.config.TextFile;
import com.mystipixel.royalcommon.config.ConfigFile;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Loads (and, on first run, writes out) the bank's {@code gui/*.yml} menu templates. Reloadable. */
public final class MenuManager {

    // match the gui/<id>.yml file names and the open_menu effect's menu arg
    public static final String MAIN = "main";
    public static final String DEPOSIT = "deposit";
    public static final String WITHDRAW = "withdraw";
    public static final String TRANSACTIONS = "transactions";
    public static final String CONFIRM_UPGRADE = "confirm-upgrade";

    private static final String[] MENUS = {MAIN, DEPOSIT, WITHDRAW, TRANSACTIONS, CONFIRM_UPGRADE};

    private final Map<String, TextFile> files = new LinkedHashMap<>();
    private final Map<String, MenuTemplate> byId = new LinkedHashMap<>();

    public MenuManager(JavaPlugin plugin) {
        for (String id : MENUS) {
            TextFile file = new TextFile(plugin, "gui/" + id + ".yml");
            files.put(id, file);
            byId.put(id, MenuTemplate.of(file.yaml(), 4));
        }
    }

    /** Menus whose file does not parse keep their old layout; returns one line about each. */
    public List<String> reload() {
        List<String> problems = new ArrayList<>();
        files.forEach((id, file) -> {
            ConfigFile.Reload result = file.reload();
            if (result.ok()) {
                byId.put(id, MenuTemplate.of(file.yaml(), 4));
            } else {
                problems.add(result.problem());
            }
        });
        return problems;
    }

    public MenuTemplate get(String id) {
        return byId.get(id);
    }
}
