package com.customduels.managers;

import com.customduels.CustomDuels;
import com.customduels.objects.Kit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.potion.PotionType;

import java.io.File;
import java.util.*;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Loads kit definitions from {@code kits.yml}.
 *
 * <h3>Enchantments on non-armour items</h3>
 * When items are defined in a YAML list, Bukkit loads them as raw
 * {@code Map<String, Object>} entries. Calling
 * {@code section.getConfigurationSection("enchantments")} on a section
 * produced by {@link #mapToSection(Map)} returns {@code null} for the
 * enchantment map. A fallback reads enchantments directly from the raw
 * {@code Map<?, ?>} when the config-section path returns nothing.
 *
 * <h3>Non-stackable items (Totems of Undying)</h3>
 * Items with {@code maxStackSize == 1} (Totems, etc.) and {@code amount > 1}
 * are stored in the kit as individual single-item stacks spread across
 * consecutive slots starting at the declared slot, instead of a single
 * stack of N which would behave like infinite-use in Minecraft.
 */
public final class KitManager {

    private static final int POTION_DURATION_TICKS = 9_600;

    private final CustomDuels plugin;
    private final Logger      log;
    private Map<String, Kit>  kits = Collections.emptyMap();

    public KitManager(final CustomDuels plugin) {
        this.plugin = plugin;
        this.log    = plugin.getLogger();
        reload();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Load / Reload
    // ═══════════════════════════════════════════════════════════════

    public void reload() {
        final File file = new File(plugin.getDataFolder(), "kits.yml");
        if (!file.exists()) plugin.saveResource("kits.yml", false);

        final FileConfiguration cfg = YamlConfiguration.loadConfiguration(file);
        final ConfigurationSection kitsSection = cfg.getConfigurationSection("kits");
        if (kitsSection == null) {
            log.warning("kits.yml has no 'kits' section — no kits loaded.");
            kits = Collections.emptyMap();
            return;
        }

        final Map<String, Kit> parsed = new LinkedHashMap<>();
        for (final String id : kitsSection.getKeys(false)) {
            final ConfigurationSection sec = kitsSection.getConfigurationSection(id);
            if (sec == null) continue;
            try {
                parsed.put(id.toLowerCase(), parseKit(id.toLowerCase(), sec));
                log.fine("Loaded kit '" + id + "'.");
            } catch (final Exception e) {
                log.log(Level.WARNING, "Failed to parse kit '" + id + "' — skipping.", e);
            }
        }
        this.kits = Collections.unmodifiableMap(parsed);
        log.info("KitManager: " + kits.size() + " kit(s) loaded.");
    }

    // ── Queries ──────────────────────────────────────────────────

    public Optional<Kit> getKit(final String id) { return Optional.ofNullable(kits.get(id.toLowerCase())); }
    public Collection<Kit> getAllKits()           { return kits.values(); }
    public boolean hasKit(final String id)        { return kits.containsKey(id.toLowerCase()); }

    // ═══════════════════════════════════════════════════════════════
    //  Parsing
    // ═══════════════════════════════════════════════════════════════

    private Kit parseKit(final String id, final ConfigurationSection sec) {
        final String       displayName = sec.getString("display-name", "<white>" + id);
        final Material     icon        = parseMaterial(sec.getString("icon", "WOODEN_SWORD"), "WOODEN_SWORD");
        final List<String> desc        = sec.getStringList("description");

        final Kit.Builder builder = Kit.builder(id)
                .displayName(displayName)
                .icon(icon)
                .description(desc)
                .guiSlot(sec.getInt("gui-slot", -1)); // slot in DuelSetupGUI

        // Armor
        final ConfigurationSection armor = sec.getConfigurationSection("armor");
        if (armor != null) {
            builder.helmet    (buildArmorPiece(armor, "helmet"));
            builder.chestplate(buildArmorPiece(armor, "chestplate"));
            builder.leggings  (buildArmorPiece(armor, "leggings"));
            builder.boots     (buildArmorPiece(armor, "boots"));
        }

        // Offhand
        final ConfigurationSection offhandSec = sec.getConfigurationSection("offhand");
        if (offhandSec != null) builder.offhand(buildItem(offhandSec));

        // Items list
        final List<?> itemList = sec.getList("items");
        if (itemList != null) {
            for (final Object entry : itemList) {
                if (!(entry instanceof Map<?, ?> rawMap)) continue;
                final ConfigurationSection itemSec = mapToSection(rawMap);

                ItemStack built = buildItem(itemSec);
                final int slot   = itemSec.getInt("slot", -1);
                final boolean fill = itemSec.getBoolean("fill-remaining", false);

                if (fill) {
                    if (slot >= 0 && slot <= 35) builder.slot(slot, built.clone());
                    built.setAmount(1);
                    builder.fillItem(built);
                } else if (slot >= 0 && slot <= 35) {
                    // Distribute non-stackable items one per slot.
                    final int maxStack = built.getMaxStackSize();
                    final int amount   = built.getAmount();

                    if (maxStack == 1 && amount > 1) {
                        // e.g. Totem of Undying x4 → placed in slots slot, slot+1, slot+2, slot+3
                        built.setAmount(1);
                        for (int i = 0; i < amount && (slot + i) <= 35; i++) {
                            builder.slot(slot + i, built.clone());
                        }
                    } else {
                        builder.slot(slot, built);
                    }
                } else {
                    log.warning("Kit '" + id + "': item entry has no valid slot (0–35) — skipped.");
                }
            }
        }

        return builder.build();
    }

    // ── Item builders ─────────────────────────────────────────────

    private ItemStack buildArmorPiece(final ConfigurationSection armorSection, final String key) {
        final ConfigurationSection pieceSec = armorSection.getConfigurationSection(key);
        return pieceSec == null ? null : buildItem(pieceSec);
    }

    private ItemStack buildItem(final ConfigurationSection sec) {
        final Material  mat    = parseMaterial(sec.getString("material"), "STONE");
        final int       amount = Math.max(1, sec.getInt("amount", 1));
        final ItemStack item   = new ItemStack(mat, amount);
        final ItemMeta  meta   = item.getItemMeta();

        if (meta == null) {
            log.warning("Could not obtain ItemMeta for material " + mat);
            return item;
        }

        // Enchantments from either a config section or a raw map.
        applyEnchantments(meta, sec);

        // Potion meta
        if (meta instanceof final PotionMeta pm) applyPotionMeta(pm, sec);

        item.setItemMeta(meta);
        return item;
    }

    /**
     * Applies enchantments from a kit item section.
     *
     * <p>When items come from a YAML list, Bukkit stores the nested
     * {@code enchantments} map as a raw {@code Map<?,?>} object rather than
     * a {@link ConfigurationSection}. Both cases are handled here.
     *
     * <p>Falling back to the raw Map covers enchantments on swords, maces,
     * pickaxes, and all other non-armour items.
     */
    private void applyEnchantments(final ItemMeta meta, final ConfigurationSection sec) {
        // Path 1: proper ConfigurationSection (works for armour parsed from map-keys)
        final ConfigurationSection enchSec = sec.getConfigurationSection("enchantments");
        if (enchSec != null) {
            for (final String key : enchSec.getKeys(false)) {
                addEnchant(meta, key, enchSec.getInt(key, 1));
            }
            return;
        }

        // Path 2: raw Map (happens when the item is from a YAML list → mapToSection)
        final Object raw = sec.get("enchantments");
        if (raw instanceof final Map<?, ?> rawMap) {
            for (final Map.Entry<?, ?> entry : rawMap.entrySet()) {
                final String enchKey = String.valueOf(entry.getKey());
                final int    level   = entry.getValue() instanceof Number n ? n.intValue() : 1;
                addEnchant(meta, enchKey, level);
            }
        }
    }

    private void addEnchant(final ItemMeta meta, final String key, final int level) {
        // Enchantment registry keys are always lowercase (e.g. "protection",
        // "feather_falling"). Normalize here so admins can write either case
        // in kits.yml without the enchantment silently failing to apply.
        final Enchantment ench = Registry.ENCHANTMENT.get(NamespacedKey.minecraft(key.toLowerCase(java.util.Locale.ROOT)));
        if (ench != null) {
            meta.addEnchant(ench, level, true); // ignoreLevelRestriction = true
        } else {
            log.warning("Unknown enchantment '" + key + "' — skipped.");
        }
    }

    private void applyPotionMeta(final PotionMeta meta, final ConfigurationSection sec) {
        final String typeName = sec.getString("potion-type");
        if (typeName == null) return;

        final PotionType type = parsePotionType(typeName);
        if (type == null) return;

        meta.setBasePotionType(type);

        final int amplifier = sec.getInt("potion-amplifier", 0);
        if (amplifier <= 0) return;

        final PotionEffectType effectType = potionEffectTypeFrom(type);
        if (effectType == null) {
            log.warning("No PotionEffectType mapping for '" + type.name() + "'");
            return;
        }

        final int duration = effectType.isInstant() ? 1 : POTION_DURATION_TICKS;
        meta.addCustomEffect(new PotionEffect(effectType, duration, amplifier, false, true, true), true);
    }

    // ═══════════════════════════════════════════════════════════════
    //  PotionType → PotionEffectType mapping
    // ═══════════════════════════════════════════════════════════════

    private static final Map<PotionType, PotionEffectType> EFFECT_TYPE_MAP;
    static {
        final Map<PotionType, PotionEffectType> m = new HashMap<>();
        safeMap(m, "SWIFTNESS",     "SPEED"); safeMap(m, "SPEED", "SPEED");
        safeMap(m, "SLOWNESS",        "SLOWNESS");
        safeMap(m, "HASTE",         "FAST_DIGGING");
        safeMap(m, "MINING_FATIGUE","SLOW_DIGGING");
        safeMap(m, "STRENGTH",      "INCREASE_DAMAGE");
        safeMap(m, "HEALING",       "HEAL"); safeMap(m, "INSTANT_HEAL", "HEAL");
        safeMap(m, "HARMING",       "HARM"); safeMap(m, "INSTANT_DAMAGE", "HARM");
        safeMap(m, "LEAPING",       "JUMP"); safeMap(m, "JUMP_BOOST", "JUMP");
        safeMap(m, "NAUSEA",        "CONFUSION");
        safeMap(m, "REGENERATION",    "REGENERATION");
        safeMap(m, "RESISTANCE",    "DAMAGE_RESISTANCE");
        safeMap(m, "FIRE_RESISTANCE", "FIRE_RESISTANCE");
        safeMap(m, "WATER_BREATHING", "WATER_BREATHING");
        safeMap(m, "INVISIBILITY",    "INVISIBILITY");
        safeMap(m, "BLINDNESS",       "BLINDNESS");
        safeMap(m, "NIGHT_VISION",    "NIGHT_VISION");
        safeMap(m, "HUNGER",          "HUNGER");
        safeMap(m, "WEAKNESS",        "WEAKNESS");
        safeMap(m, "POISON",          "POISON");
        safeMap(m, "WITHER",          "WITHER");
        safeMap(m, "HEALTH_BOOST",    "HEALTH_BOOST");
        safeMap(m, "ABSORPTION",      "ABSORPTION");
        safeMap(m, "SATURATION",      "SATURATION");
        safeMap(m, "LUCK",            "LUCK");
        safeMap(m, "SLOW_FALLING",    "SLOW_FALLING");
        EFFECT_TYPE_MAP = Collections.unmodifiableMap(m);
    }

    private static void safeMap(final Map<PotionType, PotionEffectType> m,
                                final String pt, final String et) {
        try {
            final PotionType      p = PotionType.valueOf(pt);
            final PotionEffectType e = PotionEffectType.getByName(et);
            if (p != null && e != null) m.put(p, e);
        } catch (final IllegalArgumentException ignored) {}
    }

    private PotionEffectType potionEffectTypeFrom(final PotionType type) {
        return EFFECT_TYPE_MAP.get(type);
    }

    // ── Parse helpers ──────────────────────────────────────────

    private Material parseMaterial(final String name, final String fallback) {
        if (name == null) return Material.valueOf(fallback);
        try { return Material.valueOf(name.toUpperCase()); }
        catch (final IllegalArgumentException e) {
            log.warning("Unknown material '" + name + "' — using " + fallback + ".");
            return Material.valueOf(fallback);
        }
    }

    private PotionType parsePotionType(final String name) {
        final String upper = name.toUpperCase().replace("-", "_").replace(" ", "_");
        try { return PotionType.valueOf(upper); }
        catch (final IllegalArgumentException ignored) {}
        // Aliases: old Bukkit names → Paper 1.21 renamed enum values
        final String alias = switch (upper) {
            case "INSTANT_HEAL"   -> "HEALING";
            case "INSTANT_DAMAGE" -> "HARMING";
            case "SPEED"          -> "SWIFTNESS";
            case "JUMP_BOOST"     -> "LEAPING";
            default               -> null;
        };
        if (alias != null) {
            try { return PotionType.valueOf(alias); }
            catch (final IllegalArgumentException ignored) {}
        }
        log.warning("Unknown potion-type: '" + name + "' in kits.yml");
        return null;
    }

    @SuppressWarnings("unchecked")
    private static ConfigurationSection mapToSection(final Map<?, ?> rawMap) {
        final YamlConfiguration tempCfg = new YamlConfiguration();
        for (final Map.Entry<?, ?> entry : rawMap.entrySet()) {
            tempCfg.set(String.valueOf(entry.getKey()), entry.getValue());
        }
        return tempCfg;
    }
}