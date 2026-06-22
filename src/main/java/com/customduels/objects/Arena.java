package com.customduels.objects;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/**
 * Represents a single duel arena — a named cuboid region on the server
 * with two sets of spawn points (one per team) and an atomic occupancy flag.
 *
 * <h3>Thread safety</h3>
 * <ul>
 *   <li>The occupancy flag uses {@link AtomicBoolean} for lock-free CAS operations.</li>
 *   <li>Spawn maps are {@link LinkedHashMap}s (insertion-ordered) protected by the
 *       assumption that writes only happen on the main thread (admin commands).</li>
 *   <li>Read-only access from async threads is safe.</li>
 * </ul>
 *
 * <h3>Serialization format (config.yml)</h3>
 * <pre>
 * arenas:
 *   my_arena:
 *     world: "world"
 *     pos1: {x: 100, y: 64,  z: 100}
 *     pos2: {x: 150, y: 90,  z: 150}
 *     spawns:
 *       team1:
 *         1: {x: 110.5, y: 65.0, z: 125.5, yaw: 0.0,   pitch: 0.0}
 *       team2:
 *         1: {x: 140.5, y: 65.0, z: 125.5, yaw: 180.0, pitch: 0.0}
 * </pre>
 */
public final class Arena {

    // ── Constants ─────────────────────────────────────────────────
    public static final String TEAM1 = "team1";
    public static final String TEAM2 = "team2";

    // ── Fields ────────────────────────────────────────────────────
    private final String name;

    /** Minimum (normalized) corner of the cuboid — lowest X, Y, Z. */
    private Location minPoint;
    /** Maximum (normalized) corner of the cuboid — highest X, Y, Z. */
    private Location maxPoint;

    /**
     * Ordered spawn points for each team.
     * Key = player slot (1-based): slot 1 = first player in team, etc.
     */
    private final Map<Integer, Location> team1Spawns = new LinkedHashMap<>();
    private final Map<Integer, Location> team2Spawns = new LinkedHashMap<>();

    /**
     * Atomic flag — {@code true} when a duel session is using this arena.
     * Uses CAS semantics via {@link #tryAcquire()} for race-free acquisition.
     */
    private final AtomicBoolean occupied  = new AtomicBoolean(false);
    /** Spectator viewpoint for /duel spectate. Nullable. */
    private Location             specPoint = null;

    // ── Constructor ───────────────────────────────────────────────

