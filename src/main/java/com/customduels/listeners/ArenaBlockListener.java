package com.customduels.listeners;

import com.customduels.CustomDuels;
import com.customduels.managers.ArenaManager;
import com.customduels.managers.ArenaRollbackManager;
import com.customduels.objects.Arena;
import org.bukkit.block.Block;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityExplodeEvent;

import java.util.List;
import java.util.Set;

/**
 * Tracks block changes inside ACTIVE arenas for rollback, protects IDLE arenas
 * from modification, and handles post-duel entity cleanup.
 *
 * <h3>Event priority design</h3>
 * Using a single {@link EventPriority#HIGH} handler for idle-arena protection
 * avoids interference between multiple handlers competing for the same event:
 * <ul>
 *   <li>{@code LOWEST}: capture block state BEFORE it changes (for rollback).</li>
 *   <li>{@code HIGH}: protect idle arenas (cancel if not occupied + not admin).</li>
 *   <li>{@code MONITOR}: secondary tracking for events we can't capture at LOWEST.</li>
 * </ul>
 *
 * <h3>Rollback ordering</h3>
 * Rollback is triggered by {@link ArenaManager#releaseArena(Arena)} which is called
 * from {@code DuelManager.finalizeCleanup()}. The rollback runs synchronously BEFORE
 * the arena's occupied flag is cleared, so new duels can't start on a mid-restoration arena.
 */
public final class ArenaBlockListener implements Listener {

    private final CustomDuels         plugin;
    private final ArenaManager        arenaManager;
    private final ArenaRollbackManager rollback;
    private final com.customduels.managers.DuelManager duelManager;

