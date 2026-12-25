package com.mystipixel.royalbank.config;

import com.mystipixel.royalcommon.config.ConfigProblems;
import com.mystipixel.royalcommon.config.StrictValues;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class LevelManager {
    private static final Pattern ECO_STYLE = Pattern.compile("([^\\s:]+:[^\\s:]+)\\s+(\\d+)");

    private final JavaPlugin plugin;
    // immutable snapshot swapped on reload, so async readers (PlaceholderAPI) never see a half-built map
    private volatile Map<Integer, BankLevel> levels = Collections.emptyMap();
    private volatile Set<Integer> brokenUpgrades = Set.of();
    private volatile List<String> problems = new ArrayList<>();

    public LevelManager(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Reads the levels from config.yml. When no valid level is found the levels already loaded are kept, so a
     * broken reload never leaves the bank without levels. Returns false in that case.
     */
    public boolean reload() {
        List<String> found = new ArrayList<>();
        Set<Integer> broken = new HashSet<>();
        problems = found;
        Map<Integer, BankLevel> newLevels = new LinkedHashMap<>();
        FileConfiguration config = plugin.getConfig();
        ConfigurationSection section = config.getConfigurationSection("levels");
        if (section == null) {
            problem("No levels section found in config.yml.");
            return keepOrClear(newLevels, broken);
        }

        for (String key : section.getKeys(false)) {
            int levelNumber;
            try {
                levelNumber = Integer.parseInt(key);
            } catch (NumberFormatException exception) {
                problem("Skipping bank level with non-number key: " + key);
                continue;
            }

            ConfigurationSection levelSection = section.getConfigurationSection(key);
            if (levelSection == null) {
                continue;
            }

            List<ItemRequirement> requirements = loadRequirements(levelSection.getConfigurationSection("upgrade-cost"));
            ConfigProblems costProblems = new ConfigProblems("config.yml levels." + levelNumber);
            double moneyCost = StrictValues.cost(levelSection, "upgrade-cost.money", costProblems).orElse(0.0);
            costProblems.lines().forEach(this::problem);
            if (requirements == null || !costProblems.isEmpty()) {
                // a mistyped cost must not make the upgrade cheaper
                problem("Upgrades to bank level " + levelNumber + " are disabled until its upgrade-cost is fixed.");
                broken.add(levelNumber);
                requirements = Collections.emptyList();
            }
            double fallbackInterestPercent = levelSection.getDouble("daily-interest-percent", 0.0);
            double maxBalance = levelSection.getDouble("max-balance", 0.0);
            BankLevel bankLevel = new BankLevel(
                    levelNumber,
                    levelSection.getString("name", "Level " + levelNumber),
                    maxBalance,
                    fallbackInterestPercent,
                    levelSection.getDouble("max-interest", plugin.getConfig().getDouble("settings.max-daily-interest.amount", 50000.0)),
                    moneyCost,
                    requirements,
                    loadInterestTranches(levelSection.getConfigurationSection("interest-tranches"), fallbackInterestPercent, maxBalance)
            );
            newLevels.put(levelNumber, bankLevel);
        }
        return keepOrClear(newLevels, broken);
    }

    private boolean keepOrClear(Map<Integer, BankLevel> newLevels, Set<Integer> broken) {
        if (newLevels.isEmpty() && !levels.isEmpty()) {
            problem("No valid bank levels were found, so the levels loaded before are kept.");
            return false;
        }
        this.brokenUpgrades = Set.copyOf(broken);
        this.levels = Collections.unmodifiableMap(newLevels);
        return !newLevels.isEmpty();
    }

    /** True when the upgrade-cost of this level could not be read, so upgrading to it is refused. */
    public boolean isUpgradeDisabled(int level) {
        return brokenUpgrades.contains(level);
    }

    /** The warnings of the last reload, for the sender of /bank reload. */
    public List<String> getProblems() {
        return List.copyOf(problems);
    }

    private void problem(String message) {
        problems.add(message);
        plugin.getLogger().warning(message);
    }

    private List<InterestTranche> loadInterestTranches(ConfigurationSection section, double fallbackInterestPercent, double maxBalance) {
        if (section == null) {
            if (fallbackInterestPercent <= 0.0) {
                return Collections.emptyList();
            }
            // bounded by max-balance like explicit tranches, so no interest on balance the account can't hold
            double upper = maxBalance > 0.0 ? maxBalance : Double.MAX_VALUE;
            return List.of(new InterestTranche(0.0, upper, fallbackInterestPercent));
        }

        List<InterestTranche> tranches = new ArrayList<>();
        for (String key : section.getKeys(false)) {
            ConfigurationSection trancheSection = section.getConfigurationSection(key);
            if (trancheSection == null) {
                continue;
            }
            double from = trancheSection.getDouble("from", 0.0);
            double to = trancheSection.getDouble("to", 0.0);
            double percent = trancheSection.getDouble("percent", 0.0);
            if (to <= from || percent <= 0.0) {
                problem("Skipping invalid interest tranche " + key + ": from=" + from + ", to=" + to + ", percent=" + percent);
                continue;
            }
            tranches.add(new InterestTranche(from, to, percent));
        }
        return tranches.stream().sorted(Comparator.comparingDouble(InterestTranche::from)).toList();
    }

    private List<ItemRequirement> loadRequirements(ConfigurationSection upgradeSection) {
        if (upgradeSection == null || !upgradeSection.isList("items")) {
            return Collections.emptyList();
        }

        // null when any line is invalid
        List<ItemRequirement> requirements = new ArrayList<>();
        List<?> rawItems = upgradeSection.getList("items", Collections.emptyList());
        boolean valid = true;
        for (Object rawItem : rawItems) {
            ItemRequirement requirement = parseRequirement(rawItem);
            if (requirement != null) {
                requirements.add(requirement);
            } else {
                valid = false;
            }
        }
        return valid ? requirements : null;
    }

    private ItemRequirement parseRequirement(Object rawItem) {
        if (rawItem instanceof String stringRequirement) {
            return parseNamespacedRequirement(stringRequirement);
        }
        if (!(rawItem instanceof Map<?, ?> itemMap)) {
            problem("Invalid upgrade item with unsupported format: " + rawItem);
            return null;
        }

        Object shorthand = itemMap.containsKey("item") ? itemMap.get("item") : itemMap.get("requirement");
        if (shorthand != null) {
            return parseNamespacedRequirement(String.valueOf(shorthand));
        }

        Object rawType = itemMap.containsKey("type") ? itemMap.get("type") : "VANILLA";
        String typeName = String.valueOf(rawType).toUpperCase();
        int amount = parseAmount(itemMap.get("amount"));
        if (amount <= 0) {
            problem("Invalid upgrade item with invalid amount: " + itemMap);
            return null;
        }

        RequirementType type;
        try {
            type = RequirementType.valueOf(typeName);
        } catch (IllegalArgumentException exception) {
            problem("Invalid upgrade item with invalid type: " + typeName);
            return null;
        }

        if (type == RequirementType.VANILLA) {
            Material material = Material.matchMaterial(String.valueOf(itemMap.get("material")));
            if (material == null || material.isAir()) {
                problem("Invalid vanilla upgrade item with invalid material: " + itemMap.get("material"));
                return null;
            }
            return new ItemRequirement(type, material, null, amount);
        }

        Object rawId = itemMap.containsKey("id") ? itemMap.get("id") : "";
        String id = String.valueOf(rawId).trim();
        if (id.isEmpty()) {
            problem("Invalid EcoItems upgrade item: no id.");
            return null;
        }
        return new ItemRequirement(type, null, normalizeCustomItemId(id), amount);
    }

    /** An item of another setting, written like those of upgrade-cost; null, with a warning, when it is not valid. */
    public ItemRequirement parseItem(String setting, String raw) {
        int before = problems.size();
        ItemRequirement item = parseNamespacedRequirement(raw);
        if (item == null) {
            problems = new ArrayList<>(problems.subList(0, before));
            plugin.getLogger().warning("The line above is about " + setting + ".");
        }
        return item;
    }

    private ItemRequirement parseNamespacedRequirement(String rawRequirement) {
        // "ecoitems:some_item 16", the way eco configs write an amount
        Matcher ecoStyle = ECO_STYLE.matcher(rawRequirement.trim());
        String[] pieces = (ecoStyle.matches() ? ecoStyle.group(1) + ":" + ecoStyle.group(2) : rawRequirement.trim()).split(":");
        if (pieces.length != 3) {
            problem("Invalid upgrade item with invalid namespace format. Use <namespace>:<id>:<amount> or <namespace>:<id> <amount>, got: " + rawRequirement);
            return null;
        }

        String namespace = pieces[0].trim().toLowerCase();
        String id = pieces[1].trim();
        int amount = parseAmount(pieces[2].trim());
        if (namespace.isEmpty() || id.isEmpty() || amount <= 0) {
            problem("Invalid upgrade item with invalid namespace/id/amount: " + rawRequirement);
            return null;
        }

        if (namespace.equals("minecraft") || namespace.equals("vanilla")) {
            Material material = Material.matchMaterial(id);
            if (material == null || material.isAir()) {
                problem("Invalid vanilla upgrade item with invalid material: " + id);
                return null;
            }
            return new ItemRequirement(RequirementType.VANILLA, material, null, amount);
        }

        return new ItemRequirement(RequirementType.ECOITEMS, null, namespace + ":" + id.toLowerCase(), amount);
    }

    private String normalizeCustomItemId(String id) {
        if (id.contains(":")) {
            return id.toLowerCase();
        }
        return "ecoitems:" + id.toLowerCase();
    }

    private int parseAmount(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    public Optional<BankLevel> getLevel(int level) {
        return Optional.ofNullable(levels.get(level));
    }

    public Optional<BankLevel> getNextLevel(int currentLevel) {
        return getLevel(currentLevel + 1);
    }

    public int getStartingLevel() {
        int configured = plugin.getConfig().getInt("settings.starting-level", 1);
        if (levels.containsKey(configured)) {
            return configured;
        }
        return levels.keySet().stream().min(Comparator.naturalOrder()).orElse(configured);
    }

    public Map<Integer, BankLevel> getLevels() {
        return Collections.unmodifiableMap(levels);
    }

    public List<Integer> getOrderedLevelNumbers() {
        return levels.keySet().stream().sorted(Comparator.naturalOrder()).toList();
    }
}
