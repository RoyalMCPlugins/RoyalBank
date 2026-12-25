package com.mystipixel.royalbank.gui;

import com.mystipixel.royalbank.RoyalBankPlugin;
import com.mystipixel.royalbank.config.BankLevel;
import com.mystipixel.royalbank.config.ItemRequirement;
import com.mystipixel.royalbank.config.RequirementType;
import com.mystipixel.royalbank.data.BankAccount;
import com.mystipixel.royalbank.data.BankTransaction;
import com.mystipixel.royalbank.gui.menu.ItemSpec;
import com.mystipixel.royalbank.gui.menu.MenuEffect;
import com.mystipixel.royalbank.gui.menu.MenuManager;
import com.mystipixel.royalbank.gui.menu.MenuSlot;
import com.mystipixel.royalbank.gui.menu.MenuTemplate;
import com.mystipixel.royalbank.message.MessageManager;
import com.mystipixel.royalbank.service.BankService;
import com.mystipixel.royalbank.service.OperationResult;
import com.mystipixel.royalbank.util.Text;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

// Effects dispatched here: open_menu, deposit, withdraw, upgrade, confirm_upgrade, claim_interest,
// close_inventory, play_sound.
public final class BankGui implements Listener {

    private final RoyalBankPlugin plugin;
    private final BankService bankService;
    private final MenuManager menus;
    private final com.mystipixel.royalbank.hooks.EcoHook eco;
    private final TextInput textInput;
    private final MessageManager messages;

    public BankGui(RoyalBankPlugin plugin, BankService bankService, TextInput textInput) {
        this.plugin = plugin;
        this.bankService = bankService;
        this.messages = plugin.getMessageManager();
        this.menus = new MenuManager(plugin);
        this.eco = new com.mystipixel.royalbank.hooks.EcoHook();
        this.textInput = textInput;
    }

    /** One line per menu file that did not parse and kept its old layout. */
    public List<String> reload() {
        return menus.reload();
    }

    public void openMain(Player player) {
        open(player, MenuManager.MAIN);
    }

    /** The bank and history of another player as they see it; clicks only move between the menus. */
    public void openView(Player staff, OfflinePlayer target) {
        messages.send(staff, "admin.view.opened", "player", String.valueOf(target.getName()));
        openView(staff, MenuManager.MAIN, target);
    }

    // reads the account again for every menu, so staff see what is stored now
    private void openView(Player staff, String menuId, OfflinePlayer target) {
        MenuTemplate template = menus.get(menuId);
        if (template == null) {
            return;
        }
        CompletableFuture<List<BankTransaction>> history = menuId.equals(MenuManager.TRANSACTIONS) && !template.contentSlots().isEmpty()
                ? bankService.getRecentTransactions(target.getUniqueId(), template.contentSlots().size())
                : CompletableFuture.completedFuture(List.of());
        bankService.readAccount(target).thenCombine(history, (account, transactions) -> {
            if (staff.isOnline()) {
                open(staff, new Subject(target, account, true), menuId, template, transactions);
            }
            return null;
        }).exceptionally(failure -> {
            messages.send(staff, "admin.account-unavailable", "player", String.valueOf(target.getName()));
            return null;
        });
    }

    public void openDeposit(Player player) {
        open(player, MenuManager.DEPOSIT);
    }

    public void openWithdraw(Player player) {
        open(player, MenuManager.WITHDRAW);
    }

    public void openConfirmUpgrade(Player player) {
        open(player, MenuManager.CONFIRM_UPGRADE);
    }

    public void openTransactions(Player player) {
        open(player, MenuManager.TRANSACTIONS);
    }

    private void open(Player player, String menuId) {
        MenuTemplate template = menus.get(menuId);
        if (template == null) {
            plugin.getLogger().warning("Bank menu '" + menuId + "' is not loaded.");
            return;
        }
        if (!menuId.equals(MenuManager.TRANSACTIONS) || template.contentSlots().isEmpty()) {
            open(player, own(player), menuId, template, List.of());
            return;
        }
        // the history is read on the database thread; the menu opens once it is back
        bankService.getRecentTransactions(player.getUniqueId(), template.contentSlots().size())
                .thenAccept(transactions -> {
                    if (player.isOnline()) {
                        open(player, own(player), menuId, template, transactions);
                    }
                });
    }

    private Subject own(Player player) {
        return new Subject(player, bankService.getAccount(player), false);
    }