    public ArenaBlockListener(final CustomDuels plugin) {
        this.plugin       = plugin;
        this.arenaManager = plugin.getArenaManager();
        this.rollback     = arenaManager.getRollbackManager();
        this.duelManager  = plugin.getDuelManager();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Silverfish prevention
    // ═══════════════════════════════════════════════════════════════

    @EventHandler(priority = EventPriority.HIGH)
    public void onCreatureSpawn(final CreatureSpawnEvent event) {
        if (event.getEntityType() != EntityType.SILVERFISH) return;
        if (arenaManager.getActiveArenaContaining(event.getLocation()).isPresent()) {
            event.setCancelled(true);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  Block PLACE — capture BEFORE placement (LOWEST), protect idle arenas (HIGH)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Captures the block state that will be REPLACED by this placement.
     * Running at LOWEST ensures we get the original state before any plugin modifies it.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockPlaceCapture(final BlockPlaceEvent event) {
        final Arena arena = activeArenaAt(event.getBlock());

        if (arena != null) {
            // Block is inside an active arena — capture it for rollback as usual.
            rollback.captureBlockState(arena.getName(),
                    event.getBlockReplacedState(), event.getBlock());
            return;
        }

        // Block is OUTSIDE any active arena.
        // If the placer is in a duel, cancel the placement entirely.
        // Without this, players can place blocks beyond the arena boundary,
        // collect them after the duel (their inventory is restored by snapshot),
        // and effectively dupe the placed items.
        final Player placer = event.getPlayer();
        final com.customduels.objects.DuelSession session = duelManager.getSession(placer);
        if (session != null && !session.isEnded()) {
            event.setCancelled(true);
            // Silently cancel — no need to spam the player since this is an edge-case.
            // Only show a message if they're clearly trying to build outside (moved far
            // enough away from the arena that it looks intentional).
            final com.customduels.objects.Arena playerArena = session.getArena();
            final org.bukkit.Location min = playerArena.getMinPoint();
            final org.bukkit.Location max = playerArena.getMaxPoint();
            if (min != null && max != null) {
                final org.bukkit.Location block = event.getBlock().getLocation();
                final double distX = Math.max(min.getX() - block.getX(), block.getX() - max.getX());
                final double distZ = Math.max(min.getZ() - block.getZ(), block.getZ() - max.getZ());
                if (Math.max(distX, distZ) > 3) {
                    // More than 3 blocks outside — tell the player
                    plugin.getLanguageManager().send(placer, "duel.no-outside-placement");
                }
            }
        }
    }

    /** Prevents non-admins from placing blocks on idle (unoccupied) arenas. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockPlaceProtect(final BlockPlaceEvent event) {
        if (event.getPlayer().hasPermission("customduels.admin")) return;
        if (isInsideIdleArena(event.getBlock())) {
            event.setCancelled(true);
            plugin.getLanguageManager().send(event.getPlayer(), "duel.arena.protected");
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  Block BREAK — capture BEFORE break (LOWEST), protect idle arenas (HIGH)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Captures the block state BEFORE it is broken.
     * At LOWEST priority, the block still exists in the world and its state is readable.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockBreakCapture(final BlockBreakEvent event) {
        final Arena arena = activeArenaAt(event.getBlock());
        if (arena != null) {
            rollback.captureBlock(arena.getName(), event.getBlock());
        }
    }

    /** Prevents non-admins from breaking blocks on idle arenas. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockBreakProtect(final BlockBreakEvent event) {
        if (event.getPlayer().hasPermission("customduels.admin")) return;
        if (isInsideIdleArena(event.getBlock())) {
            event.setCancelled(true);
            plugin.getLanguageManager().send(event.getPlayer(), "duel.arena.protected");
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  Explosions — capture entire blast list at LOWEST
    // ═══════════════════════════════════════════════════════════════

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onEntityExplode(final EntityExplodeEvent event) {
        captureBlockList(event.blockList());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockExplode(final BlockExplodeEvent event) {
        captureBlockList(event.blockList());
    }

    /**
     * Protects idle arenas from external explosions (TNT, creepers, etc.
     * not caused by a duel kit).
     * Runs at HIGH so we remove blocks BEFORE Bukkit processes the actual destruction.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplodeProtectIdle(final EntityExplodeEvent event) {
        event.blockList().removeIf(b -> {
            final Arena arena = arenaManager.getIdleArenaAt(b.getLocation());
            return arena != null; // remove from blast list → block not destroyed
        });
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplodeProtectIdle(final BlockExplodeEvent event) {
        event.blockList().removeIf(b -> {
            final Arena arena = arenaManager.getIdleArenaAt(b.getLocation());
            return arena != null;
        });
    }

    private void captureBlockList(final List<Block> blocks) {
        for (final Block block : blocks) {
            final Arena arena = activeArenaAt(block);
            if (arena != null) rollback.captureBlock(arena.getName(), block);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  Misc block changes
    // ═══════════════════════════════════════════════════════════════

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockIgnite(final BlockIgniteEvent event) {
        final Arena arena = activeArenaAt(event.getBlock());
        if (arena != null) rollback.captureBlock(arena.getName(), event.getBlock());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockBurn(final BlockBurnEvent event) {
        final Arena arena = activeArenaAt(event.getBlock());
        if (arena != null) rollback.captureBlock(arena.getName(), event.getBlock());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockSpread(final BlockSpreadEvent event) {
        final Arena arena = activeArenaAt(event.getBlock());
        if (arena != null) rollback.captureBlock(arena.getName(), event.getBlock());
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onEntityChangeBlock(final org.bukkit.event.entity.EntityChangeBlockEvent event) {
        final Arena arena = activeArenaAt(event.getBlock());
        if (arena != null) rollback.captureBlock(arena.getName(), event.getBlock());
    }

    // ═══════════════════════════════════════════════════════════════
    //  Post-duel entity cleanup (called by DuelManager.finalizeCleanup)
    // ═══════════════════════════════════════════════════════════════

    private static final Set<EntityType> CLEANUP_TYPES = Set.of(
            EntityType.TNT_MINECART, EntityType.MINECART,
            EntityType.ARROW, EntityType.SPECTRAL_ARROW,
            EntityType.END_CRYSTAL, EntityType.WIND_CHARGE,
            EntityType.ITEM, EntityType.EXPERIENCE_ORB
    );

    public void cleanupArenaEntities(final Arena arena) {
        final org.bukkit.Location min = arena.getMinPoint();
        if (min == null || min.getWorld() == null) return;
        min.getWorld().getEntities().stream()
                .filter(e -> CLEANUP_TYPES.contains(e.getType()))
                .filter(e -> arena.contains(e.getLocation()))
                .forEach(org.bukkit.entity.Entity::remove);
    }

    // ─── Helpers ──────────────────────────────────────────────────

    /** Returns the active (occupied) arena containing this block, or null. */
    private Arena activeArenaAt(final Block block) {
        return arenaManager.getActiveArenaContaining(block.getLocation()).orElse(null);
    }

    /** Returns true if the block is inside any arena that is currently IDLE (not occupied). */
    private boolean isInsideIdleArena(final Block block) {
        return arenaManager.getAllArenas().stream()
                .anyMatch(a -> !a.isOccupied() && a.contains(block.getLocation()));
    }

    /**
     * Captures blocks that water or lava flows INTO during an active duel.
     *
     * Without this, the rollback only restores the SOURCE block (placed by the player
     * via BlockPlaceEvent) but leaves all downstream FLOWING blocks untouched — resulting
     * in "ghost" water streams after the duel ends even though the source was removed.
     *
     * At rollback time the ChunkSnapshot provides the original state (usually AIR),
     * so all recorded positions are restored correctly.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockFromTo(final org.bukkit.event.block.BlockFromToEvent event) {
        // event.getToBlock() is the block the fluid is flowing INTO (still AIR at LOWEST)
        final Arena arena = activeArenaAt(event.getToBlock());
        if (arena == null) return;
        rollback.captureBlock(arena.getName(), event.getToBlock());
    }

    /**
     * Captures obsidian/cobblestone/basalt formed when lava and water meet.
     * Without this, blocks created this way (e.g. Crystal kit players bucketing
     * water onto lava, or vice versa) are never tracked — they stay on the arena
     * permanently after the duel ends instead of being rolled back to the
     * original block (usually AIR).
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockForm(final BlockFormEvent event) {
        final Arena arena = activeArenaAt(event.getBlock());
        if (arena == null) return;
        rollback.captureBlock(arena.getName(), event.getBlock());
    }

    /**
     * Prevents players NOT in a duel from dropping items near/above active arenas.
     * Scenario: player stands on top of the arena and throws items down to one participant,
     * giving an unfair advantage.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onItemDrop(final org.bukkit.event.player.PlayerDropItemEvent event) {
        final org.bukkit.entity.Player dropper = event.getPlayer();
        // Participants may drop items freely (part of normal gameplay)
        if (duelManager.getSession(dropper) != null) return;

        final org.bukkit.Location loc = dropper.getLocation();
        final boolean nearArena = arenaManager.getActiveArenas().stream().anyMatch(arena -> {
            final org.bukkit.Location min = arena.getMinPoint();
            final org.bukkit.Location max = arena.getMaxPoint();
            if (min == null || max == null || !min.getWorld().equals(loc.getWorld())) return false;
            // XZ: within 5 blocks of the arena boundary
            // Y: anywhere up to 25 blocks above the arena top (covers "standing on roof")
            return loc.getX() >= min.getX() - 5 && loc.getX() <= max.getX() + 5
                    && loc.getZ() >= min.getZ() - 5 && loc.getZ() <= max.getZ() + 5
                    && loc.getY() <= max.getY() + 25;
        });

        if (nearArena) {
            event.setCancelled(true);
            plugin.getLanguageManager().send(dropper, "duel.arena.no-drop-nearby");
        }
    }

    /**
     * Prevents duel participants from picking up items that originated outside
     * the arena (e.g., thrown in by a bystander).
     * Items that were already inside the arena when the duel started (or were
     * dropped by a participant) are allowed.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onItemPickup(final org.bukkit.event.entity.EntityPickupItemEvent event) {
        if (!(event.getEntity() instanceof org.bukkit.entity.Player player)) return;
        final com.customduels.objects.DuelSession session = duelManager.getSession(player);
        if (session == null || session.isEnded()) return;

        final org.bukkit.Location itemLoc = event.getItem().getLocation();
        final com.customduels.objects.Arena arena = session.getArena();

        // Allow items that are inside the arena — they were legitimately dropped
        // by a participant or were part of the kit/scenario
        if (arena.contains(itemLoc)) return;

        // Item is outside the arena boundary → cancel pickup
        event.setCancelled(true);
    }


    /**
     * Prevent pistons inside arenas from pushing/pulling blocks during duels.
     * Without this, blocks can be moved through walls and outside arena bounds.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(final BlockPistonExtendEvent event) {
        final org.bukkit.block.Block piston = event.getBlock();
        for (final com.customduels.objects.Arena arena : arenaManager.getActiveArenas()) {
            if (arena.contains(piston.getLocation())) {
                event.setCancelled(true);
                return;
            }
            // Also check if any pushed block would leave the arena
            for (final org.bukkit.block.Block b : event.getBlocks()) {
                if (!arena.contains(b.getLocation())) {
                    event.setCancelled(true);
                    return;
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(final BlockPistonRetractEvent event) {
        final org.bukkit.block.Block piston = event.getBlock();
        for (final com.customduels.objects.Arena arena : arenaManager.getActiveArenas()) {
            if (arena.contains(piston.getLocation())) {
                event.setCancelled(true);
                return;
            }
        }
    }

}