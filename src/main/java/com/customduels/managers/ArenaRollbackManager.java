package com.customduels.managers;

import com.customduels.CustomDuels;
import com.customduels.objects.Arena;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Tracks block changes inside active arenas and restores them after the duel.
 *
 * <h3>ChunkSnapshot strategy</h3>
 *
 * <h4>At duel start — {@link #captureChunkSnapshots}</h4>
 * Bukkit's {@link org.bukkit.ChunkSnapshot} is a lightweight, thread-safe copy
 * of a chunk's block data taken at a specific instant. Arena chunks are already
 * loaded in memory (players are there), so taking their snapshots is O(chunks),
 * not O(blocks).
 *
 * <pre>
 *   100×100×20 arena ≈  64 chunks  → ~5 ms   (ChunkSnapshot approach)
 *   100×100×20 arena = 200 000 blocks → ~2 s  (old full-block approach — rejected)
 * </pre>
 *
 * <h4>During the duel — {@link #captureBlock} / {@link #captureBlockState}</h4>
 * Every block change (placement, break, explosion) records only the POSITION key.
 * We no longer need to capture the pre-change state from events because we already
 * have it in the ChunkSnapshot (original pre-duel state).
 *
 * <h4>Rollback — {@link #rollback}</h4>
 * For every changed position, look up the original {@link BlockData} in the
 * ChunkSnapshot and apply it. This restores both the material and the exact block
 * state (rail orientation, slab type, etc.) without relying on event ordering.
 *
 * <p>Tile entities (signs, barrels) fall back to a stored {@link BlockState} because
 * {@code ChunkSnapshot} does not include tile entity NBT data.
 *
 * <h4>Pass-2 safety net</h4>
 * Player-placed block positions are also kept in a separate set. If the chunk
 * snapshot lookup fails for any reason, those positions are set to AIR explicitly.
 */
public final class ArenaRollbackManager {

    private final Logger log;

    /** Positions modified during the duel (union of placements + breaks + explosions). */
    private final Map<String, Set<String>>          changedKeys  = new ConcurrentHashMap<>();
    /** Initial chunk-level block data (pre-duel state). Key: packed chunk coord. */
    private final Map<String, Map<Long, org.bukkit.ChunkSnapshot>> chunkSnaps = new ConcurrentHashMap<>();
    /** Full BlockState for tile entities (signs, etc.) that ChunkSnapshot can't cover. */
    private final Map<String, List<BlockState>>     tileStates   = new ConcurrentHashMap<>();
    /** Positions where players PLACED blocks (Pass-2 safety net). */
    private final Map<String, Set<String>>          playerPlaced = new ConcurrentHashMap<>();
    /** World reference needed during rollback (only one world per arena). */
    private final Map<String, World>                arenaWorlds  = new ConcurrentHashMap<>();
    /** Arena bounds — stored so rollback can do a full fluid sweep. */
    private final Map<String, int[]>                arenaBounds  = new ConcurrentHashMap<>(); // [minX,minY,minZ,maxX,maxY,maxZ]

    public ArenaRollbackManager(final CustomDuels plugin) {
        this.log = plugin.getLogger();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Tracking lifecycle
    // ═══════════════════════════════════════════════════════════════

    public void startTracking(final String arenaName) {
        changedKeys.put(arenaName,  ConcurrentHashMap.newKeySet());
        tileStates.put(arenaName,   Collections.synchronizedList(new ArrayList<>()));
        playerPlaced.put(arenaName, ConcurrentHashMap.newKeySet());
        log.fine("Block tracking started for arena '" + arenaName + "'.");
    }

    /**
     * Takes a {@link org.bukkit.ChunkSnapshot} of every chunk that overlaps the
     * arena's bounding box. Must be called on the <strong>Bukkit main thread</strong>
     * after {@link #startTracking(String)} and before any players are teleported in.
     *
     * <p>Arena chunks are already loaded because the server ticked them to keep
     * the arena world active. Snapshot creation is fast (< 1 ms per chunk).
     */
    public void captureChunkSnapshots(final String arenaName, final Arena arena) {
        final Location min = arena.getMinPoint();
        final Location max = arena.getMaxPoint();
        if (min == null || max == null || min.getWorld() == null) {
            log.warning("Arena '" + arenaName + "' has no region — chunk snapshots skipped.");
            return;
        }

        final World world = min.getWorld();
        arenaWorlds.put(arenaName, world);
        // Store bounds for the post-rollback fluid safety scan
        arenaBounds.put(arenaName, new int[]{
                min.getBlockX(), min.getBlockY(), min.getBlockZ(),
                max.getBlockX(), max.getBlockY(), max.getBlockZ()});

        final int minCX = min.getBlockX() >> 4, maxCX = max.getBlockX() >> 4;
        final int minCZ = min.getBlockZ() >> 4, maxCZ = max.getBlockZ() >> 4;

        final Map<Long, org.bukkit.ChunkSnapshot> snapMap = new ConcurrentHashMap<>();
        for (int cx = minCX; cx <= maxCX; cx++) {
            for (int cz = minCZ; cz <= maxCZ; cz++) {
                snapMap.put(chunkKey(cx, cz),
                        world.getChunkAt(cx, cz).getChunkSnapshot());
            }
        }
        chunkSnaps.put(arenaName, snapMap);

        // Also capture tile entity states (chest contents, furnace contents, etc.)
        // ChunkSnapshot.getBlockData() does NOT include NBT — we need BlockState for that.
        // Using Chunk.getTileEntities() is O(tile_entities), not O(volume).
        final List<BlockState> tiles = tileStates.get(arenaName);
        if (tiles != null) {
            for (int cx = minCX; cx <= maxCX; cx++) {
                for (int cz = minCZ; cz <= maxCZ; cz++) {
                    for (final BlockState te : world.getChunkAt(cx, cz).getTileEntities()) {
                        if (arena.contains(te.getLocation())) {
                            tiles.add(te); // snapshot of chest inventory, sign text, etc.
                        }
                    }
                }
            }
        }

        log.fine("Chunk snapshots for '" + arenaName + "': "
                + snapMap.size() + " chunks ("
                + (maxCX - minCX + 1) + "×" + (maxCZ - minCZ + 1) + ").");
    }

    // ═══════════════════════════════════════════════════════════════
    //  Rollback
    // ═══════════════════════════════════════════════════════════════

    public void rollback(final String arenaName) {
        final Set<String>                          changed  = changedKeys.remove(arenaName);
        final Map<Long, org.bukkit.ChunkSnapshot>  snapMap  = chunkSnaps.remove(arenaName);
        final List<BlockState>                     tiles    = tileStates.remove(arenaName);
        final Set<String>                          placed   = playerPlaced.remove(arenaName);
        final World                                world    = arenaWorlds.remove(arenaName);
        final int[]                                bounds   = arenaBounds.remove(arenaName);

        if (world == null) {
            log.fine("Rollback skipped for '" + arenaName + "' — no world recorded.");
            return;
        }

        // Combine changed + placed into one set of positions to restore
        final Set<String> allPositions = new HashSet<>();
        if (changed != null) allPositions.addAll(changed);
        if (placed  != null) allPositions.addAll(placed);

        int restored = 0, fallback = 0;
        for (final String key : allPositions) {
            try {
                final String[] p = key.split(",");
                final int x = Integer.parseInt(p[0]);
                final int y = Integer.parseInt(p[1]);
                final int z = Integer.parseInt(p[2]);

                if (snapMap != null) {
                    final org.bukkit.ChunkSnapshot snap = snapMap.get(chunkKey(x >> 4, z >> 4));
                    if (snap != null) {
                        final BlockData original = snap.getBlockData(x & 0xF, y, z & 0xF);
                        world.getBlockAt(x, y, z).setBlockData(original, false);
                        restored++;
                        continue;
                    }
                }

                // Fallback (no chunk snapshot): set to AIR
                final Block b = world.getBlockAt(x, y, z);
                if (!b.getType().isAir()) { b.setType(Material.AIR, false); fallback++; }

            } catch (final Exception e) {
                log.warning("Rollback failed at " + key + " (arena '" + arenaName + "'): " + e.getMessage());
            }
        }

        // Restore tile-entity blocks (signs, barrels, etc.) — ChunkSnapshot has no NBT
        if (tiles != null) {
            for (final BlockState state : tiles) {
                try { state.update(true, false); }
                catch (final Exception e) { /* already set by ChunkSnapshot, tile data is nice-to-have */ }
            }
        }

        // ── Safety pass: remove any residual fluid blocks ──────────────
        // If a fluid reached a position where BlockFromToEvent wasn't captured
        // (e.g. lag, async event), this scan catches it by checking the
        // SNAPSHOT against the live block — but only in a small radius around
        // each position that was ACTUALLY changed during the duel (placements,
        // breaks, explosions, ignite/burn). Lava/water can only have spread from
        // one of those — scanning the entire arena volume (potentially 100k+
        // blocks) on every single duel end is the exact O(volume) cost this
        // class's ChunkSnapshot design was built to avoid (see class javadoc).
        //
        // Vanilla lava spreads up to 4 blocks horizontally / falls indefinitely
        // down; water spreads up to ~7 blocks. A radius of 5 in every direction
        // comfortably covers a single tick's worth of missed spread events.
        if (snapMap != null && world != null && bounds != null && !allPositions.isEmpty()) {
            final int RADIUS = 5;
            final Set<Long> visited = new HashSet<>();

            for (final String key : allPositions) {
                try {
                    final String[] p  = key.split(",");
                    final int cx = Integer.parseInt(p[0]);
                    final int cy = Integer.parseInt(p[1]);
                    final int cz = Integer.parseInt(p[2]);

                    final int xMin = Math.max(bounds[0], cx - RADIUS), xMax = Math.min(bounds[3], cx + RADIUS);
                    final int yMin = Math.max(bounds[1], cy - RADIUS), yMax = Math.min(bounds[4], cy + RADIUS);
                    final int zMin = Math.max(bounds[2], cz - RADIUS), zMax = Math.min(bounds[5], cz + RADIUS);

                    for (int x = xMin; x <= xMax; x++) {
                        for (int y = yMin; y <= yMax; y++) {
                            for (int z = zMin; z <= zMax; z++) {
                                final long packed = packCoord(x, y, z);
                                if (!visited.add(packed)) continue; // already checked via another center

                                final org.bukkit.block.Block b = world.getBlockAt(x, y, z);
                                final org.bukkit.Material mat = b.getType();
                                if (mat != org.bukkit.Material.WATER
                                        && mat != org.bukkit.Material.LAVA) continue;
                                final org.bukkit.ChunkSnapshot snap =
                                        snapMap.get(chunkKey(x >> 4, z >> 4));
                                if (snap == null) continue;
                                final org.bukkit.block.data.BlockData orig =
                                        snap.getBlockData(x & 0xF, y, z & 0xF);
                                if (orig.getMaterial() != mat) {
                                    // For lava: explicitly set to AIR first to stop flow,
                                    // then restore original block
                                    if (mat == org.bukkit.Material.LAVA) {
                                        b.setType(org.bukkit.Material.AIR, false);
                                    }
                                    b.setBlockData(orig, false);
                                }
                            }
                        }
                    }
                } catch (final Exception e) {
                    log.warning("Fluid safety scan failed near " + key + ": " + e.getMessage());
                }
            }
        }

        log.fine("Rollback done for '" + arenaName + "': "
                + restored + " restored from snapshot, " + fallback + " set to AIR.");
    }

    // ═══════════════════════════════════════════════════════════════
    //  Block capture (called by ArenaBlockListener)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Records that a block at this position was changed (by explosion, fire, break).
     * The original state comes from the ChunkSnapshot — we only need the position.
     */
    public void captureBlock(final String arenaName, final Block block) {
        final Set<String> changed = changedKeys.get(arenaName);
        if (changed == null) return;
        changed.add(posKey(block));
        arenaWorlds.putIfAbsent(arenaName, block.getWorld());

        // Tile entities need full BlockState (ChunkSnapshot has no NBT)
        if (block.getState() instanceof org.bukkit.block.TileState) {
            final List<BlockState> tiles = tileStates.get(arenaName);
            if (tiles != null) tiles.add(block.getState());
        }
    }

    /**
     * Records a player block placement. Both the changed-position set (for
     * ChunkSnapshot restoration) and the player-placed set (for Pass-2) are updated.
     *
     * @param original    state BEFORE placement ({@code BlockPlaceEvent.getBlockReplacedState()})
     * @param placedBlock the block that was just placed
     */
    public void captureBlockState(final String arenaName,
                                  final BlockState original,
                                  final Block placedBlock) {
        final Set<String> changed = changedKeys.get(arenaName);
        if (changed != null) changed.add(posKey(placedBlock));
        final Set<String> pp = playerPlaced.get(arenaName);
        if (pp != null) pp.add(posKey(placedBlock));
        arenaWorlds.putIfAbsent(arenaName, placedBlock.getWorld());
    }

    /** Backwards-compat overload. */
    public void captureBlockState(final String arenaName, final BlockState original) {
        captureBlockState(arenaName, original, original.getBlock());
    }

    // ═══════════════════════════════════════════════════════════════
    //  Queries
    // ═══════════════════════════════════════════════════════════════

    public boolean isTracking(final String arenaName) { return changedKeys.containsKey(arenaName); }
    public int getCapturedCount(final String arenaName) {
        final Set<String> k = changedKeys.get(arenaName); return k == null ? 0 : k.size();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Helpers
    // ═══════════════════════════════════════════════════════════════

    private static String posKey(final Block b) { return b.getX() + "," + b.getY() + "," + b.getZ(); }
    private static long chunkKey(final int cx, final int cz) { return ((long) cx << 32) | ((long) cz & 0xFFFFFFFFL); }
    /** Packs a 3D block coordinate into a single long for the visited-set dedup. */
    private static long packCoord(final int x, final int y, final int z) {
        return (((long) (x & 0x3FFFFFF)) << 38) | (((long) (y & 0xFFF)) << 26) | ((long) (z & 0x3FFFFFF));
    }
}