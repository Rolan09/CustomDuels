package com.customduels.managers;

import com.customduels.CustomDuels;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.logging.Level;

/**
 * Persists and evaluates the per-player duel ignore list.
 *
 * <h3>Storage</h3>
 * Data is written to {@code plugins/CustomDuels/data/ignore_list.yml}
 * whenever a change is made. The file uses the following structure:
 * <pre>
 * ignored:
 *   "550e8400-...":
 *     - "6ba7b810-..."
 *     - "6ba7b811-..."
 * </pre>
 *
 * <h3>Semantics</h3>
 * {@code isIgnoring(playerA, playerB)} = "has A blocked B?" — prevents B
 * from sending duel requests to A. Checked in DuelCommand before opening GUI.
 */
public final class IgnoreManager {

    private final CustomDuels plugin;
    /** player UUID → set of UUIDs that player has ignored */
    private final Map<UUID, Set<UUID>> ignoreMap = new HashMap<>();
    private File dataFile;

    // ── Constructor ───────────────────────────────────────────────

    public IgnoreManager(final CustomDuels plugin) {
        this.plugin = plugin;
        load();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Load / Save
    // ═══════════════════════════════════════════════════════════════

    public void load() {
        final File dataDir = new File(plugin.getDataFolder(), "data");
        if (!dataDir.exists()) dataDir.mkdirs();

        dataFile = new File(dataDir, "ignore_list.yml");
        if (!dataFile.exists()) return;

        final FileConfiguration cfg = YamlConfiguration.loadConfiguration(dataFile);
        final var section = cfg.getConfigurationSection("ignored");
        if (section == null) return;

        ignoreMap.clear();
        for (final String key : section.getKeys(false)) {
            try {
                final UUID owner = UUID.fromString(key);
                final Set<UUID> ignored = new LinkedHashSet<>();
                for (final String uuidStr : section.getStringList(key)) {
                    try { ignored.add(UUID.fromString(uuidStr)); }
                    catch (IllegalArgumentException ignored2) { /* skip corrupt entry */ }
                }
                ignoreMap.put(owner, ignored);
            } catch (final IllegalArgumentException ignored3) { /* skip corrupt key */ }
        }
        plugin.getLogger().fine("IgnoreManager: loaded " + ignoreMap.size() + " ignore list(s).");
    }

    private void save() {
        final FileConfiguration cfg = new YamlConfiguration();
        final Map<String, List<String>> out = new LinkedHashMap<>();
        ignoreMap.forEach((owner, ignored) -> {
            if (!ignored.isEmpty()) {
                out.put(owner.toString(), ignored.stream().map(UUID::toString).toList());
            }
        });
        cfg.set("ignored", out);
        try {
            cfg.save(dataFile);
        } catch (final IOException e) {
            plugin.getLogger().log(Level.SEVERE, "Failed to save ignore_list.yml!", e);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  API
    // ═══════════════════════════════════════════════════════════════

    /**
     * Returns {@code true} when {@code player} has {@code target} on their ignore list —
     * meaning {@code target} cannot send a duel request to {@code player}.
     */
    public boolean isIgnoring(final UUID player, final UUID target) {
        final Set<UUID> list = ignoreMap.get(player);
        return list != null && list.contains(target);
    }

    /**
     * Convenience: "Has {@code target} ignored {@code sender}?" (sender's request will be blocked.)
     */
    public boolean isIgnoredBy(final UUID sender, final UUID target) {
        return isIgnoring(target, sender);
    }

    /**
     * Toggles the ignore status of {@code target} in {@code player}'s list.
     *
     * @return {@code true} if the player is now ignored; {@code false} if they were unignored
     */
    public boolean toggleIgnore(final UUID player, final UUID target) {
        final Set<UUID> list = ignoreMap.computeIfAbsent(player, k -> new LinkedHashSet<>());
        final boolean added  = !list.remove(target);
        if (added) list.add(target);
        if (list.isEmpty()) ignoreMap.remove(player);
        save();
        return added;
    }

    /** Adds {@code target} to {@code player}'s ignore list. Does nothing if already present. */
    public boolean addIgnore(final UUID player, final UUID target) {
        final boolean added = ignoreMap
                .computeIfAbsent(player, k -> new LinkedHashSet<>())
                .add(target);
        if (added) save();
        return added;
    }

    /** Removes {@code target} from {@code player}'s ignore list. */
    public boolean removeIgnore(final UUID player, final UUID target) {
        final Set<UUID> list = ignoreMap.get(player);
        if (list == null || !list.remove(target)) return false;
        if (list.isEmpty()) ignoreMap.remove(player);
        save();
        return true;
    }

    /** Returns the unmodifiable ignore list of a player (may be empty). */
    public Set<UUID> getIgnoreList(final UUID player) {
        return Collections.unmodifiableSet(ignoreMap.getOrDefault(player, Collections.emptySet()));
    }

    public void reload() { load(); }
    public void cleanup() { /* nothing persistent to flush */ }
}
