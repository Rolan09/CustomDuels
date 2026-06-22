package com.customduels.listeners;

import com.customduels.CustomDuels;
import com.customduels.managers.ArenaManager;
import com.customduels.managers.DuelManager;
import com.customduels.objects.Arena;
import com.customduels.objects.DuelSession;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.util.Optional;

/**
 * Enforces arena boundaries and freeze-phase movement restrictions.
 *
 * <h3>Freeze phase</h3>
 * During the countdown, any change in X, Y, or Z coordinates is cancelled —
 * the player is reset to their exact {@code from} position (yaw/pitch preserved).
 * This prevents jumping sideways toward the centre before the fight begins.
 *
 * <h3>Boundary protection</h3>
 * In COMBAT phase, leaving the arena boundary resets position.
 * Non-participants (spectators) cannot enter an occupied arena.
 */
public final class ArenaProtectionListener implements Listener {

    private final CustomDuels      plugin;
    /**
     * Prevents rapid re-triggering of fall protection. If the spawn point
     * block is also broken, this cooldown stops the player from being
     * teleported back in a loop every tick (jitter).
     */
    private final java.util.Map<java.util.UUID, Long> fallProtectionCooldown =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long FALL_CD_MS = 3_000; // 3-second cooldown per player
    private final DuelManager      duelManager;
    private final ArenaManager     arenaManager;
    private final com.customduels.managers.SpectatorManager spectatorManager;

