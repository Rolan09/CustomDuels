package com.customduels.gui;

import com.customduels.CustomDuels;
import com.customduels.managers.DuelManager.DuelSetupState;
import com.customduels.objects.DuelSettings;
import com.customduels.objects.Kit;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Fully config-driven DuelSetupGUI.
 *
 * <p>All visual properties are read from {@code config.yml → gui:}:
 * <ul>
 *   <li>{@code fillers} — multiple named filler groups, each with its own
 *       material, display-name and slot list (DeluxeMenus format).</li>
 *   <li>{@code buttons.*} — slot, material, display-name and lore for every
 *       control button. {@code keep-toggle} has separate on/off variants.</li>
 * </ul>
 *
 * <p>Kit buttons are driven by each kit's {@code gui-slot} in {@code kits.yml}.
 */
public final class DuelSetupGUI {

    private static final MiniMessage MM = MiniMessage.miniMessage();

    /** Bukkit InventoryHolder tag — avoids §-codes in title. */
    public static final class Holder implements org.bukkit.inventory.InventoryHolder {
        @Override public Inventory getInventory() { return null; }
    }

    // Kept as fallback defaults (used when config key is absent)
    public static final int SLOT_RANDOM_KIT     = 10; // same row as kit buttons, leftmost slot
    public static final int SLOT_OWN_ITEMS      = 20;
    public static final int SLOT_KEEP_TOGGLE    = 22;
    public static final int SLOT_ARENA_SELECTOR = 24;
    public static final int SLOT_CONFIRM        = 29;
    public static final int SLOT_CANCEL         = 33;

    private DuelSetupGUI() {}

    // ── Open / Refresh ────────────────────────────────────────────

    public static void open(final CustomDuels plugin, final Player player,
                            final DuelSetupState state) {
        final ConfigurationSection g = gui(plugin);
        final int rows  = g.getInt("rows", 5);
        final String title = g.getString("title", plugin.getLanguageManager().getRaw("gui.title"));
        final Inventory inv = Bukkit.createInventory(new Holder(), rows * 9,
                MM.deserialize(title));
        render(plugin, inv, state);
        player.openInventory(inv);
    }

    public static void refresh(final CustomDuels plugin, final Inventory inv,
                               final DuelSetupState state) {
        inv.clear();
        render(plugin, inv, state);
    }

    public static boolean isDuelSetupGui(final Inventory inv) {
        return inv != null && inv.getHolder() instanceof Holder;
    }

    // ── Render ────────────────────────────────────────────────────

