package com.customduels.managers;

import com.customduels.CustomDuels;
import com.customduels.objects.Arena;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Manages all duel arenas: creation, YAML persistence, occupancy,
 * spawn assignment, and delegation to {@link ArenaRollbackManager}.
 *
 * <h3>Storage</h3>
 * Arenas are stored under the {@code arenas} key in {@code config.yml}.
 * Every admin command that modifies arena data calls {@link #saveArena(Arena)}
 * to persist the change immediately.
 *
 * <h3>Concurrent access</h3>
 * The arena registry uses a {@link ConcurrentHashMap}, so reads from any thread
 * are safe. All mutating operations (admin commands) happen on the main thread.
 *
 * <h3>Arena acquisition</h3>
 * {@link #acquireArena(int)} uses
 * {@link Arena#tryAcquire()} (CAS on an {@link java.util.concurrent.atomic.AtomicBoolean})
 * to guarantee that two simultaneous duel starts never claim the same arena —
 * even if both pass the initial "is free" check at the same time.
 */
public final class ArenaManager {

    private final CustomDuels        plugin;
    private final Logger             log;
    private final ArenaRollbackManager rollback;

    /** Thread-safe registry: arena name (lowercase) → Arena. */
    private final Map<String, Arena> arenas = new ConcurrentHashMap<>();

    // ── Constructor ───────────────────────────────────────────────

    public ArenaManager(final CustomDuels plugin) {
        this.plugin   = plugin;
        this.log      = plugin.getLogger();
        this.rollback = new ArenaRollbackManager(plugin);
        loadFromConfig();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Load / Reload
    // ═══════════════════════════════════════════════════════════════

    /**
     * Reads all arena definitions from the {@code arenas} section of
     * {@code config.yml} and populates the in-memory registry.
     * Called at startup and on {@code /duel reload}.
     */
    private void loadFromConfig() {
        arenas.clear();

        final ConfigurationSection section =
                plugin.getConfig().getConfigurationSection("arenas");
        if (section == null || section.getKeys(false).isEmpty()) {
            log.info("No arenas defined in config.yml yet. Use /duel admin create <name>.");
            return;
        }

        int loaded = 0;
        for (final String name : section.getKeys(false)) {
            final ConfigurationSection arenaSection = section.getConfigurationSection(name);
            if (arenaSection == null) continue;

            final Arena arena = Arena.loadFrom(name, arenaSection, log);
            arenas.put(arena.getName(), arena);

            if (arena.isFullyConfigured()) {
                loaded++;
                log.fine("Loaded arena '" + name + "'.");
            } else {
                log.warning("Arena '" + name + "' is incomplete (missing region or spawns).");
            }
        }

        log.info("Arenas loaded: " + loaded + " ready, " + (arenas.size() - loaded) + " incomplete.");
    }

    /**
     * Reloads arena definitions from disk (called by {@code /duel reload}).
     * Arenas that are currently occupied are kept in memory until their
     * session ends — they are not reloaded mid-duel.
     */
    public void reload() {
        // Preserve the EXACT object instance for currently-occupied arenas.
        //
        // BUG FIX: loadFromConfig() does `arenas.clear()` then builds brand-new
        // Arena objects for everything, including arenas mid-duel. The OLD
        // approach only re-applied the `occupied` FLAG to the new object via
        // tryAcquire() — but the active DuelSession still holds a reference to
        // the ORIGINAL (now orphaned) Arena object. When that duel ends and
        // calls releaseArena(session.getArena()), it mutates the OLD object's
        // flag — which has zero effect on the NEW object sitting in this map.
        // Net result: the arena was permanently stuck "occupied" forever after
        // any /duel reload that happened to run during an active duel.
        //
        // Fix: keep the SAME object reference for occupied arenas, so the live
        // session's release() call mutates the object that's actually tracked
        // here. Non-occupied arenas are reloaded normally to pick up edits.
        final Map<String, Arena> occupied = arenas.values().stream()
                .filter(Arena::isOccupied)
                .collect(Collectors.toMap(Arena::getName, a -> a));

        loadFromConfig();

        // Put the ORIGINAL objects back — same instance the active sessions hold.
        occupied.forEach(arenas::put);
        if (!occupied.isEmpty()) {
            log.info("Reload: kept " + occupied.size()
                    + " in-progress arena(s) untouched (active duel) — "
                    + String.join(", ", occupied.keySet()));
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  Persistence
    // ═══════════════════════════════════════════════════════════════

    /**
     * Persists a single arena to {@code config.yml}.
     * Must be called on the main thread (file I/O).
     */
    public void saveArena(final Arena arena) {
        // Wipe the old section first to remove stale keys
        plugin.getConfig().set("arenas." + arena.getName(), null);
        final ConfigurationSection section =
                plugin.getConfig().createSection("arenas." + arena.getName());

        arena.saveTo(section);
        plugin.saveConfig();
        log.fine("Saved arena '" + arena.getName() + "' to config.yml.");
    }

    // ═══════════════════════════════════════════════════════════════
    //  Admin command operations
    // ═══════════════════════════════════════════════════════════════

    /**
     * Creates and registers a new empty arena with the given name.
     *
     * @return the newly created arena, or {@link Optional#empty()} if the name is taken
     */
    public Optional<Arena> createArena(final String name) {
        final String key = name.toLowerCase();
        if (arenas.containsKey(key)) return Optional.empty();

        final Arena arena = new Arena(key);
        arenas.put(key, arena);
        saveArena(arena);
        return Optional.of(arena);
    }

    /**
     * Sets the first corner (pos1) of an existing arena and persists the change.
     *
     * @return {@code true} on success, {@code false} if arena not found
     */
    public boolean setPos1(final String name, final Location pos) {
        final Arena arena = arenas.get(name.toLowerCase());
        if (arena == null) return false;

        // To set a corner we need the other corner. Store temporarily.
        // If maxPoint already set (from a previous setPos2), normalize immediately.
        if (arena.getMaxPoint() != null) {
            arena.setCorners(pos, arena.getMaxPoint());
        } else {
            // Store as both corners temporarily — will be normalized when pos2 is set
            arena.setCorners(pos, pos);
        }
        // Save partial region (pos2 may still be same as pos1 until setPos2 is called)
        plugin.getConfig().set("arenas." + arena.getName() + ".world",
                pos.getWorld().getName());
        plugin.getConfig().set("arenas." + arena.getName() + ".pos1.x", pos.getBlockX());
        plugin.getConfig().set("arenas." + arena.getName() + ".pos1.y", pos.getBlockY());
        plugin.getConfig().set("arenas." + arena.getName() + ".pos1.z", pos.getBlockZ());
        plugin.saveConfig();
        return true;
    }

    /**
     * Sets the second corner (pos2) of an existing arena and re-normalizes
     * the cuboid. Persists the change.
     *
     * @return {@code true} on success, {@code false} if arena not found
     */
    public boolean setPos2(final String name, final Location pos) {
        final Arena arena = arenas.get(name.toLowerCase());
        if (arena == null) return false;

        final Location pos1 = arena.getMinPoint();
        if (pos1 != null) {
            arena.setCorners(pos1, pos);
        } else {
            arena.setCorners(pos, pos);
        }
        plugin.getConfig().set("arenas." + arena.getName() + ".pos2.x", pos.getBlockX());
        plugin.getConfig().set("arenas." + arena.getName() + ".pos2.y", pos.getBlockY());
        plugin.getConfig().set("arenas." + arena.getName() + ".pos2.z", pos.getBlockZ());
        plugin.saveConfig();
        return true;
    }

    /**
     * Sets a spawn point for a team+slot in an existing arena and persists.
     *
     * @param name  arena name
     * @param team  "team1" or "team2"
     * @param slot  1-based player slot
     * @param pos   exact spawn location with yaw/pitch (where player will be placed)
     * @return {@code true} on success, {@code false} if arena not found
     */
    public boolean setSpawn(final String name, final String team,
                            final int slot, final Location pos) {
        final Arena arena = arenas.get(name.toLowerCase());
        if (arena == null) return false;
        if (!team.equals(Arena.TEAM1) && !team.equals(Arena.TEAM2)) return false;

        arena.setSpawn(team, slot, pos);

        // Persist just the spawn key without rewriting the whole arena
        final String path = "arenas." + arena.getName() + ".spawns." + team + "." + slot;
        plugin.getConfig().set(path + ".x",     pos.getX());
        plugin.getConfig().set(path + ".y",     pos.getY());
        plugin.getConfig().set(path + ".z",     pos.getZ());
        plugin.getConfig().set(path + ".yaw",   (double) pos.getYaw());
        plugin.getConfig().set(path + ".pitch", (double) pos.getPitch());
        plugin.saveConfig();
        return true;
    }

    /**
     * Removes an arena from memory and from {@code config.yml}.
     *
     * @return {@code true} on success, {@code false} if not found
     * @throws IllegalStateException if the arena is currently occupied
     */
    public boolean deleteArena(final String name) {
        final Arena arena = arenas.get(name.toLowerCase());
        // Return false (not found/unavailable) instead of throwing — the command
        // handler expects a boolean and shows a clean message either way. Throwing
        // here produced an ugly "internal error" stack trace for the admin instead.
        if (arena == null || arena.isOccupied()) return false;

        arenas.remove(name.toLowerCase());
        plugin.getConfig().set("arenas." + name.toLowerCase(), null);
        plugin.saveConfig();
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Occupancy — used by DuelManager (Step 6)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Finds a random free, fully-configured arena that has enough spawn
     * points for the given team size, and atomically claims it.
     *
     * <p>Uses {@link Arena#tryAcquire()} (CAS) so two concurrent duel starts
     * can never claim the same arena even if they both pass the initial free-check.
     *
     * @param teamSize number of players per side (1 for 1v1, N for party)
     * @return the claimed arena, or {@link Optional#empty()} if none is available
     */
    /** Tries to acquire a specific arena by name first; falls back to any free arena. */
    public Optional<Arena> acquireArena(final int teamSize, final String preferredName) {
        if (preferredName != null && !preferredName.isBlank()) {
            final Arena pref = arenas.get(preferredName.toLowerCase());
            if (pref != null && pref.isFullyConfigured() && pref.tryAcquire()) {
                // startTracking() must run before captureChunkSnapshots() — without it,
                // captureBlock() has nothing to record against and rollback can't work.
                rollback.startTracking(pref.getName());
                rollback.captureChunkSnapshots(pref.getName(), pref);
                log.fine("Arena '" + pref.getName() + "' acquired (preferred) for team size " + teamSize + ".");
                return Optional.of(pref);
            }
        }
        return acquireArena(teamSize); // fall back
    }

    public Optional<Arena> acquireArena(final int teamSize) {
        final List<Arena> candidates = arenas.values().stream()
                .filter(Arena::isFree)
                .filter(Arena::isFullyConfigured)
                .filter(a -> a.hasEnoughSpawns(teamSize))
                .collect(Collectors.toCollection(ArrayList::new));

        Collections.shuffle(candidates); // random selection avoids always picking the same arena

        for (final Arena arena : candidates) {
            if (arena.tryAcquire()) {
                rollback.startTracking(arena.getName());
                rollback.captureChunkSnapshots(arena.getName(), arena);
                log.fine("Arena '" + arena.getName() + "' acquired for team size " + teamSize + ".");
                return Optional.of(arena);
            }
        }

        return Optional.empty();
    }

    /**
     * Rolls back all block changes in the arena and releases it back to the pool.
     *
     * <p><strong>Must be called on the Bukkit main thread</strong>
     * (block updates require the main thread).
     *
     * @param arena the arena whose duel just ended
     */
    public void releaseArena(final Arena arena) {
        rollback.rollback(arena.getName());
        arena.release();
        log.fine("Arena '" + arena.getName() + "' released.");
    }

    // ═══════════════════════════════════════════════════════════════
    //  Location queries
    // ═══════════════════════════════════════════════════════════════

    /**
     * Returns the arena that contains the given location, regardless of
     * whether it is occupied or free.
     */
    public boolean setSpecPoint(final String arenaName, final Location loc) {
        final Arena arena = arenas.get(arenaName.toLowerCase());
        if (arena == null) return false;
        arena.setSpecPoint(loc);
        final String path = "arenas." + arenaName.toLowerCase() + ".spec-point";
        plugin.getConfig().set(path + ".world", loc.getWorld() != null ? loc.getWorld().getName() : "world");
        plugin.getConfig().set(path + ".x",     loc.getX());
        plugin.getConfig().set(path + ".y",     loc.getY());
        plugin.getConfig().set(path + ".z",     loc.getZ());
        plugin.getConfig().set(path + ".yaw",   (double) loc.getYaw());
        plugin.getConfig().set(path + ".pitch", (double) loc.getPitch());
        plugin.saveConfig();
        return true;
    }

    public Optional<Arena> getArenaContaining(final Location loc) {
        if (loc == null) return Optional.empty();
        return arenas.values().stream()
                .filter(a -> a.contains(loc))
                .findFirst();
    }

    /**
     * Returns the <em>occupied</em> arena that contains the given location.
     * Used by {@link com.customduels.listeners.ArenaBlockListener} to check
     * whether a block event needs tracking.
     */
    /** Returns an arena that contains this location but has NO active duel (idle = safe to protect). */
    public Arena getIdleArenaAt(final Location loc) {
        return arenas.values().stream()
                .filter(a -> !a.isOccupied() && a.contains(loc))
                .findFirst().orElse(null);
    }

    public Optional<Arena> getActiveArenaContaining(final Location loc) {
        if (loc == null) return Optional.empty();
        return arenas.values().stream()
                .filter(Arena::isOccupied)
                .filter(a -> a.contains(loc))
                .findFirst();
    }

    /**
     * Returns {@code true} when the given location is inside any arena
     * (occupied or free). Used by boundary protection listeners (Step 6).
     */
    public boolean isInsideAnyArena(final Location loc) {
        return getArenaContaining(loc).isPresent();
    }

    // ═══════════════════════════════════════════════════════════════
    //  General queries
    // ═══════════════════════════════════════════════════════════════

    public Optional<Arena> getArena(final String name) {
        return Optional.ofNullable(arenas.get(name.toLowerCase()));
    }

    public Collection<Arena> getAllArenas() {
        return Collections.unmodifiableCollection(arenas.values());
    }

    /** Returns only arenas that currently have an active duel in progress. */
    public Collection<Arena> getActiveArenas() {
        return arenas.values().stream()
                .filter(Arena::isOccupied)
                .collect(java.util.stream.Collectors.toList());
    }

    public int getArenaCount() { return arenas.size(); }

    public int getFreeArenaCount() {
        return (int) arenas.values().stream().filter(Arena::isFree).count();
    }

    // ── Expose rollback manager for block listener ─────────────────
    public ArenaRollbackManager getRollbackManager() { return rollback; }

    public void cleanup() {
        // Called on shutdown — any occupied arenas were force-ended by DuelManager
        arenas.values().stream()
                .filter(Arena::isOccupied)
                .forEach(a -> rollback.rollback(a.getName()));
    }
}