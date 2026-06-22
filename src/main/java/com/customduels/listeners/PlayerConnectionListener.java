package com.customduels.listeners;

import com.customduels.CustomDuels;
import com.customduels.managers.DuelManager;
import com.customduels.managers.PartyManager;
import com.customduels.objects.DuelSession;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * Handles player disconnects and kicks that occur during an active duel or
 * while the player has a pending request / party invite.
 *
 * <h3>During an active duel</h3>
 * A disconnect is treated as an instant forfeit:
 * <ul>
 *   <li>Rating: −{@value com.customduels.storage.PlayerRepository#POINTS_LOSS} points.</li>
 *   <li>Wager: transferred to the opponents (minus commission).</li>
 *   <li>OWN_DROP mode: cached inventory contents are dropped on the arena.</li>
 * </ul>
 *
 * <h3>Outside of a duel</h3>
 * <ul>
 *   <li>Any pending GUI setup state is cancelled.</li>
 *   <li>Any outgoing duel request is cancelled.</li>
 *   <li>The player is removed from their party (if any).</li>
 * </ul>
 */
public final class PlayerConnectionListener implements Listener {

    private final CustomDuels   plugin;
    private final DuelManager   duelManager;
    private final PartyManager  partyManager;

    public PlayerConnectionListener(final CustomDuels plugin) {
        this.plugin       = plugin;
        this.duelManager  = plugin.getDuelManager();
        this.partyManager = plugin.getPartyManager();
    }

    // ── Quit event (voluntary disconnect, /stop, etc.) ────────────

    /**
     * Cleans up any stale pending-respawn data on (re)join. See the inline
     * comment on {@link DuelManager#applyPendingRespawnRestore} for details.
     */
    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerJoin(final org.bukkit.event.player.PlayerJoinEvent event) {
        // Deliver any tournament rewards queued while the player was offline
        plugin.getTournamentManager().deliverPendingRewards(event.getPlayer());

        // Safety net: APPLY any pending respawn restore left over from a previous
        // session, instead of silently discarding it.
        //
        // Normally handleQuitWhileDead() already consumes and applies this data
        // at disconnect time. This is only reached if that path was somehow
        // missed (e.g. Player.isDead() didn't reflect the death-screen state at
        // the exact moment PlayerQuitEvent fired). Without actually applying the
        // restore here, a player could permanently keep duel-kit items in their
        // inventory (dupe) instead of getting their real items back.
        duelManager.applyPendingRespawnRestore(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerQuit(final PlayerQuitEvent event) {
        handleDisconnect(event.getPlayer());
    }

    // ── Kick event (timeout, ban, whitelist kick, etc.) ───────────

    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerKick(final PlayerKickEvent event) {
        handleDisconnect(event.getPlayer());
    }

    // ═══════════════════════════════════════════════════════════════
    //  Core disconnect logic
    // ═══════════════════════════════════════════════════════════════

    private void handleDisconnect(final Player player) {
        final var uuid = player.getUniqueId();

        // ── Spectator → exit spectator mode ──────────────────────
        plugin.getSpectatorManager().handleDisconnect(uuid);

        // ── Active duel → forfeit (only if still ALIVE and fighting) ──────
        final DuelSession session = duelManager.getSession(uuid);
        if (session != null && !session.isEnded()) {
            // Guard against a narrow race: eliminatePlayer() defers the actual
            // endSession()/endSessionDraw() call by 1 tick (needed so a true
            // same-tick mutual kill can be detected before the match is finalized
            // — see eliminatePlayer()). This leaves a 1-tick window where the
            // OPPONENT has already been eliminated but session.isEnded() is
            // still false. If the WINNER disconnects in that exact window, they
            // would otherwise be wrongly treated as a forfeiting loser here —
            // their items get rolled back as a "loss", and the wager payout loop
            // finds an empty winners list (the real loser's team) and pays out
            // to no one, destroying both stakes. If the opposing team is already
            // fully eliminated, this player already WON — let the pending
            // deferred finalization in eliminatePlayer() run normally instead.
            final boolean opponentAlreadyWiped =
                    "team1".equals(session.getTeamOf(uuid))
                            ? session.getAliveTeam2().isEmpty()
                            : session.getAliveTeam1().isEmpty();
            if (session.isAlive(uuid) && !opponentAlreadyWiped) {
                duelManager.forfeitSession(session, uuid);
            } else if (session.isAlive(uuid)) {
                // Already won, not yet finalized — do nothing here. The deferred
                // task scheduled by eliminatePlayer() will call endSession() within
                // the next tick; its winner loop already null-checks Bukkit.getPlayer()
                // for offline winners and uses OfflinePlayer-safe Vault calls for payout.
            } else {
                // Already eliminated in a party duel — match continues without them.
                // Restore their inventory NOW instead of waiting for PlayerRespawnEvent,
                // which may never fire reliably if they disconnect before clicking Respawn.
                if (player.isDead()) duelManager.handleQuitWhileDead(player);
            }
        } else if (player.isDead()) {
            // No active session (1v1 already ended, or fully cleaned up) but the
            // player is still on the death screen — apply any queued restore now.
            duelManager.handleQuitWhileDead(player);
        }

        // ── Pending GUI state → cancel ────────────────────────────
        duelManager.clearGuiState(uuid);

        // ── Party membership → leave ──────────────────────────────
        partyManager.handleDisconnect(uuid);
    }
}