    private static void render(final CustomDuels plugin, final Inventory inv,
                               final DuelSetupState state) {
        final ConfigurationSection g = gui(plugin);
        final int size = inv.getSize();

        // 1. ── Filler groups (config: gui.fillers.<name>) ──────────────
        // Supports multiple groups with different materials and slot lists.
        // Falls back to legacy gui.filler (singular) if fillers section absent.
        ConfigurationSection fillersCfg = g.getConfigurationSection("fillers");
        if (fillersCfg != null) {
            for (final String key : fillersCfg.getKeys(false)) {
                final ConfigurationSection fg = fillersCfg.getConfigurationSection(key);
                if (fg == null) continue;
                final Material mat = mat(fg.getString("material"), Material.BLACK_STAINED_GLASS_PANE);
                final ItemStack filler = buildItem(mat, fg.getString("display-name", " "), null);
                for (final int slot : fg.getIntegerList("slots"))
                    if (slot >= 0 && slot < size) inv.setItem(slot, filler);
            }
        } else {
            // Legacy: single gui.filler section
            final ConfigurationSection legacy = g.getConfigurationSection("filler");
            if (legacy != null) {
                final Material mat = mat(legacy.getString("material"), Material.BLACK_STAINED_GLASS_PANE);
                final ItemStack filler = buildItem(mat, legacy.getString("display-name", " "), null);
                for (final int slot : legacy.getIntegerList("slots"))
                    if (slot >= 0 && slot < size) inv.setItem(slot, filler);
            }
        }

        // 2. ── Kits (each kit's gui-slot in kits.yml) ──────────────────
        for (final Kit kit : plugin.getKitManager().getAllKits()) {
            final int kitSlot = kit.getGuiSlot();
            if (kitSlot < 0 || kitSlot >= size) continue;
            final boolean selected = state.mode == DuelSettings.DuelMode.KIT
                    && kit.getId().equals(state.kitId);
            inv.setItem(kitSlot, buildKitButton(plugin, kit, selected));
        }

        // 2b. ── Random kit button ────────────────────────────────────
        final int slotRandom = slotRandomKit(plugin);
        if (slotRandom >= 0 && slotRandom < size) {
            final boolean selRandom = state.mode == DuelSettings.DuelMode.KIT && state.randomKit;
            final var lang = plugin.getLanguageManager();
            String randomName = selRandom
                    ? lang.getRaw("gui.random-kit-selected")
                    : lang.getRaw("gui.random-kit-unselected");
            inv.setItem(slotRandom, buildItem(Material.NETHER_STAR, randomName,
                    List.of(lang.getRaw("gui.random-kit-lore"))));
        }

        // 3. ── Own-items button (config: gui.buttons.own-items) ────────
        final int slotOwn = slotOwnItems(plugin);
        if (slotOwn < size) {
            final boolean sel = state.mode != DuelSettings.DuelMode.KIT;
            final Material mat = btnMat(g, "own-items", "material", Material.BUNDLE);
            String name = btnStr(g, "own-items", "display-name",
                    plugin.getLanguageManager().getRaw("gui.own-items-name"));
            if (sel) name = "<green><bold>✔ " + name;
            final List<String> lore = btnLore(g, "own-items",
                    List.of(plugin.getLanguageManager().getRaw("gui.own-items-lore")));
            inv.setItem(slotOwn, buildItem(mat, name, lore));
        }

        // 4. ── Keep-toggle (config: gui.buttons.keep-toggle) ───────────
        final int slotToggle = slotKeepToggle(plugin);
        if (slotToggle < size && state.mode != DuelSettings.DuelMode.KIT) {
            final boolean on = state.mode == DuelSettings.DuelMode.OWN_KEEP;
            final ConfigurationSection btn = g.getConfigurationSection("buttons.keep-toggle");
            final Material mat = mat(
                    btn != null ? btn.getString(on ? "material-on" : "material-off") : null,
                    on ? Material.LIME_STAINED_GLASS_PANE : Material.RED_STAINED_GLASS_PANE);
            final String defaultName = plugin.getLanguageManager()
                    .getRaw(on ? "gui.keep-on" : "gui.keep-off");
            final String name = btn != null
                    ? btn.getString(on ? "display-name-on" : "display-name-off", defaultName)
                    : defaultName;
            inv.setItem(slotToggle, buildItem(mat, name, null));
        }

        // 5. ── Arena selector (config: gui.buttons.arena-selector) ─────
        final int slotArena = slotArenaSelector(plugin);
        if (slotArena < size) {
            final var lang = plugin.getLanguageManager();
            final Material mat = btnMat(g, "arena-selector", "material", Material.COMPASS);
            final String arenaDisplay = state.selectedArena != null
                    ? state.selectedArena : lang.getRaw("gui.arena-auto");
            final int arenaCount = plugin.getArenaManager().getAllArenas().size();
            final String name = btnStr(g, "arena-selector", "display-name",
                    lang.getRaw("gui.arena-name"))
                    .replace("<arena>", arenaDisplay);
            final List<String> lore = btnLore(g, "arena-selector",
                    List.of(lang.getRaw("gui.arena-lore-1"),
                            lang.getRawf("gui.arena-lore-2", "count", String.valueOf(arenaCount))))
                    .stream().map(l -> l.replace("<count>", String.valueOf(arenaCount)))
                    .collect(Collectors.toList());
            inv.setItem(slotArena, buildItem(mat, name, lore));
        }

        // 6. ── Confirm (config: gui.buttons.confirm) ───────────────────
        final int slotConfirm = slotConfirm(plugin);
        if (slotConfirm < size) {
            final Material mat = btnMat(g, "confirm", "material", Material.LIME_STAINED_GLASS_PANE);
            final String name = btnStr(g, "confirm", "display-name", plugin.getLanguageManager().getRaw("gui.confirm-name"));
            inv.setItem(slotConfirm, buildItem(mat, name, btnLore(g, "confirm", null)));
        }

        // 7. ── Cancel (config: gui.buttons.cancel) ─────────────────────
        final int slotCancel = slotCancel(plugin);
        if (slotCancel < size) {
            final Material mat = btnMat(g, "cancel", "material", Material.RED_STAINED_GLASS_PANE);
            final String name = btnStr(g, "cancel", "display-name", plugin.getLanguageManager().getRaw("gui.cancel-name"));
            inv.setItem(slotCancel, buildItem(mat, name, btnLore(g, "cancel", null)));
        }
    }

