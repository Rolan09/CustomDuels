package com.customduels.objects;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable kit definition parsed from {@code kits.yml}.
 *
 * <p>All {@link ItemStack}s are pre-built by {@link com.customduels.managers.KitManager}
 * at load time and are <em>prototypes</em>: every time the kit is applied to a
 * player, each item is individually {@link ItemStack#clone() cloned} from these
 * prototypes. This ensures independent NBT trees per player.
 *
 * <h3>Slots</h3>
 * <ul>
 *   <li>{@code slottedItems} — explicit slot assignments (0–35).</li>
 *   <li>{@code fillItem} — if non-null, every remaining empty slot (0–35) that
 *       is not in {@code slottedItems} is filled with a clone of this item.
 *       Corresponds to {@code fill-remaining: true} in kits.yml.</li>
 * </ul>
 */
public final class Kit {

    // ── Metadata ──────────────────────────────────────────────────
    private final String       id;
    private final String       displayName;   // MiniMessage format
    private final int          guiSlot;       // slot in DuelSetupGUI (-1 = not shown)
    private final Material     icon;
    private final List<String> description;   // MiniMessage lines

    // ── Armor ─────────────────────────────────────────────────────
    private final ItemStack helmet;
    private final ItemStack chestplate;
    private final ItemStack leggings;
    private final ItemStack boots;

    // ── Offhand ───────────────────────────────────────────────────
    private final ItemStack offhandItem;      // nullable

    // ── Inventory items ───────────────────────────────────────────
    /** Explicitly-placed items. Key = slot index (0–35). */
    private final Map<Integer, ItemStack> slottedItems;
    /** Prototype for fill-remaining; null if not used. */
    private final ItemStack fillItem;

    // ── Constructor (use Builder) ─────────────────────────────────

    private Kit(final Builder b) {
        this.id           = Objects.requireNonNull(b.id,          "id");
        this.displayName  = Objects.requireNonNull(b.displayName, "displayName");
        this.guiSlot      = b.guiSlot;
        this.icon         = Objects.requireNonNull(b.icon,        "icon");
        this.description  = Collections.unmodifiableList(new ArrayList<>(b.description));
        this.helmet       = b.helmet;
        this.chestplate   = b.chestplate;
        this.leggings     = b.leggings;
        this.boots        = b.boots;
        this.offhandItem  = b.offhandItem;
        this.slottedItems = Collections.unmodifiableMap(new LinkedHashMap<>(b.slottedItems));
        this.fillItem     = b.fillItem;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Accessors
    // ═══════════════════════════════════════════════════════════════

    public String       getId()          { return id;          }
    public String       getDisplayName() { return displayName; }

    /**
     * Returns the kit name stripped of MiniMessage tags — safe for Legacy §-format chat.
     * E.g. {@code "<gradient:red:gold><bold>Wind Mace</bold></gradient>"} → {@code "Wind Mace"}
     */
    public String getPlainDisplayName() {
        try {
            final net.kyori.adventure.text.Component comp =
                    net.kyori.adventure.text.minimessage.MiniMessage.miniMessage().deserialize(displayName);
            return net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
                    .plainText().serialize(comp);
        } catch (final Exception ignored) {
            return displayName.replaceAll("<[^>]+>", "");
        }
    }

    public int getGuiSlot() { return guiSlot; }

    /** Formats the kit name for Legacy §-format chat messages: §d§l§o[Kit Name] */
    public String getChatDisplayName() {
        return "§d§l§o[" + getPlainDisplayName() + "]";
    }
    public Material     getIcon()        { return icon;        }
    public List<String> getDescription() { return description; }

    /** Returns a clone of the helmet prototype, or {@code null} if none. */
    public ItemStack getHelmet()     { return helmet     == null ? null : helmet.clone();     }
    public ItemStack getChestplate() { return chestplate == null ? null : chestplate.clone(); }
    public ItemStack getLeggings()   { return leggings   == null ? null : leggings.clone();   }
    public ItemStack getBoots()      { return boots      == null ? null : boots.clone();      }
    public ItemStack getOffhandItem(){ return offhandItem == null ? null : offhandItem.clone();}

    /**
     * Returns a cloned map of the explicitly slotted items.
     * Each value is already a fresh clone of the prototype.
     */
    public Map<Integer, ItemStack> getSlottedItemClones() {
        final Map<Integer, ItemStack> clones = new LinkedHashMap<>(slottedItems.size());
        slottedItems.forEach((slot, item) -> clones.put(slot, item.clone()));
        return clones;
    }

    /**
     * Returns a clone of the fill-remaining item prototype,
     * or {@code null} when the kit has no fill-remaining definition.
     */
    public ItemStack getFillItemClone() {
        return fillItem == null ? null : fillItem.clone();
    }

    public boolean hasFillItem() { return fillItem != null; }

    // ═══════════════════════════════════════════════════════════════
    //  Builder
    // ═══════════════════════════════════════════════════════════════

    public static Builder builder(final String id) { return new Builder(id); }

    public static final class Builder {
        private final String              id;
        private       String              displayName  = "Unknown Kit";
        private       int                 guiSlot      = -1;
        private       Material            icon         = Material.WOODEN_SWORD;
        private final List<String>        description  = new ArrayList<>();
        private       ItemStack           helmet, chestplate, leggings, boots, offhandItem, fillItem;
        private final Map<Integer, ItemStack> slottedItems = new LinkedHashMap<>();

        private Builder(final String id) { this.id = id; }

        public Builder displayName(final String name)  { this.displayName = name; return this; }
        public Builder guiSlot(final int slot)          { this.guiSlot = slot;    return this; }
        public Builder icon(final Material mat)        { this.icon = mat;         return this; }
        public Builder description(final List<String> d) { description.addAll(d); return this; }
        public Builder helmet(final ItemStack i)       { this.helmet     = i; return this; }
        public Builder chestplate(final ItemStack i)   { this.chestplate = i; return this; }
        public Builder leggings(final ItemStack i)     { this.leggings   = i; return this; }
        public Builder boots(final ItemStack i)        { this.boots      = i; return this; }
        public Builder offhand(final ItemStack i)      { this.offhandItem = i; return this; }
        public Builder slot(final int slot, final ItemStack i) {
            slottedItems.put(slot, i); return this;
        }
        public Builder fillItem(final ItemStack i)     { this.fillItem = i; return this; }

        public Kit build() { return new Kit(this); }
    }

    @Override
    public String toString() {
        return "Kit{id='" + id + "', slots=" + slottedItems.size()
                + ", fill=" + (fillItem != null) + "}";
    }
}