    // player looks at the menu, subject is whose bank it shows
    private void open(Player player, Subject subject, String menuId, MenuTemplate template, List<BankTransaction> transactions) {
        String title = subject.viewOnly()
                ? template.title() + messages.get("admin.view.title-suffix", "player", String.valueOf(subject.player().getName()))
                : template.title();
        Inventory inventory = Bukkit.createInventory(new BankHolder(menuId, subject.viewOnly() ? subject.player() : null),
                template.size(), Text.color(title));
        template.applyFiller(inventory);

        GuiContext context = context(subject);
        Map<String, String> placeholders = placeholders(subject.player(), context);

        for (MenuSlot slot : template.slots()) {
            inventory.setItem(slot.index(), renderSlot(subject.player(), context, placeholders, slot));
        }

        if (menuId.equals(MenuManager.TRANSACTIONS)) {
            fillTransactions(inventory, template, transactions);
        } else if (menuId.equals(MenuManager.CONFIRM_UPGRADE)) {
            fillUpgradeCosts(subject, inventory, template);
        }

        player.openInventory(inventory);
        playSound(template, player, "sounds.open");
    }

    private ItemStack renderSlot(OfflinePlayer player, GuiContext context, Map<String, String> placeholders, MenuSlot slot) {
        boolean locked = "upgrade".equalsIgnoreCase(slot.id()) && !context.upgradeUnlocked();
        var spec = locked && slot.lockedItem() != null ? slot.lockedItem() : slot.item();
        List<String> lore = locked && slot.lockedItem() != null ? slot.lockedLore() : slot.lore();
        return spec.build(eco, placeholders, expandLore(player, context.account(), lore));
    }

    private void fillTransactions(Inventory inventory, MenuTemplate template, List<BankTransaction> transactions) {
        List<Integer> slots = template.contentSlots();
        if (slots.isEmpty()) {
            return;
        }
        ConfigurationSection entry = template.config().getConfigurationSection("entry");
        DateTimeFormatter timeFormat = DateTimeFormatter.ofPattern(entry.getString("time-format"))
                .withZone(ZoneId.systemDefault());
        for (int i = 0; i < slots.size(); i++) {
            if (i < transactions.size()) {
                inventory.setItem(slots.get(i), transactionItem(entry, timeFormat, transactions.get(i)));
            }
        }
    }

    private void fillUpgradeCosts(Subject subject, Inventory inventory, MenuTemplate template) {
        List<Integer> slots = template.contentSlots();
        if (slots.isEmpty()) {
            return;
        }
        List<ItemRequirement> requirements = bankService.nextUpgradeItemRequirements(subject.account());
        ConfigurationSection text = template.config().getConfigurationSection("cost-item");
        for (int i = 0; i < slots.size() && i < requirements.size(); i++) {
            inventory.setItem(slots.get(i), costIcon(subject.player().getPlayer(), text, requirements.get(i)));
        }
    }

    // player: whose items count; null while they are offline
    private ItemStack costIcon(Player player, ConfigurationSection text, ItemRequirement requirement) {
        String id = requirement.type() == RequirementType.VANILLA
                ? requirement.material().name()
                : requirement.customItemId();
        ItemStack icon = eco.resolve(id, requirement.amount());
        boolean resolved = icon != null && !icon.getType().isAir();
        if (!resolved) {
            Material fallback = requirement.type() == RequirementType.VANILLA && requirement.material() != null
                    ? requirement.material() : Material.PAPER;
            icon = new ItemStack(fallback);
        }
        icon.setAmount(Math.max(1, Math.min(64, requirement.amount())));
        int held = player == null ? 0 : bankService.heldItemCount(player, requirement);
        boolean enough = held >= requirement.amount();
        ItemMeta meta = icon.getItemMeta();
        if (meta != null) {
            List<Component> lore = meta.hasLore() ? new ArrayList<>(meta.lore()) : new ArrayList<>();
            Map<String, String> values = MessageManager.pairs(
                    "id", String.valueOf(requirement.customItemId()),
                    "amount", String.valueOf(requirement.amount()),
                    "held", String.valueOf(held));
            // show the raw id so a wrong or not-yet-created id is obvious
            if (!resolved && requirement.type() == RequirementType.ECOITEMS) {
                meta.displayName(Text.item(placeholders(text.getString("unresolved-name"), values)));
                lore.addAll(Text.items(placeholders(text.getStringList("unresolved-lore"), values)));
            }
            if (player != null) {
                lore.addAll(Text.items(placeholders(text.getStringList(enough ? "lore-enough" : "lore-missing"), values)));
            }
            meta.lore(lore);
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            icon.setItemMeta(meta);
        }
        return icon;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        if (!(event.getInventory().getHolder() instanceof BankHolder holder)) {
            return;
        }
        event.setCancelled(true);

        MenuTemplate template = menus.get(holder.menuId());
        if (template == null) {
            return;
        }
        int raw = event.getRawSlot();
        if (raw < 0 || raw >= template.size()) {
            return;
        }
        MenuSlot slot = template.slotAt(raw);
        if (slot == null) {
            return;
        }
        List<MenuEffect> effects = event.isRightClick() && !slot.rightClick().isEmpty()
                ? slot.rightClick() : slot.leftClick();
        if (holder.viewed() != null) {
            for (MenuEffect effect : effects) {
                dispatchView(player, holder.viewed(), effect);
            }
            return;
        }
        for (MenuEffect effect : effects) {
            dispatch(player, holder.menuId(), effect);
        }
    }