    public ArenaProtectionListener(final CustomDuels plugin) {
        this.plugin            = plugin;
        this.duelManager       = plugin.getDuelManager();
        this.arenaManager      = plugin.getArenaManager();
        this.spectatorManager  = plugin.getSpectatorManager();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Movement
    // ═══════════════════════════════════════════════════════════════

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(final PlayerMoveEvent event) {
        final Location from = event.getFrom();
        final Location to   = event.getTo();

        if (to == null) return;

        final Player      player  = event.getPlayer();
        final DuelSession session = duelManager.getSession(player);

        if (session != null && !session.isEnded()) {
            final DuelSession.Phase phase = session.getPhase();

            // ── FREEZE: block ALL positional movement ─────────────
            // Players can rotate their head but cannot move X/Y/Z.
            // Without this check they can jump sideways toward the centre
            // before the fight starts.
            if (phase == DuelSession.Phase.FREEZE) {
                // FIX: onMove catches PlayerTeleportEvent (it extends PlayerMoveEvent).
                // Plugin-initiated teleports (forfeit/cleanup) must NOT be blocked here,
                // otherwise the winner stays frozen on the arena and the duel hangs.
                if (event instanceof PlayerTeleportEvent tp
                        && tp.getCause() == PlayerTeleportEvent.TeleportCause.PLUGIN) {
                    return; // allow plugin teleport out of arena
                }
                if (hasMovedPosition(from, to)) {
                    // Keep head rotation, reset body position
                    final Location reset = from.clone();
                    reset.setYaw(to.getYaw());
                    reset.setPitch(to.getPitch());
                    event.setTo(reset);
                }
                return;
            }

            // ── COMBAT: enforce arena boundary + void protection ────
            if (phase == DuelSession.Phase.COMBAT) {
                // Allow plugin-initiated teleports (partial-death → spec-point, end of duel, etc.)
                if (event instanceof PlayerTeleportEvent tp
                        && tp.getCause() == PlayerTeleportEvent.TeleportCause.PLUGIN) {
                    return;
                }
                final Arena arena = session.getArena();
                final Location minPoint = arena.getMinPoint();

                // Void/fall protection: if player drops more than 5 blocks below
                // the arena's minimum Y (e.g. floor was blown up by Crystal/TNT kit),
                // teleport them back to their team's spawn slot.
                if (to != null && minPoint != null && to.getY() < minPoint.getY() - 5) {
                    final String teamName = session.getTeamOf(player.getUniqueId());
                    if (teamName != null) {
                        arena.getSpawn(teamName, 1).ifPresentOrElse(
                                spawnLoc -> player.teleport(spawnLoc),
                                () -> player.teleport(minPoint));
                    }
                    plugin.getLanguageManager().send(player, "duel.arena.fall-protection");
                    return;
                }

                // Boundary check — ALL session members including spectators stay inside
                if (!arena.contains(to)) {
                    final Location minPt = arena.getMinPoint();
                    if (minPt != null && to.getY() < minPt.getY()) {
                        // Player fell through a hole in the arena floor.
                        // DO NOT call event.setCancelled(true) — that resets position to 'from'
                        // (edge of hole), player falls again next tick → jitter loop.
                        //
                        // Per-player cooldown so that even if the spawn block itself
                        // is broken, we don't re-teleport every tick.
                        final long now = System.currentTimeMillis();
                        final Long last = fallProtectionCooldown.get(player.getUniqueId());
                        if (last != null && now - last < FALL_CD_MS) {
                            return; // cooldown active — let player fall freely for a moment
                        }
                        fallProtectionCooldown.put(player.getUniqueId(), now);

                        final String teamName = session.getTeamOf(player.getUniqueId());
                        if (teamName != null) {
                            arena.getSpawn(teamName, 1).ifPresent(spawnLoc -> {
                                plugin.getServer().getScheduler().runTask(plugin, () -> {
                                    // Place a solid block under the spawn point before
                                    // teleporting so the player doesn't fall through again.
                                    // The arena rollback system will restore the original block
                                    // state at duel end regardless of what we place here.
                                    final org.bukkit.block.Block floor =
                                            spawnLoc.getBlock().getRelative(0, -1, 0);
                                    if (!floor.getType().isSolid()) {
                                        floor.setType(org.bukkit.Material.STONE);
                                    }
                                    player.teleport(spawnLoc);
                                    player.setFallDistance(0f);
                                    player.setVelocity(new org.bukkit.util.Vector(0, 0, 0));
                                });
                            });
                        }
                        plugin.getLanguageManager().send(player, "duel.arena.fall-protection");
                    } else {
                        // Horizontal boundary — cancel movement normally
                        event.setCancelled(true);
                        plugin.getLanguageManager().send(player, "duel.arena.boundary-violation");
                    }
                }
            }
            return; // Participant handled — skip spectator check
        }

        // ── Spectator (watching a duel): enforce arena boundary ────
        // Do NOT call event.setCancelled(true) for spectators!
        // Cancelling PlayerMoveEvent in GameMode.SPECTATOR causes camera jitter
        // because the spectator's flight packets don't match the reset position.
        // Instead, just teleport them back to the spec point when they drift out.
        if (spectatorManager != null && spectatorManager.isSpectating(player)) {
            if (hasMovedPosition(from, to)) {
                final Optional<com.customduels.objects.DuelSession> sess =
                        spectatorManager.getSpectatedSession(player);
                if (sess.isPresent() && !sess.get().getArena().contains(to)) {
                    // Teleport only — no setCancelled to avoid jitter
                    spectatorManager.returnToSpecPoint(player);
                }
            }
            return;
        }

        // ── Non-participant: cannot enter an active arena ─────────
        if (hasMovedPosition(from, to)) {
            final Optional<Arena> activeArena = arenaManager.getActiveArenaContaining(to);
            if (activeArena.isPresent()) {
                event.setCancelled(true);
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  Teleportation
    // ═══════════════════════════════════════════════════════════════

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTeleport(final PlayerTeleportEvent event) {
        final Player      player  = event.getPlayer();
        final DuelSession session = duelManager.getSession(player);
        if (session == null || session.isEnded()) return;

        final DuelSession.Phase phase = session.getPhase();
        if (phase != DuelSession.Phase.FREEZE && phase != DuelSession.Phase.COMBAT) return;

        // Allow plugin-initiated teleports (arena spawn / pre-duel return)
        if (event.getCause() != PlayerTeleportEvent.TeleportCause.PLUGIN
                && !session.getArena().contains(event.getTo())) {
            event.setCancelled(true);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  Helpers
    // ═══════════════════════════════════════════════════════════════

    /**
     * Returns {@code true} when the player's block position (X, Y, or Z)
     * changed between {@code from} and {@code to}.
     * Pure head-rotation events return {@code false} and are cheap to ignore.
     */
    private static boolean hasMovedPosition(final Location from, final Location to) {
        return Math.abs(from.getX() - to.getX()) > 1e-4
                || Math.abs(from.getY() - to.getY()) > 1e-4
                || Math.abs(from.getZ() - to.getZ()) > 1e-4;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Mob protection  (config: arena.mob-protection)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Prevents mobs from SPAWNING inside active duel arenas.
     * This is the primary protection — stops natural spawns, mob spawners,
     * and summoned mobs from appearing during a fight.
     */
    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onMobSpawn(final org.bukkit.event.entity.CreatureSpawnEvent event) {
        if (!mobProtectionEnabled()) return;
        final java.util.Collection<com.customduels.objects.Arena> active = arenaManager.getActiveArenas();
        if (active.isEmpty()) return;

        final org.bukkit.Location loc = event.getEntity().getLocation();
        if (active.stream().anyMatch(a -> a.contains(loc))) {
            event.setCancelled(true);
        }
    }

    /**
     * Prevents mobs from WALKING INTO active duel arenas.
     * Only runs the boundary check when the entity is actually changing blocks
     * and when there is at least one active duel — minimises per-tick overhead.
     */
    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onMobMove(final io.papermc.paper.event.entity.EntityMoveEvent event) {
        if (!mobProtectionEnabled()) return;
        if (!(event.getEntity() instanceof org.bukkit.entity.Mob)) return;

        final java.util.Collection<com.customduels.objects.Arena> active = arenaManager.getActiveArenas();
        if (active.isEmpty()) return;

        final org.bukkit.Location from = event.getFrom();
        final org.bukkit.Location to   = event.getTo();
        if (!hasMovedPosition(from, to)) return; // same block → skip

        for (final com.customduels.objects.Arena arena : active) {
            // Only block mobs that are moving FROM outside INTO the arena
            if (arena.contains(to) && !arena.contains(from)) {
                event.setCancelled(true);
                return;
            }
        }
    }

    /**
     * Prevents mobs outside the arena from TARGETING players inside it.
     * Without this, a mob on the roof/edge would still path-find toward
     * a player even if it can't physically enter.
     */
    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onMobTarget(final org.bukkit.event.entity.EntityTargetLivingEntityEvent event) {
        if (!mobProtectionEnabled()) return;
        if (!(event.getTarget() instanceof org.bukkit.entity.Player player)) return;
        if (duelManager.getSession(player) == null) return; // target not in duel

        final java.util.Collection<com.customduels.objects.Arena> active = arenaManager.getActiveArenas();
        if (active.isEmpty()) return;

        final org.bukkit.Location targetLoc = player.getLocation();
        final org.bukkit.Location mobLoc    = event.getEntity().getLocation();

        // If the player is in an arena but the mob is OUTSIDE that arena → cancel targeting
        for (final com.customduels.objects.Arena arena : active) {
            if (arena.contains(targetLoc) && !arena.contains(mobLoc)) {
                event.setTarget(null);
                event.setCancelled(true);
                return;
            }
        }
    }

    private boolean mobProtectionEnabled() {
        return plugin.getConfig().getBoolean("arena.mob-protection", true);
    }

    // ═══════════════════════════════════════════════════════════════
    //  GSit / passenger protection
    // ═══════════════════════════════════════════════════════════════

    /**
     * Prevents players from mounting/riding other entities during a duel.
     * Specifically blocks the GSit "sit on head" mechanic, which uses Bukkit's
     * passenger API (right-click on player → rider becomes passenger of target).
     *
     * Fires for both player-on-player and player-on-armorstand mounts.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityMount(final org.bukkit.event.entity.EntityMountEvent event) {
        // Cancel if the RIDER is in a duel
        if (event.getEntity() instanceof Player rider) {
            final DuelSession s = duelManager.getSession(rider);
            if (s != null && !s.isEnded()) { event.setCancelled(true); return; }
        }
        // Cancel if the MOUNT TARGET is a player in a duel (sitting on someone's head)
        if (event.getMount() instanceof Player target) {
            final DuelSession s = duelManager.getSession(target);
            if (s != null && !s.isEnded()) { event.setCancelled(true); }
        }
    }

}