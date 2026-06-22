package com.customduels.managers;

import com.customduels.CustomDuels;
import com.customduels.objects.DuelSettings;
import com.customduels.objects.Kit;
import com.customduels.objects.PlayerInventorySnapshot;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manages per-player inventory snapshots for all three duel modes.
 *
 * <h3>Non-stackable item distribution in applyKit()</h3>
 * Items whose {@code maxStackSize == 1} (e.g. Totems of Undying) may arrive
 * from {@link Kit} as a single-slot entry because KitManager already splits
 * them at parse time. As a safety net, this class also distributes any
 * remaining non-stackable stacks one-per-slot before filling the rest with
 * the configured fill item.
 */
public final class InventoryCacheManager {

    private final CustomDuels plugin;
    private final Logger       log;
    private final Map<UUID, PlayerInventorySnapshot> cache = new HashMap<>();

    public InventoryCacheManager(final CustomDuels plugin) {
        this.plugin = plugin;
        this.log    = plugin.getLogger();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Shulker check
    // ═══════════════════════════════════════════════════════════════

    public boolean hasShulkerBox(final Player player) {
        final PlayerInventory inv = player.getInventory();
        for (final ItemStack item : inv.getStorageContents()) { if (isShulker(item)) return true; }
        for (final ItemStack item : inv.getArmorContents())   { if (isShulker(item)) return true; }
        return isShulker(inv.getItemInOffHand());
    }

    private static boolean isShulker(final ItemStack item) {
        return item != null && !item.getType().isAir() && Tag.SHULKER_BOXES.isTagged(item.getType());
    }

    // ═══════════════════════════════════════════════════════════════
    //  KIT MODE — capture + clear + apply kit
    // ═══════════════════════════════════════════════════════════════

    public boolean captureAndPrepareForKit(final Player player, final Kit kit) {
        if (!captureInternal(player)) return false;
        clearInventory(player);
        resetCombatState(player);
        applyKit(player, kit);
        // 1-tick safety net — if the player had an item on their cursor (drag-and-drop)
        // when closeInventory() fired, Paper may return it to their inventory asynchronously.
        // Nulling the cursor on the next tick catches this before combat begins.
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline()) return;
            final org.bukkit.inventory.ItemStack cur = player.getItemOnCursor();
            if (cur != null && !cur.getType().isAir()) {
                player.setItemOnCursor(null); // kit mode — cursor item is not theirs
                player.updateInventory();
            }
        }, 1L);
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  OWN_KEEP / OWN_DROP MODE — snapshot only
    // ═══════════════════════════════════════════════════════════════

    public boolean captureSnapshot(final Player player) {
        if (!captureInternal(player)) return false;
        resetCombatState(player);
        // Close any open container so items return to the inventory before capture.
        // (snapshot already taken above, but close to prevent desync on teleport)
        player.closeInventory();
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Restore
    // ═══════════════════════════════════════════════════════════════

    public boolean restoreInventory(final Player player) {
        final PlayerInventorySnapshot snap = cache.remove(player.getUniqueId());
        if (snap == null) {
            log.warning("restoreInventory: no cached snapshot for " + player.getName());
            return false;
        }
        clearInventory(player);
        snap.restore(player);
        log.fine("Inventory restored for " + player.getName() + ".");
        return true;
    }

    public boolean hasSnapshot(final UUID uuid)      { return cache.containsKey(uuid); }
    public void    removeSnapshot(final UUID uuid)   { cache.remove(uuid); }

    // ═══════════════════════════════════════════════════════════════
    //  OWN_DROP — drop cached items on the arena ground
    // ═══════════════════════════════════════════════════════════════

    public void dropCachedInventory(final Player player, final Location location) {
        final UUID uuid = player != null ? player.getUniqueId() : null;
        if (uuid == null) return;
        final PlayerInventorySnapshot snap = cache.remove(uuid);
        if (snap == null) return;
        dropItems(snap.getStorageContents(), location);
        dropItems(snap.getArmorContents(),   location);
        final ItemStack offhand = snap.getOffhandItem();
        if (offhand != null && !offhand.getType().isAir()) dropItem(offhand, location);
    }

    // ═══════════════════════════════════════════════════════════════
    //  Kit application
    // ═══════════════════════════════════════════════════════════════

    public void applyKit(final Player player, final Kit kit) {
        final PlayerInventory inv = player.getInventory();

        // ── Armor ─────────────────────────────────────────────────
        setArmorPiece(inv, kit.getHelmet(),     ArmorSlot.HELMET);
        setArmorPiece(inv, kit.getChestplate(), ArmorSlot.CHESTPLATE);
        setArmorPiece(inv, kit.getLeggings(),   ArmorSlot.LEGGINGS);
        setArmorPiece(inv, kit.getBoots(),      ArmorSlot.BOOTS);

        // ── Offhand ───────────────────────────────────────────────
        final ItemStack offhand = kit.getOffhandItem();
        if (offhand != null) inv.setItemInOffHand(offhand);

        // ── Slotted items (with non-stackable safety net) ─────────
        kit.getSlottedItemClones().forEach((startSlot, item) -> {
            if (item == null || item.getType().isAir()) return;

            // Safety net: if KitManager didn't split non-stackables, do it here.
            if (item.getMaxStackSize() == 1 && item.getAmount() > 1) {
                distributeNonStackable(inv, item, startSlot);
            } else if (startSlot >= 0 && startSlot <= 35) {
                inv.setItem(startSlot, item);
            }
        });

        // ── fill-remaining ────────────────────────────────────────
        if (kit.hasFillItem()) {
            final ItemStack fill     = kit.getFillItemClone();
            final ItemStack[] storage = inv.getStorageContents();
            boolean modified = false;
            for (int i = 0; i < storage.length; i++) {
                if (storage[i] == null || storage[i].getType().isAir()) {
                    storage[i] = fill.clone();
                    modified = true;
                }
            }
            if (modified) inv.setStorageContents(storage);
        }
    }

    /**
     * Distributes a non-stackable item (e.g. Totem of Undying) across
     * individual slots starting from {@code startSlot}, one item per slot.
     */
    private static void distributeNonStackable(final PlayerInventory inv,
                                               final ItemStack proto,
                                               final int startSlot) {
        final ItemStack single = proto.clone();
        single.setAmount(1);
        final int total = proto.getAmount();
        int placed = 0;

        for (int slot = startSlot; slot <= 35 && placed < total; slot++) {
            final ItemStack existing = inv.getItem(slot);
            if (existing == null || existing.getType().isAir()) {
                inv.setItem(slot, single.clone());
                placed++;
            }
        }
    }

    // ── Inventory helpers ─────────────────────────────────────────

    public void clearInventory(final Player player) {
        // Close any open inventory first — crafting-grid items return to the main inventory.
        player.closeInventory();
        // Clear cursor item (item being dragged by the mouse)
        player.setItemOnCursor(null);

        final PlayerInventory inv = player.getInventory();
        inv.clear();
        inv.setArmorContents(new ItemStack[4]);
        inv.setItemInOffHand(new ItemStack(Material.AIR));
        player.clearActivePotionEffects();
        // Force client-side sync to prevent visual inventory desyncs
        player.updateInventory();
    }

    public void resetCombatState(final Player player) {
        player.setFoodLevel(20);
        player.setSaturation(5.0f);
        player.setHealth(player.getMaxHealth());
        player.setFireTicks(0);
        player.setFallDistance(0f);
    }

    public void cleanup() { cache.clear(); }
    public void reload()  { /* no files */ }

    // ── Private helpers ───────────────────────────────────────────

    private boolean captureInternal(final Player player) {
        if (cache.containsKey(player.getUniqueId())) {
            // Refuse to overwrite — prevents losing the original inventory if
            // captureAndPrepareForKit is somehow called twice (e.g., party race condition).
            log.warning("captureInternal: snapshot already exists for " + player.getName()
                    + " — skipping to protect original inventory.");
            return false;
        }
        try {
            cache.put(player.getUniqueId(), PlayerInventorySnapshot.capture(player));
            return true;
        } catch (final Exception e) {
            log.log(Level.SEVERE, "Failed to capture inventory for " + player.getName(), e);
            return false;
        }
    }

    private enum ArmorSlot { HELMET, CHESTPLATE, LEGGINGS, BOOTS }

    private static void setArmorPiece(final PlayerInventory inv,
                                      final ItemStack item, final ArmorSlot slot) {
        if (item == null) return;
        switch (slot) {
            case HELMET     -> inv.setHelmet(item);
            case CHESTPLATE -> inv.setChestplate(item);
            case LEGGINGS   -> inv.setLeggings(item);
            case BOOTS      -> inv.setBoots(item);
        }
    }

    /**
     * Drops cached inventory on the ground at {@code location} using UUID only.
     * Works correctly even when the player is in the process of disconnecting
     * (e.g. called from onQuit). Unlike the Player-based overload, this never
     * returns early due to null-player checks.
     *
     * Used for OWN_DROP mode so items are dropped even when a player
     * disconnects during a no-keep duel.
     */
    public void dropCachedInventory(final UUID uuid, final Location location) {
        final PlayerInventorySnapshot snap = cache.remove(uuid);
        if (snap == null) return;
        dropItems(snap.getStorageContents(), location);
        dropItems(snap.getArmorContents(),   location);
        final ItemStack offhand = snap.getOffhandItem();
        if (offhand != null && !offhand.getType().isAir()) dropItem(offhand, location);
    }

    /**
     * Drops the player's CURRENT live inventory on the ground at {@code location}.
     * Used for OWN_DROP forfeit — the player is still online during PlayerQuitEvent,
     * so we can read their actual live items and drop them on the arena.
     *
     * After calling this, clear the player's inventory so Minecraft saves an empty one.
     */
    public void dropLiveInventory(final Player player, final Location location) {
        final PlayerInventory inv = player.getInventory();
        dropItems(inv.getStorageContents(), location);
        dropItems(inv.getArmorContents(), location);
        final ItemStack offhand = inv.getItemInOffHand();
        if (offhand != null && !offhand.getType().isAir()) dropItem(offhand, location);
    }

    private static void dropItems(final ItemStack[] items, final Location loc) {
        if (items == null) return;
        for (final ItemStack item : items) dropItem(item, loc);
    }

    private static void dropItem(final ItemStack item, final Location loc) {
        if (item == null || item.getType().isAir() || loc.getWorld() == null) return;
        final Item dropped = loc.getWorld().dropItem(loc, item);
        dropped.setPickupDelay(20);
    }
}