    // A drag that ends on menu slots would leave the items in a menu that is thrown away on close.
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryDrag(InventoryDragEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof BankHolder)) {
            return;
        }
        if (touchesTop(event.getRawSlots(), top.getSize())) {
            event.setCancelled(true);
        }
    }

    static boolean touchesTop(Set<Integer> rawSlots, int topSize) {
        for (int raw : rawSlots) {
            if (raw >= 0 && raw < topSize) {
                return true;
            }
        }
        return false;
    }

    // the only effects of a menu that shows someone else's bank; nothing here reaches a bank action
    private void dispatchView(Player staff, OfflinePlayer target, MenuEffect effect) {
        if (!staff.hasPermission("royalbank.admin")) {
            staff.closeInventory();
            return;
        }
        switch (effect.id().toLowerCase(Locale.ROOT)) {
            case "open_menu" -> openView(staff, effect.argString("menu", MenuManager.MAIN), target);
            case "upgrade" -> openView(staff, MenuManager.CONFIRM_UPGRADE, target);
            case "close_inventory", "close" -> staff.closeInventory();
            case "play_sound" -> dispatch(staff, "", effect);
            default -> messages.send(staff, "admin.view.look-only", "player", String.valueOf(target.getName()));
        }
    }

    private void dispatch(Player player, String menuId, MenuEffect effect) {
        switch (effect.id().toLowerCase(Locale.ROOT)) {
            case "open_menu" -> open(player, effect.argString("menu", MenuManager.MAIN));
            case "deposit" -> handleDeposit(player, menuId, effect.argString("amount", "custom"));
            case "withdraw" -> handleWithdraw(player, menuId, effect.argString("amount", "custom"));
            case "upgrade" -> {
                if (requirePermission(player, menuId, "royalbank.upgrade", "permission.upgrade")) {
                    openConfirmUpgrade(player);
                }
            }
            case "confirm_upgrade" -> {
                if (requirePermission(player, menuId, "royalbank.upgrade", "permission.upgrade")) {
                    runAndRefresh(player, menuId, bankService.upgrade(player));
                }
            }
            case "claim_interest" -> runAndRefresh(player, menuId, bankService.claimInterest(player, true));
            case "close_inventory", "close" -> player.closeInventory();
            case "play_sound" -> playRawSound(player, effect.argString("sound", "ui_button_click"),
                    (float) effect.argDouble("volume", 1.0), (float) effect.argDouble("pitch", 1.0));
            default -> plugin.getLogger().warning("Unknown bank menu effect: " + effect.id());
        }
    }

    private void handleDeposit(Player player, String menuId, String amountArg) {
        if (!requirePermission(player, menuId, "royalbank.deposit", "permission.deposit")) {
            return;
        }
        if ("custom".equalsIgnoreCase(amountArg)) {
            promptForAmount(player, menuId, PendingAmount.Kind.DEPOSIT);
            return;
        }
        Double amount = bankService.amountOf(amountArg, bankService.getWalletBalance(player));
        if (amount == null) {
            plugin.getLogger().warning("Bank deposit effect had an invalid amount: " + amountArg);
            return;
        }
        runAndRefresh(player, menuId, bankService.deposit(player, amount));
    }

    private void handleWithdraw(Player player, String menuId, String amountArg) {
        if (!requirePermission(player, menuId, "royalbank.withdraw", "permission.withdraw")) {
            return;
        }
        if ("custom".equalsIgnoreCase(amountArg)) {
            promptForAmount(player, menuId, PendingAmount.Kind.WITHDRAW);
            return;
        }
        String share = "twenty".equalsIgnoreCase(amountArg) ? "20%" : amountArg;
        Double amount = bankService.amountOf(share, bankService.getAccount(player).balance());
        if (amount == null) {
            plugin.getLogger().warning("Bank withdraw effect had an invalid amount: " + amountArg);
            return;
        }
        runAndRefresh(player, menuId, bankService.withdraw(player, amount));
    }

    private void promptForAmount(Player player, String menuId, PendingAmount.Kind kind) {
        playSound(menus.get(menuId), player, "sounds.prompt");
        List<String> title = kind == PendingAmount.Kind.DEPOSIT
                ? messages.lines("input.deposit")
                : messages.lines("input.withdraw");
        textInput.request(player, title, typed -> {
            if (typed == null) {
                // nothing was moved; only put the bank back if nothing else has the screen
                if (canReopen(player)) {
                    messages.send(player, "custom-cancelled");
                    openMain(player);
                }
                return;
            }
            handleCustomAmount(player, kind, typed);
        });
    }

    // after a null answer the player may have quit, died, opened another menu or started a newer prompt
    private boolean canReopen(Player player) {
        if (!player.isOnline() || player.isDead() || textInput.isWaiting(player)) {
            return false;
        }
        InventoryType top = player.getOpenInventory().getTopInventory().getType();
        return top == InventoryType.CRAFTING || top == InventoryType.CREATIVE;
    }

    private void handleCustomAmount(Player player, PendingAmount.Kind kind, String message) {
        if (!player.isOnline()) {
            return;
        }
        if (message.isBlank() || message.equalsIgnoreCase("cancel")) {
            messages.send(player, "custom-cancelled");
            openMain(player);
            return;
        }
        if (kind == PendingAmount.Kind.DEPOSIT && !player.hasPermission("royalbank.deposit")) {
            messages.send(player, "permission.deposit");
            return;
        }
        if (kind == PendingAmount.Kind.WITHDRAW && !player.hasPermission("royalbank.withdraw")) {
            messages.send(player, "permission.withdraw");
            return;
        }
        Double parsed = bankService.amountOf(message, kind == PendingAmount.Kind.DEPOSIT
                ? bankService.getWalletBalance(player) : bankService.getAccount(player).balance());
        if (parsed == null) {
            messages.send(player, "custom-invalid-amount");
            openMain(player);
            return;
        }
        CompletableFuture<OperationResult> result = kind == PendingAmount.Kind.DEPOSIT
                ? bankService.deposit(player, parsed)
                : bankService.withdraw(player, parsed);
        runAndRefresh(player, MenuManager.MAIN, result);
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        // bank menus are stateless per open
    }

    private boolean requirePermission(Player player, String menuId, String permission, String messageKey) {
        if (player.hasPermission(permission)) {
            return true;
        }
        messages.send(player, messageKey);
        playSound(menus.get(menuId), player, "sounds.fail");
        player.closeInventory();
        return false;
    }

    private void runAndRefresh(Player player, String menuId, CompletableFuture<OperationResult> pending) {
        pending.thenAccept(result -> {
            messages.sendResult(player, result);
            playSound(menus.get(menuId), player, result.success() ? "sounds.success" : "sounds.fail");
            // next tick: a result that needed no database work arrives inside the click itself
            Bukkit.getScheduler().runTask(plugin, () -> {
                // staff may have opened someone else's bank meanwhile
                if (player.isOnline() && !(player.getOpenInventory().getTopInventory().getHolder() instanceof BankHolder holder
                        && holder.viewed() != null)) {
                    openMain(player);
                }
            });
        });
    }

    // a %upgrade_info% line becomes one line per upgrade-description line
    private List<String> expandLore(OfflinePlayer player, BankAccount account, List<String> lore) {
        List<String> out = new ArrayList<>();
        for (String line : lore) {
            if (line.contains("%upgrade_info%")) {
                for (String upgradeLine : bankService.describeNextUpgrade(player, account)) {
                    out.add(line.replace("%upgrade_info%", upgradeLine));
                }
            } else {
                out.add(line);
            }
        }
        return out;
    }

    private Map<String, String> placeholders(OfflinePlayer player, GuiContext context) {
        BankAccount account = context.account();
        BankLevel level = context.level();
        double purse = context.purse();
        double bankSpace = Math.max(0.0, level.maxBalance() - account.balance());

        Map<String, String> map = new LinkedHashMap<>();
        map.put("player", String.valueOf(player.getName()));
        map.put("balance", bankService.money(account.balance()));
        map.put("max_balance", bankService.money(level.maxBalance()));
        map.put("bank_space", bankService.money(bankSpace));
        map.put("purse", bankService.money(purse));
        map.put("half_purse", bankService.money(purse / 2.0));
        map.put("half_balance", bankService.money(account.balance() / 2.0));
        map.put("twenty_balance", bankService.money(account.balance() * 0.20));
        map.put("account_level", String.valueOf(level.level()));
        map.put("account_name", level.name());
        map.put("next_interest", bankService.money(bankService.nextInterest(player, account, level)));
        map.put("interest_time", bankService.getInterestTimeRemaining(account));
        map.put("max_interest", bankService.money(level.maxInterest()));
        map.put("upgrade_unlock_balance", bankService.money(bankService.getUpgradeUnlockCombinedBalance()));
        map.put("combined_balance", bankService.money(account.balance() + purse));
        return map;
    }

    // the item comes from entry.items.<type>, or entry.items.default for types not listed
    private ItemStack transactionItem(ConfigurationSection entry, DateTimeFormatter timeFormat, BankTransaction transaction) {
        String type = transaction.type().toLowerCase(Locale.ROOT);
        String spec = entry.getString(entry.isString("items." + type) ? "items." + type : "items.default");
        boolean hasNote = transaction.note() != null && !transaction.note().isBlank();
        Map<String, String> values = new LinkedHashMap<>();
        values.put("amount", bankService.money(transaction.amount()));
        values.put("balance_after", bankService.money(transaction.balanceAfter()));
        values.put("time", timeFormat.format(Instant.ofEpochSecond(transaction.createdAt())));
        values.put("note", hasNote ? transaction.note() : "");
        List<String> lore = new ArrayList<>();
        for (String line : entry.getStringList("lore")) {
            if (hasNote || !line.contains("%note%")) {
                lore.add(line);
            }
        }
        return ItemSpec.parse(spec).build(values, lore);
    }

    private static List<String> placeholders(List<String> lines, Map<String, String> values) {
        List<String> out = new ArrayList<>(lines.size());
        for (String line : lines) {
            out.add(placeholders(line, values));
        }
        return out;
    }

    private static String placeholders(String line, Map<String, String> values) {
        String out = line == null ? "" : line;
        for (Map.Entry<String, String> value : values.entrySet()) {
            out = out.replace("%" + value.getKey() + "%", value.getValue());
        }
        return out;
    }

    private GuiContext context(Subject subject) {
        BankAccount account = subject.account();
        BankLevel level = bankService.getEffectiveLevel(account.level());
        double purse = bankService.getWalletBalance(subject.player());
        boolean upgradeUnlocked = bankService.upgradeUnlocked(subject.player(), account);
        return new GuiContext(account, level, purse, upgradeUnlocked);
    }

    private void playSound(MenuTemplate template, Player player, String path) {
        if (template == null) {
            return;
        }
        FileConfiguration config = template.config();
        if (!config.getBoolean(path + ".enabled", false)) {
            return;
        }
        playRawSound(player, config.getString(path + ".name", "ui_button_click"),
                (float) config.getDouble(path + ".volume", 1.0), (float) config.getDouble(path + ".pitch", 1.0));
    }

    private void playRawSound(Player player, String rawSound, float volume, float pitch) {
        try {
            Sound sound = Sound.valueOf(rawSound.toUpperCase(Locale.ROOT));
            player.playSound(player.getLocation(), sound, volume, pitch);
        } catch (IllegalArgumentException exception) {
            plugin.getLogger().warning("Unknown GUI sound: " + rawSound);
        }
    }

    private static final class PendingAmount {
        enum Kind { DEPOSIT, WITHDRAW }

        private PendingAmount() {
        }
    }

    private record GuiContext(BankAccount account, BankLevel level, double purse, boolean upgradeUnlocked) {
    }

    // whose bank a menu shows
    private record Subject(OfflinePlayer player, BankAccount account, boolean viewOnly) {
    }

    // viewed: the player staff are looking at; null in a player's own bank
    private record BankHolder(String menuId, OfflinePlayer viewed) implements InventoryHolder {
        @Override
        public Inventory getInventory() {
            return null;
        }
    }
}
