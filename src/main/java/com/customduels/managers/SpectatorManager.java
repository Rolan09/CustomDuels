package com.customduels.managers;

import com.customduels.CustomDuels;
import com.customduels.objects.Arena;
import com.customduels.objects.DuelSession;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages spectators watching active duel sessions.
 *
 * <h3>Lifecycle</h3>
 * <pre>
 * /duel spectate &lt;player&gt;
 *   → startSpectating() → GameMode.SPECTATOR → teleport to arena spec point
 *     PlayerMoveEvent: boundary check → push back to spec point
 * /duel leave (or disconnect)
 *   → stopSpectating() → restore GameMode.SURVIVAL → teleport to pre-spec location
 * </pre>
 */
public final class SpectatorManager {

    private final CustomDuels plugin;

    /** spectator UUID → their location before entering spectator mode */
    private final Map<UUID, Location>    preLocations = new ConcurrentHashMap<>();
    /** spectator UUID → the DuelSession they are watching */
    private final Map<UUID, DuelSession> watchingSessions = new ConcurrentHashMap<>();

    public SpectatorManager(final CustomDuels plugin) {
        this.plugin = plugin;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Start spectating
    // ═══════════════════════════════════════════════════════════════

    /**
     * Puts {@code spectator} into spectator mode for the given session.
     *
     * @param specPoint the arena's designated spectator viewpoint
     * @return {@code false} if the player is already spectating
     */
    public boolean startSpectating(final Player spectator,
                                   final DuelSession session,
                                   final Location specPoint) {
        if (isSpectating(spectator)) return false;

        preLocations.put(spectator.getUniqueId(), spectator.getLocation().clone());
        watchingSessions.put(spectator.getUniqueId(), session);

        session.addSpectator(spectator.getUniqueId());

        spectator.setGameMode(GameMode.SPECTATOR);
        spectator.teleport(specPoint);
        // Towny listens to PlayerTeleportEvent and disables flight when leaving
        // a town boundary. Re-enable it 5 ticks later so this runs AFTER Towny's
        // handler has already fired.
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (spectator.isOnline()
                    && spectator.getGameMode() == GameMode.SPECTATOR) {
                spectator.setAllowFlight(true);
                spectator.setFlying(true);
            }
        }, 5L);

        plugin.getLanguageManager().send(spectator, "duel.spectate.started",
                "arena", session.getArena().getName());
        return true;
    }

    /**
     * Adds a dead party member as an arena spectator.
     * Unlike {@link #startSpectating}, this uses the provided {@code preDuelLocation}
     * (the player's real home) as the return destination when the duel ends,
     * rather than their current location (which would be inside the arena).
     *
     * Called from {@code DuelCombatListener.onPlayerRespawn} for partial deaths.
     */
    public boolean startSpectatingAsDead(final Player player,
                                         final DuelSession session,
                                         final Location preDuelLocation) {
        if (isSpectating(player)) return false;

        // Store their real pre-duel home, not the arena position they respawned at
        preLocations.put(player.getUniqueId(),
                preDuelLocation != null ? preDuelLocation.clone()
                        : player.getLocation().clone());
        watchingSessions.put(player.getUniqueId(), session);
        session.addSpectator(player.getUniqueId());

        player.setGameMode(GameMode.SPECTATOR);

        // Teleport to spec-point (already at arena, but move to viewing position)
        session.getArena().getSpecPoint().ifPresent(player::teleport);

        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline() && player.getGameMode() == GameMode.SPECTATOR) {
                player.setAllowFlight(true);
                player.setFlying(true);
            }
        }, 5L);

        plugin.getLanguageManager().send(player, "party.dead-spectating");
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Stop spectating
    // ═══════════════════════════════════════════════════════════════

    /**
     * Returns {@code spectator} to their original location and restores
     * {@link GameMode#SURVIVAL}. Safe to call even if the player is not
     * currently spectating (no-op).
     */
    public void stopSpectating(final Player spectator) {
        final UUID uuid = spectator.getUniqueId();

        final DuelSession session = watchingSessions.remove(uuid);
        if (session != null) session.removeSpectator(uuid);

        spectator.setGameMode(GameMode.SURVIVAL);

        final Location pre = preLocations.remove(uuid);
        if (pre != null) spectator.teleport(pre);

        plugin.getLanguageManager().send(spectator, "duel.spectate.stopped");
    }

    // ═══════════════════════════════════════════════════════════════
    //  Boundary enforcement
    // ═══════════════════════════════════════════════════════════════

    /**
     * Called from {@link com.customduels.listeners.ArenaProtectionListener}
     * when a spectator moves outside the arena region.
     * Teleports them back to the spec point of their watched arena.
     */
    public void returnToSpecPoint(final Player spectator) {
        final DuelSession session = watchingSessions.get(spectator.getUniqueId());
        if (session == null) return;

        final Arena arena = session.getArena();
        arena.getSpecPoint().ifPresentOrElse(
                specPoint -> {
                    spectator.teleport(specPoint);
                    plugin.getLanguageManager().send(spectator, "duel.spectate.boundary-return");
                    // Re-enable flight after teleport: Towny (and similar land-management
                    // plugins) listens to PlayerTeleportEvent and disables flight when leaving
                    // a town boundary. A 5-tick delay ensures our handler runs after theirs.
                    plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                        if (spectator.isOnline()
                                && spectator.getGameMode() == org.bukkit.GameMode.SPECTATOR) {
                            spectator.setAllowFlight(true);
                            spectator.setFlying(true);
                        }
                    }, 5L);
                },
                () -> stopSpectating(spectator)
        );
    }

    // ═══════════════════════════════════════════════════════════════
    //  Disconnect handling
    // ═══════════════════════════════════════════════════════════════

    /**
     * Removes spectator data for a player who disconnected.
     * No teleportation is attempted since the player is offline.
     */
    /**
     * Called on disconnect. Resets the spectator's GameMode back to SURVIVAL
     * and teleports them home BEFORE the connection closes.
     *
     * Without this, GameMode.SPECTATOR gets saved to their player data file —
     * on their next login they'd be permanently stuck as a spectator (can't
     * take damage, pick up items, or interact with anything) until an admin
     * manually runs /gamemode survival on them. This is a far more common
     * trigger than a server shutdown: any lag spike, crash, or accidental
     * quit while spectating reproduces it.
     */
    public void handleDisconnect(final UUID uuid) {
        final DuelSession session = watchingSessions.remove(uuid);
        if (session != null) session.removeSpectator(uuid);
        final Location pre = preLocations.remove(uuid);

        final Player spectator = org.bukkit.Bukkit.getPlayer(uuid);
        if (spectator != null) {
            spectator.setGameMode(GameMode.SURVIVAL);
            if (pre != null) {
                try { spectator.teleport(pre); } catch (final Exception ignored) { /* best effort */ }
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  Queries
    // ═══════════════════════════════════════════════════════════════

    public boolean isSpectating(final Player player) {
        return watchingSessions.containsKey(player.getUniqueId());
    }

    public Optional<DuelSession> getSpectatedSession(final Player player) {
        return Optional.ofNullable(watchingSessions.get(player.getUniqueId()));
    }

    // ═══════════════════════════════════════════════════════════════
    //  Cleanup on plugin disable
    // ═══════════════════════════════════════════════════════════════

    public void cleanup() {
        new ArrayList<>(watchingSessions.keySet()).forEach(uuid -> {
            final Player p = org.bukkit.Bukkit.getPlayer(uuid);
            if (p != null) stopSpectating(p);
            else { watchingSessions.remove(uuid); preLocations.remove(uuid); }
        });
    }
}