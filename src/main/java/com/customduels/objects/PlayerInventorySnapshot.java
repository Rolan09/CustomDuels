package com.customduels.objects;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.potion.PotionEffect;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * Immutable, in-memory deep-copy of a player's full inventory state
 * captured immediately before a duel begins.
 *
 * <h3>What is captured</h3>
 * <ul>
 *   <li>Storage slots 0–35 (hotbar + main inventory)</li>
 *   <li>Armor slots (boots, leggings, chestplate, helmet)</li>
 *   <li>Offhand slot</li>
 *   <li>All active potion effects (type, duration, amplifier, flags)</li>
 *   <li>Experience level and fractional progress</li>
 *   <li>Food level and saturation</li>
 *   <li>Current health (for OWN_KEEP respawn restoration)</li>
 * </ul>
 *
 * <h3>Deep-copy semantics</h3>
 * {@link PlayerInventory#getStorageContents()} and
 * {@link PlayerInventory#getArmorContents()} already return new arrays
 * with each {@link ItemStack} individually cloned via Paper's component-based
 * {@code ItemStack.copy()} pipeline — this preserves <em>all</em> NBT data,
 * including custom-model-data, AxShulkers payload, and enchantments.
 * No additional serialization step is required for in-memory storage.
 *
 * <h3>Lifecycle</h3>
 * A snapshot is created in {@link com.customduels.managers.InventoryCacheManager}
 * at duel start and consumed (then discarded) at duel end. It is never
 * persisted to disk.
 */
public final class PlayerInventorySnapshot {

    // ── Inventory contents ────────────────────────────────────────
    /** 36-element array (indices 0–35). Null entries = empty slots. */
    private final ItemStack[] storageContents;
    /** 4-element array: index 0 = boots, 1 = leggings, 2 = chestplate, 3 = helmet. */
    private final ItemStack[] armorContents;
    /** The item held in the offhand slot; may be null / AIR. */
    private final ItemStack   offhandItem;

    // ── Status effects ────────────────────────────────────────────
    private final List<PotionEffect> potionEffects;

    // ── XP ────────────────────────────────────────────────────────
    private final int   expLevel;
    private final float expProgress;

    // ── Food ─────────────────────────────────────────────────────
    private final int   foodLevel;
    private final float saturation;

    // ── Health ────────────────────────────────────────────────────
    /** Stored so OWN_KEEP mode can restore health after a simulated death. */
    private final double health;

    // ── Constructor ───────────────────────────────────────────────

    private PlayerInventorySnapshot(final ItemStack[] storage,
                                    final ItemStack[] armor,
                                    final ItemStack   offhand,
                                    final Collection<PotionEffect> effects,
                                    final int expLevel, final float expProgress,
                                    final int foodLevel, final float saturation,
                                    final double health) {
        this.storageContents = storage;
        this.armorContents   = armor;
        this.offhandItem     = offhand;
        this.potionEffects   = Collections.unmodifiableList(new ArrayList<>(effects));
        this.expLevel        = expLevel;
        this.expProgress     = expProgress;
        this.foodLevel       = foodLevel;
        this.saturation      = saturation;
        this.health          = health;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Factory
    // ═══════════════════════════════════════════════════════════════

    /**
     * Captures the current state of {@code player}'s inventory into an
     * immutable snapshot.
     *
     * <p>All {@link ItemStack}s are deep-cloned by Paper's inventory API
     * (each item is copied through the internal Minecraft component pipeline),
     * so subsequent changes to the player's inventory do not affect this snapshot.
     *
     * @param player the player whose state is being captured; must be online
     * @return a fully populated {@code PlayerInventorySnapshot}
     */
    public static PlayerInventorySnapshot capture(final Player player) {
        final PlayerInventory inv = player.getInventory();

        // Paper's getStorageContents() / getArmorContents() clone each ItemStack
        final ItemStack[] storage = inv.getStorageContents();
        final ItemStack[] armor   = inv.getArmorContents();
        // getItemInOffHand() returns a live reference — clone explicitly
        final ItemStack   offhand = inv.getItemInOffHand().clone();

        return new PlayerInventorySnapshot(
                storage, armor, offhand,
                player.getActivePotionEffects(),
                player.getLevel(), player.getExp(),
                player.getFoodLevel(), player.getSaturation(),
                player.getHealth()
        );
    }

    // ═══════════════════════════════════════════════════════════════
    //  Restore
    // ═══════════════════════════════════════════════════════════════

    /**
     * Restores this snapshot onto {@code player}, overwriting their current
     * inventory, effects, XP, and food.
     *
     * <p>Must be called on the Bukkit <strong>main thread</strong>.
     *
     * @param player the player to restore; must be online
     */
    public void restore(final Player player) {
        final PlayerInventory inv = player.getInventory();

        // ── Inventory ─────────────────────────────────────────────
        inv.setStorageContents(storageContents);
        inv.setArmorContents(armorContents);
        inv.setItemInOffHand(offhandItem);

        // ── Effects ───────────────────────────────────────────────
        player.clearActivePotionEffects();
        for (final PotionEffect effect : potionEffects) {
            player.addPotionEffect(effect);
        }

        // ── XP ────────────────────────────────────────────────────
        player.setLevel(expLevel);
        player.setExp(expProgress);

        // ── Food ──────────────────────────────────────────────────
        player.setFoodLevel(foodLevel);
        player.setSaturation(saturation);

        // ── Health ────────────────────────────────────────────────
        // Clamp to current max health to avoid IllegalArgumentException
        final double maxHealth = player.getMaxHealth();
        player.setHealth(Math.min(health, maxHealth));
    }

    // ═══════════════════════════════════════════════════════════════
    //  Accessors (for OWN_DROP disconnect — drop items on ground)
    // ═══════════════════════════════════════════════════════════════

    /** Returns a copy of the 36-slot storage contents. */
    public ItemStack[] getStorageContents() { return storageContents.clone(); }

    /** Returns a copy of the 4-slot armor contents. */
    public ItemStack[] getArmorContents()   { return armorContents.clone(); }

    /** Returns the offhand item clone; may be null or AIR. */
    public ItemStack getOffhandItem()       { return offhandItem.clone(); }

    public int    getExpLevel()    { return expLevel;    }
    public float  getExpProgress() { return expProgress; }
    public int    getFoodLevel()   { return foodLevel;   }
    public float  getSaturation()  { return saturation;  }
    public double getHealth()      { return health;      }
}