    public Arena(final String name) {
        this.name = Objects.requireNonNull(name, "arena name").toLowerCase();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Region
    // ═══════════════════════════════════════════════════════════════

    /**
     * Sets and normalizes the two cuboid corners.
     * After this call, {@link #getMinPoint()} is guaranteed to have the
     * lowest coordinates and {@link #getMaxPoint()} the highest.
     *
     * @param pos1 any corner
     * @param pos2 the opposite corner
     */
    public void setCorners(final Location pos1, final Location pos2) {
        Objects.requireNonNull(pos1, "pos1");
        Objects.requireNonNull(pos2, "pos2");
        final World world = Objects.requireNonNull(pos1.getWorld(), "pos1 world");

        this.minPoint = new Location(world,
                Math.min(pos1.getBlockX(), pos2.getBlockX()),
                Math.min(pos1.getBlockY(), pos2.getBlockY()),
                Math.min(pos1.getBlockZ(), pos2.getBlockZ()));
        this.maxPoint = new Location(world,
                Math.max(pos1.getBlockX(), pos2.getBlockX()),
                Math.max(pos1.getBlockY(), pos2.getBlockY()),
                Math.max(pos1.getBlockZ(), pos2.getBlockZ()));
    }

    /**
     * Returns {@code true} when the given location is inside this arena's
     * cuboid (inclusive on all sides, block-coordinate comparison).
     */
    public boolean contains(final Location loc) {
        if (loc == null || loc.getWorld() == null || !isRegionDefined()) return false;
        if (!loc.getWorld().getUID().equals(minPoint.getWorld().getUID())) return false;

        final int x = loc.getBlockX();
        final int y = loc.getBlockY();
        final int z = loc.getBlockZ();
        // ±1 block tolerance on all axes.
        //
        // Why: when an admin runs /setpos while standing ON the floor (block at Y=60),
        // Bukkit reports the player's feet at Y=61 (the AIR block), so minY is stored as 61.
        // Without tolerance, the floor block (Y=60) is outside the arena and not tracked
        // by the rollback system. With ±1, both floor/ceiling are included, block capture
        // works correctly, and protection stops players 1 block OUTSIDE the visible walls —
        // which is actually better (they can't clip through the boundary).
        return x >= minPoint.getBlockX() - 1 && x <= maxPoint.getBlockX() + 1
                && y >= minPoint.getBlockY() - 1 && y <= maxPoint.getBlockY() + 1
                && z >= minPoint.getBlockZ() - 1 && z <= maxPoint.getBlockZ() + 1;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Spawn management
    // ═══════════════════════════════════════════════════════════════

    /**
     * Sets a spawn point for a specific team and player slot.
     *
     * @param team  {@value #TEAM1} or {@value #TEAM2}
     * @param slot  1-based slot index (1 = first player, 2 = second, …)
     * @param loc   spawn location with yaw/pitch
     */
    public void setSpawn(final String team, final int slot, final Location loc) {
        final Map<Integer, Location> map = resolveTeamMap(team);
        if (map == null) throw new IllegalArgumentException("Unknown team: " + team);
        map.put(slot, loc.clone());
    }

    /**
     * Returns the spawn location for the given team + slot, or
     * {@link Optional#empty()} if not set.
     */
    public Optional<Location> getSpawn(final String team, final int slot) {
        final Map<Integer, Location> map = resolveTeamMap(team);
        if (map == null) return Optional.empty();
        final Location loc = map.get(slot);
        return loc == null ? Optional.empty() : Optional.of(loc.clone());
    }

    /** Unmodifiable view of team1's spawn map (slot → location). */
    public Map<Integer, Location> getTeam1Spawns() {
        return Collections.unmodifiableMap(team1Spawns);
    }

    /** Unmodifiable view of team2's spawn map (slot → location). */
    public Map<Integer, Location> getTeam2Spawns() {
        return Collections.unmodifiableMap(team2Spawns);
    }

    // ═══════════════════════════════════════════════════════════════
    //  Validation
    // ═══════════════════════════════════════════════════════════════

    /** {@code true} when both cuboid corners have been set. */
    public boolean isRegionDefined() {
        return minPoint != null && maxPoint != null;
    }

    /**
     * {@code true} when the arena is fully usable:
     * region defined AND at least one spawn set for each team.
     */
    public boolean isFullyConfigured() {
        return isRegionDefined() && !team1Spawns.isEmpty() && !team2Spawns.isEmpty();
    }

    /**
     * Returns {@code true} when both teams have a spawn for every slot
     * from 1 to {@code teamSize} (inclusive).
     *
     * @param teamSize number of players per team (1 for 1v1, N for party)
     */
    public boolean hasEnoughSpawns(final int teamSize) {
        for (int i = 1; i <= teamSize; i++) {
            if (!team1Spawns.containsKey(i) || !team2Spawns.containsKey(i)) {
                return false;
            }
        }
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Atomic occupancy
    // ═══════════════════════════════════════════════════════════════

    /** Returns {@code true} when a duel session is currently using this arena. */
    public boolean isOccupied() { return occupied.get(); }

    /** Returns {@code true} when the arena is available for a new duel. */
    public boolean isFree() { return !occupied.get(); }

    /**
     * Atomically acquires the arena if it is currently free.
     *
     * @return {@code true} if this caller successfully claimed the arena;
     *         {@code false} if another thread already claimed it
     */
    public boolean tryAcquire() { return occupied.compareAndSet(false, true); }

    /** Releases the arena back to the free pool after a duel ends. */
    public void release() { occupied.set(false); }

    // ═══════════════════════════════════════════════════════════════
    //  YAML serialization
    // ═══════════════════════════════════════════════════════════════

    /**
     * Writes all arena data into the given {@link ConfigurationSection}.
     * Used by {@link com.customduels.managers.ArenaManager} to persist
     * admin-set values into {@code config.yml}.
     */
    public void saveTo(final ConfigurationSection section) {
        if (isRegionDefined()) {
            section.set("world", minPoint.getWorld().getName());
            writePoint(section.createSection("pos1"), minPoint);
            writePoint(section.createSection("pos2"), maxPoint);
        }

        final ConfigurationSection spawns = section.createSection("spawns");

        final ConfigurationSection t1 = spawns.createSection(TEAM1);
        team1Spawns.forEach((slot, loc) -> writeSpawn(t1.createSection(String.valueOf(slot)), loc));

        final ConfigurationSection t2 = spawns.createSection(TEAM2);
        team2Spawns.forEach((slot, loc) -> writeSpawn(t2.createSection(String.valueOf(slot)), loc));
    }

    /**
     * Reconstructs an {@link Arena} from a {@link ConfigurationSection}.
     * Logs a warning and returns a partially-configured arena if the world
     * is not yet loaded (can happen on multi-world servers).
     *
     * @param name    the arena's key in the config
     * @param section the YAML section under {@code arenas.<name>}
     * @param log     plugin logger for warnings
     * @return a (possibly partially configured) Arena; never {@code null}
     */
    public static Arena loadFrom(final String name,
                                 final ConfigurationSection section,
                                 final Logger log) {
        final Arena arena = new Arena(name);
        final String worldName = section.getString("world");

        if (worldName == null) {
            log.warning("Arena '" + name + "' has no 'world' key — skipping region load.");
            return arena;
        }

        final World world = Bukkit.getWorld(worldName);
        if (world == null) {
            log.warning("Arena '" + name + "': world '" + worldName
                    + "' is not loaded — region and spawns skipped.");
            return arena;
        }

        // ── Region ────────────────────────────────────────────────
        final ConfigurationSection p1s = section.getConfigurationSection("pos1");
        final ConfigurationSection p2s = section.getConfigurationSection("pos2");
        if (p1s != null && p2s != null) {
            arena.setCorners(readPoint(world, p1s), readPoint(world, p2s));
        }

        // ── Spawns ────────────────────────────────────────────────
        final ConfigurationSection spawns = section.getConfigurationSection("spawns");
        if (spawns != null) {
            loadSpawnTeam(arena, world, spawns, TEAM1, log);
            loadSpawnTeam(arena, world, spawns, TEAM2, log);
        }

        // ── Spec point ────────────────────────────────────────────
        // The spec point must be read back here, or it would only ever exist
        // in memory and reset to unset after every server restart.
        final ConfigurationSection specSec = section.getConfigurationSection("spec-point");
        if (specSec != null) {
            arena.setSpecPoint(readSpawn(world, specSec));
        }

        return arena;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Private helpers
    // ═══════════════════════════════════════════════════════════════

    private static void loadSpawnTeam(final Arena arena, final World world,
                                      final ConfigurationSection spawns,
                                      final String team, final Logger log) {
        final ConfigurationSection ts = spawns.getConfigurationSection(team);
        if (ts == null) return;

        for (final String key : ts.getKeys(false)) {
            try {
                final int slot = Integer.parseInt(key);
                final ConfigurationSection ss = ts.getConfigurationSection(key);
                if (ss != null) {
                    arena.setSpawn(team, slot, readSpawn(world, ss));
                }
            } catch (final NumberFormatException e) {
                log.warning("Arena '" + arena.name + "': invalid spawn slot key '"
                        + key + "' in " + team + " — ignored.");
            }
        }
    }

    /** Writes block-coordinate point (no yaw/pitch). */
    private static void writePoint(final ConfigurationSection s, final Location loc) {
        s.set("x", loc.getBlockX());
        s.set("y", loc.getBlockY());
        s.set("z", loc.getBlockZ());
    }

    private static Location readPoint(final World world, final ConfigurationSection s) {
        return new Location(world, s.getInt("x"), s.getInt("y"), s.getInt("z"));
    }

    /** Writes full spawn (double precision + yaw/pitch). */
    private static void writeSpawn(final ConfigurationSection s, final Location loc) {
        s.set("x",     loc.getX());
        s.set("y",     loc.getY());
        s.set("z",     loc.getZ());
        s.set("yaw",   (double) loc.getYaw());
        s.set("pitch", (double) loc.getPitch());
    }

    private static Location readSpawn(final World world, final ConfigurationSection s) {
        return new Location(world,
                s.getDouble("x"),
                s.getDouble("y"),
                s.getDouble("z"),
                (float) s.getDouble("yaw",   0.0),
                (float) s.getDouble("pitch", 0.0));
    }

    private Map<Integer, Location> resolveTeamMap(final String team) {
        return switch (team.toLowerCase()) {
            case TEAM1 -> team1Spawns;
            case TEAM2 -> team2Spawns;
            default    -> null;
        };
    }

    // ═══════════════════════════════════════════════════════════════
    //  Accessors
    // ═══════════════════════════════════════════════════════════════

    public String   getName()     { return name; }
    public Location getMinPoint() { return minPoint == null ? null : minPoint.clone(); }
    public Location getMaxPoint() { return maxPoint == null ? null : maxPoint.clone(); }

    public void setSpecPoint(final Location loc) {
        this.specPoint = loc == null ? null : loc.clone();
    }

    public java.util.Optional<Location> getSpecPoint() {
        return java.util.Optional.ofNullable(specPoint == null ? null : specPoint.clone());
    }

    @Override
    public String toString() {
        return "Arena{name='" + name + "', occupied=" + occupied + ", configured=" + isFullyConfigured() + "}";
    }

    @Override
    public boolean equals(final Object o) {
        if (this == o) return true;
        if (!(o instanceof Arena other)) return false;
        return name.equals(other.name);
    }

    @Override
    public int hashCode() { return name.hashCode(); }
}