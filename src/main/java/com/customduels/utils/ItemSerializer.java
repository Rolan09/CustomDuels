package com.customduels.utils;

import org.bukkit.inventory.ItemStack;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;

/**
 * Provides deep-copy serialization of {@link ItemStack} arrays using
 * Bukkit's own binary serialization (preserves all NBT data, custom
 * model data, enchantments, etc.).
 *
 * <h3>Why not ItemStack#clone()?</h3>
 * {@code clone()} does a shallow copy of the ItemMeta map. Binary
 * serialization goes through Bukkit's full deserialization pipeline,
 * which correctly handles compound NBT tags, custom AxShulker/MMOItems
 * payloads, and Minecraft 1.21 component-based data.
 *
 * <p>Full integration with {@link com.customduels.managers.InventoryCacheManager}
 * will be completed in Step 4.
 */
public final class ItemSerializer {

    private ItemSerializer() {}

    /**
     * Serializes an array of {@link ItemStack}s (including nulls for empty slots)
     * into a Base64-encoded string safe for storage in memory or YAML.
     *
     * @throws IOException if Bukkit's serializer encounters an error
     */
    public static String toBase64(final ItemStack[] items) throws IOException {
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream();
             BukkitObjectOutputStream oos = new BukkitObjectOutputStream(bos)) {

            oos.writeInt(items.length);
            for (final ItemStack item : items) {
                oos.writeObject(item); // null-safe — Bukkit handles null slots
            }
            return Base64.getEncoder().encodeToString(bos.toByteArray());
        }
    }

    /**
     * Deserializes a Base64 string produced by {@link #toBase64} back into
     * an {@link ItemStack} array of the original length.
     *
     * @throws IOException            on I/O errors
     * @throws ClassNotFoundException if Bukkit cannot resolve a serialized class
     */
    public static ItemStack[] fromBase64(final String data)
            throws IOException, ClassNotFoundException {

        final byte[] bytes = Base64.getDecoder().decode(data);
        try (ByteArrayInputStream bis = new ByteArrayInputStream(bytes);
             BukkitObjectInputStream ois = new BukkitObjectInputStream(bis)) {

            final int length = ois.readInt();
            final ItemStack[] items = new ItemStack[length];
            for (int i = 0; i < length; i++) {
                items[i] = (ItemStack) ois.readObject();
            }
            return items;
        }
    }

    /**
     * Creates a true deep copy of a single {@link ItemStack} (or null).
     * Preserves all NBT data including custom payloads.
     */
    public static ItemStack deepCopy(final ItemStack original) {
        if (original == null) return null;
        try {
            final ItemStack[] wrapped = toBase64(new ItemStack[]{original})
                    .isEmpty() ? new ItemStack[]{null}
                               : fromBase64(toBase64(new ItemStack[]{original}));
            return wrapped[0];
        } catch (IOException | ClassNotFoundException e) {
            // Fallback to Bukkit clone — should not happen in practice
            return original.clone();
        }
    }
}
