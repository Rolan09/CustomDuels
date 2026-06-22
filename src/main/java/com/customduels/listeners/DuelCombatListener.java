package com.customduels.listeners;

import com.customduels.CustomDuels;
import com.customduels.managers.DuelManager;
import com.customduels.managers.InventoryCacheManager;
import com.customduels.objects.DuelSession;
import com.customduels.objects.DuelSettings;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.ItemStack;

import java.util.List;

/**
 * Handles all in-combat events.
 *
 * <h3>Ender Pearl during freeze</h3>
 * {@link #onProjectileLaunch} intercepts Ender Pearls thrown while the
 * duel phase is {@code FREEZE}, cancels them, and returns the pearl.
 */
public final class DuelCombatListener implements Listener {

    private final CustomDuels           plugin;
    private final DuelManager           duelManager;
    private final InventoryCacheManager invManager;

    public DuelCombatListener(final CustomDuels plugin) {
        this.plugin      = plugin;
        this.duelManager = plugin.getDuelManager();
        this.invManager  = plugin.getInventoryCacheManager();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Ender Pearl during freeze phase
    // ═══════════════════════════════════════════════════════════════

    /**
     * Cancels any Ender Pearl thrown while the player is in the FREEZE phase
     * and immediately returns the pearl to their inventory.
     */




    /**
     * Fire Aspect fix: after a FIRE_TICK deals damage, reset the victim's
     * NoDamageTicks to 0 so the very next sword hit registers at full vanilla damage.
     *
     * Without this: fire tick sets NoDamageTicks = 20 and lastHurt = 1.
     * A sword hit (7 dmg) within those 20 ticks would deal only 7−1 = 6 dmg
     * AND if the sword damage somehow equals lastHurt the hit is fully absorbed.
     *
     * We ONLY touch NoDamageTicks for FIRE_TICK (1 dmg/tick), never for hits,
     * so vanilla knockback physics are preserved exactly.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFireTickDamage(final org.bukkit.event.entity.EntityDamageEvent event) {
        if (event.getCause() != org.bukkit.event.entity.EntityDamageEvent.DamageCause.FIRE_TICK) return;
        if (!(event.getEntity() instanceof Player victim)) return;
        final DuelSession session = duelManager.getSession(victim);
        if (session == null || session.isEnded()
                || session.getPhase() != DuelSession.Phase.COMBAT) return;

        // Next tick: fire damage has been applied → clear invulnerability so
        // the following sword swing registers with its full vanilla damage.
        if (!plugin.getConfig().getBoolean("combat.fire-tick-nodamage-reset", true)) return;
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (victim.isOnline()) victim.setNoDamageTicks(0);
        });
    }



    /**
     * FIX: During FREEZE, cancel the arm-swing animation on the server side.
     * Without this, each swing during freeze resets the server-side
     * attackStrengthTicker, leaving it at 0% when combat starts → first hits do 0 damage.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerSwing(final org.bukkit.event.player.PlayerAnimationEvent event) {
        if (event.getAnimationType() != org.bukkit.event.player.PlayerAnimationType.ARM_SWING) return;
        final Player player = event.getPlayer();
        final DuelSession session = duelManager.getSession(player);
        if (session == null || session.isEnded()) return;
        if (session.getPhase() == DuelSession.Phase.FREEZE) {
            event.setCancelled(true); // prevents server-side cooldown reset
        }
    }

    /**
     * Blocks ALL projectiles during the freeze phase (arrows, ender pearls,
     * snowballs, tridents, etc.). Players must wait for the countdown to end.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onProjectileLaunch(final ProjectileLaunchEvent event) {
        if (!(event.getEntity().getShooter() instanceof Player shooter)) return;

        final DuelSession session = duelManager.getSession(shooter);
        if (session == null || session.getPhase() != DuelSession.Phase.FREEZE) return;

        event.setCancelled(true);
        // Paper/Purpur returns the item automatically when ProjectileLaunchEvent
        // is cancelled — do NOT call addItem() or it will dupe.
        final String msgKey = event.getEntity() instanceof EnderPearl
                ? "duel.freeze.no-ender-pearl"
                : "duel.freeze.no-shooting";
        plugin.getLanguageManager().send(shooter, msgKey);
    }

    // ═══════════════════════════════════════════════════════════════
    //  Death
    // ═══════════════════════════════════════════════════════════════

    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerDeath(final PlayerDeathEvent event) {
        final Player      dead    = event.getEntity();
        final DuelSession session = duelManager.getSession(dead);
        if (session == null || session.isEnded()) return;

        final DuelSettings cfg = session.getSettings();
        if (cfg.isKitMode() || cfg.isOwnKeepMode()) {
            event.getDrops().clear();
            event.setDroppedExp(0);
            event.setKeepLevel(true);
            // Prevent Minecraft from clearing inventory on respawn.
            // We manage inventory entirely (restore from cache in endSession,
            // tournament rewards added after) — without this flag the player
            // respawns to an empty inventory.
            event.setKeepInventory(true);
        }
        event.deathMessage(null);
        // Towny fix: snapshot all balances BEFORE kill processing.
        if (plugin.hasEconomy()) {
            final java.util.Map<java.util.UUID, Double> snap = new java.util.HashMap<>();
            session.getAllPlayers().forEach(uuid ->
                    snap.put(uuid, plugin.getEconomy().getBalance(
                            org.bukkit.Bukkit.getOfflinePlayer(uuid))));
            duelManager.storePreDeathSnapshot(session.getSessionId(), snap);
        }
        duelManager.eliminatePlayer(session, dead);

        // Partial-death Towny fix (team duels: first kill, session still running).
        // endSession() handles the final kill via its own 2L task.
        // For intermediate kills (team not yet eliminated), we schedule our own
        // 2L reversal. If endSession() already consumed the snapshot, returns null
        // and we safely skip.
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (!plugin.hasEconomy()) return;
            final java.util.Map<java.util.UUID, Double> _snap =
                    duelManager.consumePreDeathSnapshot(session.getSessionId());
            if (_snap == null) return; // endSession() already handled it
            _snap.forEach((uuid, expected) -> {
                final org.bukkit.OfflinePlayer op = org.bukkit.Bukkit.getOfflinePlayer(uuid);
                final double actual = plugin.getEconomy().getBalance(op);
                if      (actual < expected) plugin.getEconomy().depositPlayer(op, expected - actual);
                else if (actual > expected) plugin.getEconomy().withdrawPlayer(op, actual - expected);
            });
        }, 2L);
    }

    // ═══════════════════════════════════════════════════════════════
    //  Respawn — two-path lookup (active session + pending maps)
    // ═══════════════════════════════════════════════════════════════

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerRespawn(final PlayerRespawnEvent event) {
        final Player player = event.getPlayer();
        final var    uuid   = player.getUniqueId();

        // Path 1: partial death — session still alive (party duel, teammate still fighting).
        // DO NOT send home: arena boundary would pull them back immediately.
        // Instead: respawn at arena spec-point (or first spawn), then enter SPECTATOR mode.
        final DuelSession session = duelManager.getSession(player);
        if (session != null && !session.isEnded()) {
            // Pick a safe respawn point INSIDE the arena
            final Location specPt = session.getArena().getSpecPoint()
                    .orElseGet(() -> session.getArena().getSpawn(
                            session.getTeamOf(uuid), 1).orElse(null));
            if (specPt != null) event.setRespawnLocation(specPt);

            final Location preLoc  = session.getPreLocation(uuid);
            final Boolean  restore = session.getPendingRespawnRestore(uuid);

            // After 2 ticks (client sync): restore kit → enter spectator mode
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (!player.isOnline() || session.isEnded()) return;
                // Restore inventory (remove kit, give back original items)
                if (restore != null) {
                    if (restore) { invManager.clearInventory(player); invManager.restoreInventory(player); }
                    else         { invManager.clearInventory(player); }
                    player.setWalkSpeed(0.2f);
                }
                // Discard the DuelManager-level safety-net entry — already handled here
                // via the session-level map; prevents a stale duplicate lingering.
                duelManager.discardPendingRespawnData(uuid);
                // Deliver queued tournament rewards after inventory is in clean state
                plugin.getTournamentManager().deliverPendingRewardsNow(player);
                // Enter spectator mode — preLoc is stored as the true home destination
                plugin.getSpectatorManager().startSpectatingAsDead(player, session, preLoc);
            }, 2L);
            return;
        }

        // Path 2: session cleaned up before respawn (1v1 common case)
        final Location pendingLoc    = duelManager.consumePendingRespawnLocation(uuid);
        final Boolean  pendingRestore = duelManager.consumePendingRespawnRestore(uuid);
        if (pendingLoc     != null) event.setRespawnLocation(pendingLoc);
        if (pendingRestore != null) scheduleRestore(player, pendingRestore);
    }

    private void scheduleRestore(final Player player, final boolean restore) {
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline()) return;
            if (restore) { invManager.clearInventory(player); invManager.restoreInventory(player); }
            else         { invManager.clearInventory(player); }
            player.setWalkSpeed(0.2f);
            // Deliver queued tournament rewards AFTER inventory is in clean state
            plugin.getTournamentManager().deliverPendingRewardsNow(player);
        }, 2L);
    }

    // ═══════════════════════════════════════════════════════════════
    //  Command blocking
    // ═══════════════════════════════════════════════════════════════

    /**
     * Blocks all commands for duel participants and spectators, except
     * {@code /duel} and {@code /duelparty}.
     *
     * Uses an allowlist approach (rather than a blocklist) so that no
     * /spawn, /home, /tp etc. can be used to escape the arena.
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onCommand(final PlayerCommandPreprocessEvent event) {
        final Player player = event.getPlayer();

        final String message = event.getMessage().substring(1).toLowerCase();
        final String baseCmd = message.split("\\s+")[0];

        // Check if player is an active duel participant
        final DuelSession session = duelManager.getSession(player);
        final boolean inDuel = session != null && !session.isEnded()
                && (session.getPhase() == DuelSession.Phase.FREEZE
                ||  session.getPhase() == DuelSession.Phase.COMBAT
                ||  session.getPhase() == DuelSession.Phase.LOOT);  // LOOT phase also blocks commands

        // Check if player is a spectator
        final boolean spectating = plugin.getSpectatorManager() != null
                && plugin.getSpectatorManager().isSpectating(player);

        if (!inDuel && !spectating) return;

        // Allowlist: commands from config pass through freely
        final java.util.List<String> allowed =
                plugin.getConfig().getStringList("allowed-commands");
        for (final String entry : allowed) {
            if (baseCmd.equalsIgnoreCase(entry.trim())) return;
        }

        // Block everything else
        event.setCancelled(true);
        plugin.getLanguageManager().send(player, "duel.command-blocked");
    }

    // ═══════════════════════════════════════════════════════════════
    //  Item drop prevention
    // ═══════════════════════════════════════════════════════════════

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onItemDrop(final PlayerDropItemEvent event) {
        final DuelSession session = duelManager.getSession(event.getPlayer());
        if (session == null || session.isEnded()) return;
        event.setCancelled(true);
    }

    // ═══════════════════════════════════════════════════════════════
    //  Void fall protection (more reliable than PlayerMoveEvent)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Catches players who fall into the void while inside a duel.
     * {@code PlayerMoveEvent} doesn't fire reliably at terminal velocity,
     * so we also intercept the void damage event as a guaranteed fallback.
     * The event is cancelled (no death) and the player is teleported to their
     * team's spawn slot.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onVoidDamage(final EntityDamageEvent event) {
        if (event.getCause() != EntityDamageEvent.DamageCause.VOID) return;
        if (!(event.getEntity() instanceof Player player)) return;

        final DuelSession session = duelManager.getSession(player);
        if (session == null || session.isEnded()) return;
        if (session.getPhase() != DuelSession.Phase.COMBAT) return;

        event.setCancelled(true); // prevent void kill
        player.setFallDistance(0f);
        player.setHealth(Math.min(player.getHealth() + 4.0, player.getMaxHealth())); // small heal

        final String teamName = session.getTeamOf(player.getUniqueId());
        if (teamName != null) {
            session.getArena().getSpawn(teamName, 1).ifPresentOrElse(
                    spawnLoc -> plugin.getServer().getScheduler()
                            .runTaskLater(plugin, () -> player.teleport(spawnLoc), 1L),
                    () -> {
                        final org.bukkit.Location min = session.getArena().getMinPoint();
                        if (min != null) plugin.getServer().getScheduler()
                                .runTaskLater(plugin, () -> player.teleport(min), 1L);
                    });
        }
        plugin.getLanguageManager().send(player, "duel.arena.fall-protection");
    }

    // ═══════════════════════════════════════════════════════════════
    //  Mace / GeyserMC (server-side authority, no action needed)
    // ═══════════════════════════════════════════════════════════════

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDamage(final EntityDamageEvent event) {
        // Paper computes Mace wind-burst bonus authoritatively. Future hook only.
    }
}