    // ── Public slot accessors (used by InventoryListener) ─────────

    public static int slotRandomKit(final CustomDuels p)     { return btnSlot(gui(p), "random-kit",    SLOT_RANDOM_KIT); }
    public static int slotOwnItems(final CustomDuels p)      { return btnSlot(gui(p), "own-items",      SLOT_OWN_ITEMS); }
    public static int slotKeepToggle(final CustomDuels p)    { return btnSlot(gui(p), "keep-toggle",    SLOT_KEEP_TOGGLE); }
    public static int slotArenaSelector(final CustomDuels p) { return btnSlot(gui(p), "arena-selector", SLOT_ARENA_SELECTOR); }
    public static int slotConfirm(final CustomDuels p)       { return btnSlot(gui(p), "confirm",        SLOT_CONFIRM); }
    public static int slotCancel(final CustomDuels p)        { return btnSlot(gui(p), "cancel",         SLOT_CANCEL); }

    // ── Item builders ─────────────────────────────────────────────

    private static ItemStack buildKitButton(final CustomDuels plugin, final Kit kit, final boolean selected) {
        final ItemStack item = new ItemStack(kit.getIcon());
        final ItemMeta  meta = item.getItemMeta();
        if (meta == null) return item;
        meta.displayName(MM.deserialize(
                selected ? "<green><bold>✔ " + kit.getDisplayName() : kit.getDisplayName()));
        final var lore = new ArrayList<net.kyori.adventure.text.Component>();
        kit.getDescription().forEach(l -> lore.add(MM.deserialize(l)));
        if (selected) lore.add(MM.deserialize(plugin.getLanguageManager().getRaw("gui.selected-lore")));
        meta.lore(lore);
        meta.addItemFlags(ItemFlag.values());
        item.setItemMeta(meta);
        return item;
    }

    private static ItemStack buildItem(final Material mat, final String name,
                                       final List<String> lore) {
        final ItemStack item = new ItemStack(mat != null ? mat : Material.STONE);
        final ItemMeta  meta = item.getItemMeta();
        if (meta == null) return item;
        meta.displayName(MM.deserialize(name));
        if (lore != null && !lore.isEmpty())
            meta.lore(lore.stream().map(MM::deserialize).collect(Collectors.toList()));
        meta.addItemFlags(ItemFlag.values());
        item.setItemMeta(meta);
        return item;
    }

    // ── Config helpers ────────────────────────────────────────────

    private static ConfigurationSection gui(final CustomDuels p) {
        final ConfigurationSection s = p.getConfig().getConfigurationSection("gui");
        return s != null ? s : p.getConfig().createSection("gui");
    }

    private static int btnSlot(final ConfigurationSection g, final String key, final int def) {
        final ConfigurationSection s = g.getConfigurationSection("buttons." + key);
        return s != null ? s.getInt("slot", def) : def;
    }

    private static String btnStr(final ConfigurationSection g, final String key,
                                 final String field, final String def) {
        final ConfigurationSection s = g.getConfigurationSection("buttons." + key);
        return s != null ? s.getString(field, def) : def;
    }

    private static Material btnMat(final ConfigurationSection g, final String key,
                                   final String field, final Material def) {
        return mat(btnStr(g, key, field, null), def);
    }

    private static List<String> btnLore(final ConfigurationSection g, final String key,
                                        final List<String> def) {
        final ConfigurationSection s = g.getConfigurationSection("buttons." + key);
        if (s == null) return def;
        final List<String> l = s.getStringList("lore");
        return l.isEmpty() ? def : l;
    }

    private static Material mat(final String name, final Material def) {
        if (name == null || name.isBlank()) return def;
        final Material m = Material.matchMaterial(name);
        return m != null ? m : def;
    }
}
