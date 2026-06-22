package com.customduels.managers;

import com.customduels.CustomDuels;
import com.customduels.objects.Party;
import com.customduels.objects.PartyInvite;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Manages all duel-party state: membership, leadership, and invite lifecycle.
 *
 * <h3>Data model</h3>
 * <pre>
 * playerToParty      UUID → Party   (lookup which party a player belongs to)
 * invitesByInvitee   UUID → Invite  (pending incoming invite for that player)
 * inviterToInvitee   UUID → UUID    (which player the inviter invited — for revocation)
 * expiryTasks        UUID → Task    (scheduler task that fires when invite times out)
 * </pre>
 *
 * <h3>Thread safety</h3>
 * All public methods must be called on the Bukkit <strong>main thread</strong>.
 * The scheduler callbacks are also run on the main thread (Bukkit guarantees this
 * for {@code runTaskLater}).
 *
 * <h3>Integration with DuelManager (Step 6)</h3>
 * {@link #resolveMatchupType(Player, Player)} determines whether a challenge
 * between two players is 1v1 or Party vs Party, and surfaces any blocking
 * conditions (inviter not the leader, party size mismatch) as typed results.
 */
public final class PartyManager {

    // ═══════════════════════════════════════════════════════════════
    //  Nested result types
    // ═══════════════════════════════════════════════════════════════

    /** Result of a {@link #invite(Player, Player)} call. */
    public enum InviteResult {
        SUCCESS,
        CANNOT_INVITE_SELF,
        NOT_LEADER,           // Inviter is in a party but not the leader
        TARGET_IN_PARTY,      // Target is already in a party
        TARGET_HAS_INVITE,    // Target already has a pending invite
        PARTY_FULL,           // Inviter's party is at max capacity
        TARGET_OFFLINE
    }

    /** Result of an {@link #acceptInvite(Player)} call. */
    public enum KickResult { SUCCESS, NOT_LEADER, NOT_IN_PARTY, CANNOT_KICK_SELF }

    public enum AcceptResult {
        SUCCESS,
        NO_INVITE,
        ALREADY_IN_PARTY,
        PARTY_FULL           // Race: party filled while invite was pending
    }

    /**
     * Result of a {@link #denyOrRevoke(Player)} call.
     * The caller reads the accompanying UUID to determine who to notify.
     */
    public record DenyResult(DenyStatus status, UUID otherPartyUuid) {
        public enum DenyStatus {
            /** The sender denied an incoming invite; otherPartyUuid = inviter. */
            DENIED,
            /** The sender (as leader) revoked an outgoing invite; otherPartyUuid = invitee. */
            REVOKED,
            /** No relevant invite was found. */
            NO_INVITE
        }
        public boolean isSuccess() { return status != DenyStatus.NO_INVITE; }
    }

    /**
     * How two players will fight based on their party membership.
     * Returned by {@link #resolveMatchupType(Player, Player)}.
     */
    public enum MatchupType {
        /** Neither player is in a party, or at most one is. Normal 1v1. */
        ONE_VS_ONE,
        /** Both players are leaders of equal-sized parties. Party vs Party. */
        PARTY_VS_PARTY,
        /** The sender is in a party but is not the leader. */
        SENDER_NOT_LEADER,
        /** The target is in a party but is not the leader. */
        TARGET_NOT_LEADER,
        /** Both are leaders but their parties have different sizes. */
        SIZE_MISMATCH
    }

    // ═══════════════════════════════════════════════════════════════
    //  Fields
    // ═══════════════════════════════════════════════════════════════

    private final CustomDuels plugin;
    private final Logger       log;
    private       int          maxPartySize;
    private       int          inviteTimeoutSeconds;

    // Core state maps
    private final Map<UUID, Party>       playerToParty     = new HashMap<>();
    private final Map<UUID, PartyInvite> invitesByInvitee  = new HashMap<>();
    private final Map<UUID, UUID>        inviterToInvitee  = new HashMap<>();
    private final Map<UUID, BukkitTask>  expiryTasks       = new HashMap<>();

    // ── Constructor ───────────────────────────────────────────────

    public PartyManager(final CustomDuels plugin) {
        this.plugin = plugin;
        this.log    = plugin.getLogger();
        reload();
    }

    public void reload() {
        maxPartySize         = plugin.getConfig().getInt("duel.max-party-size",    5);
        inviteTimeoutSeconds = plugin.getConfig().getInt("duel.request-timeout",  60);
    }

    // ═══════════════════════════════════════════════════════════════
    //  INVITE  (/duelparty <player>)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Sends a party invitation from {@code inviter} to {@code invitee}.
     *
     * <p>If the inviter is not yet in a party, a new single-member party is
     * created for them automatically (they become the leader).
     *
     * @return a typed {@link InviteResult} indicating success or the reason for failure
     */
    public InviteResult invite(final Player inviter, final Player invitee) {
        if (inviter.equals(invitee))       return InviteResult.CANNOT_INVITE_SELF;
        if (!invitee.isOnline())           return InviteResult.TARGET_OFFLINE;

        // ── Resolve / create the inviter's party ──────────────────
        Party party = playerToParty.get(inviter.getUniqueId());
        if (party == null) {
            party = new Party(inviter.getUniqueId());
            playerToParty.put(inviter.getUniqueId(), party);
            lang().send(inviter, "party.created");
        }

        // Only the leader may invite
        if (!party.isLeader(inviter.getUniqueId())) return InviteResult.NOT_LEADER;
        // Party must not be full
        if (party.size() >= maxPartySize)           return InviteResult.PARTY_FULL;
        // Target must be party-free
        if (playerToParty.containsKey(invitee.getUniqueId())) return InviteResult.TARGET_IN_PARTY;
        // Only one pending invite per invitee at a time
        if (invitesByInvitee.containsKey(invitee.getUniqueId())) return InviteResult.TARGET_HAS_INVITE;

        // ── Create invite ─────────────────────────────────────────
        final PartyInvite invite = PartyInvite.create(
                inviter.getUniqueId(), invitee.getUniqueId(), inviteTimeoutSeconds);

        invitesByInvitee.put(invitee.getUniqueId(), invite);
        inviterToInvitee.put(inviter.getUniqueId(), invitee.getUniqueId());
        scheduleExpiry(invitee.getUniqueId());

        return InviteResult.SUCCESS;
    }

    // ═══════════════════════════════════════════════════════════════
    //  ACCEPT  (/duelparty accept)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Accepts the pending invite for {@code invitee}, adding them to the party.
     *
     * @return typed result; on {@link AcceptResult#SUCCESS} the player is now
     *         a member of the party and both parties have been notified
     */
    public AcceptResult acceptInvite(final Player invitee) {
        final UUID inviteeUuid = invitee.getUniqueId();
        final PartyInvite invite = invitesByInvitee.get(inviteeUuid);

        if (invite == null || invite.isExpired()) {
            removeInvite(inviteeUuid);
            return AcceptResult.NO_INVITE;
        }
        if (playerToParty.containsKey(inviteeUuid)) {
            removeInvite(inviteeUuid);
            return AcceptResult.ALREADY_IN_PARTY;
        }

        final Party party = playerToParty.get(invite.inviterUuid());
        if (party == null) {
            // Inviter left their party while invite was pending
            removeInvite(inviteeUuid);
            return AcceptResult.NO_INVITE;
        }
        if (party.size() >= maxPartySize) {
            removeInvite(inviteeUuid);
            return AcceptResult.PARTY_FULL;
        }

        // ── Add to party ──────────────────────────────────────────
        party.addMember(inviteeUuid);
        playerToParty.put(inviteeUuid, party);
        removeInvite(inviteeUuid);

        // Broadcast to existing members
        broadcastToParty(party,
                lang().getPrefixed("party.player-joined", "player", invitee.getName()),
                inviteeUuid); // exclude the joining player — they get a different message

        return AcceptResult.SUCCESS;
    }

    // ═══════════════════════════════════════════════════════════════
    //  DENY / REVOKE  (/duelparty deny)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Handles the {@code /duelparty deny} command which serves two purposes:
     * <ul>
     *   <li><strong>Deny</strong>: if the sender has an incoming invite, reject it.</li>
     *   <li><strong>Revoke</strong>: if the sender (as leader) sent an invite, cancel it.</li>
     * </ul>
     *
     * @return a {@link DenyResult} carrying the status and the UUID of the other party
     *         involved (inviter or invitee) for notification purposes
     */
    public DenyResult denyOrRevoke(final Player sender) {
        final UUID senderUuid = sender.getUniqueId();

        // ── Case 1: sender has an incoming invite → deny ──────────
        final PartyInvite incoming = invitesByInvitee.get(senderUuid);
        if (incoming != null) {
            removeInvite(senderUuid);
            return new DenyResult(DenyResult.DenyStatus.DENIED, incoming.inviterUuid());
        }

        // ── Case 2: sender sent an invite → revoke ────────────────
        final UUID invitedUuid = inviterToInvitee.get(senderUuid);
        if (invitedUuid != null) {
            removeInvite(invitedUuid);
            return new DenyResult(DenyResult.DenyStatus.REVOKED, invitedUuid);
        }

        return new DenyResult(DenyResult.DenyStatus.NO_INVITE, null);
    }

    // ═══════════════════════════════════════════════════════════════
    //  LEAVE  (/duelparty leave)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Removes a player from their party. If the player was the leader and
     * other members remain, leadership transfers to the next member.
     * If the player was the only member, the party is silently discarded.
     *
     * @return {@code true} if the player was in a party and was removed
     */
    public boolean leaveParty(final Player player) {
        return leavePartyByUuid(player.getUniqueId(),
                player.getName());
    }

    // ═══════════════════════════════════════════════════════════════
    //  DISBAND  (leader-only)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Disbands the entire party, removing all members and cancelling any
     * pending invites the party leader may have sent.
     *
     * <p>Callers are responsible for verifying that {@code disbander} is the
     * party leader before calling this method.
     *
     * @param disbander the player requesting the disband
     * @return {@code true} if the party was found and disbanded
     */
    public boolean disbandParty(final Player disbander) {
        final Party party = playerToParty.get(disbander.getUniqueId());
        if (party == null || !party.isLeader(disbander.getUniqueId())) return false;

        disbandInternal(party,
                lang().getPrefixed("party.disbanded"));
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Duel type resolution (used by DuelCommand, Step 7)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Determines how a duel challenge from {@code sender} to {@code target}
     * should be classified.
     *
     * <ul>
     *   <li>If neither player is in a party → {@link MatchupType#ONE_VS_ONE}</li>
     *   <li>If the sender is in a party but not the leader → {@link MatchupType#SENDER_NOT_LEADER}</li>
     *   <li>If the target is in a party but not the leader → {@link MatchupType#TARGET_NOT_LEADER}</li>
     *   <li>If both are leaders of equal-sized parties → {@link MatchupType#PARTY_VS_PARTY}</li>
     *   <li>If both are leaders of different-sized parties → {@link MatchupType#SIZE_MISMATCH}</li>
     * </ul>
     */
    public MatchupType resolveMatchupType(final Player sender, final Player target) {
        final Party senderParty = playerToParty.get(sender.getUniqueId());
        final Party targetParty = playerToParty.get(target.getUniqueId());

        // At least one player is not in a party → 1v1
        if (senderParty == null && targetParty == null) return MatchupType.ONE_VS_ONE;

        // Sender is in a party but not the leader
        if (senderParty != null && !senderParty.isLeader(sender.getUniqueId())) {
            return MatchupType.SENDER_NOT_LEADER;
        }

        // Target is in a party but not the leader
        if (targetParty != null && !targetParty.isLeader(target.getUniqueId())) {
            return MatchupType.TARGET_NOT_LEADER;
        }

        // Both leaders with parties
        if (senderParty != null && targetParty != null) {
            if (senderParty.size() != targetParty.size()) return MatchupType.SIZE_MISMATCH;
            return MatchupType.PARTY_VS_PARTY;
        }

        // One has a party, the other does not → treat as 1v1
        return MatchupType.ONE_VS_ONE;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Disconnect handling (called by PlayerConnectionListener, Step 6)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Cleans up all party state for a player who has disconnected.
     * They are removed from their party, any outgoing invites are revoked,
     * and any incoming invite is cancelled.
     */
    /**
     * Kicks a member from the party. Only the leader can do this.
     * The kicked player receives a notification before removal.
     */
    public KickResult kickMember(final Player leader, final UUID targetUuid) {
        if (leader.getUniqueId().equals(targetUuid)) return KickResult.CANNOT_KICK_SELF;

        final Party party = playerToParty.get(leader.getUniqueId());
        if (party == null || !party.isLeader(leader.getUniqueId())) return KickResult.NOT_LEADER;

        final Party targetParty = playerToParty.get(targetUuid);
        if (targetParty == null || targetParty != party) return KickResult.NOT_IN_PARTY;

        // Notify the kicked player BEFORE removing them from the map
        final Player target = Bukkit.getPlayer(targetUuid);
        final String targetName = target != null ? target.getName()
                : Optional.ofNullable(Bukkit.getOfflinePlayer(targetUuid).getName())
                .orElse(targetUuid.toString().substring(0, 8));
        if (target != null) lang().send(target, "party.kicked", "leader", leader.getName());

        leavePartyByUuid(targetUuid, targetName);
        return KickResult.SUCCESS;
    }

    public void handleDisconnect(final UUID uuid) {
        // Determine display name for broadcast
        final String name = Optional.ofNullable(Bukkit.getOfflinePlayer(uuid).getName())
                .orElse(uuid.toString().substring(0, 8));

        leavePartyByUuid(uuid, name);

        // Cancel outgoing invite (as leader/inviter)
        final UUID invitedUuid = inviterToInvitee.get(uuid);
        if (invitedUuid != null) {
            removeInvite(invitedUuid);
            // Notify the invitee that the invite is cancelled
            final Player invitee = Bukkit.getPlayer(invitedUuid);
            if (invitee != null) {
                lang().send(invitee, "party.invite-cancelled", "player", name);
            }
        }

        // Cancel incoming invite (as invitee)
        removeInvite(uuid);
    }

    // ═══════════════════════════════════════════════════════════════
    //  Queries
    // ═══════════════════════════════════════════════════════════════

    public Optional<Party>      getParty(final Player player)   { return getParty(player.getUniqueId()); }
    public Optional<Party>      getParty(final UUID uuid)       { return Optional.ofNullable(playerToParty.get(uuid)); }
    public boolean              isInParty(final Player player)  { return playerToParty.containsKey(player.getUniqueId()); }
    public boolean              isLeader(final Player player)   { return isLeader(player.getUniqueId()); }
    public boolean              isLeader(final UUID uuid)       {
        final Party p = playerToParty.get(uuid);
        return p != null && p.isLeader(uuid);
    }
    public Optional<PartyInvite> getPendingInvite(final UUID uuid) {
        return Optional.ofNullable(invitesByInvitee.get(uuid));
    }
    public boolean hasPendingInvite(final UUID uuid) { return invitesByInvitee.containsKey(uuid); }
    public boolean hasOutgoingInvite(final UUID uuid) { return inviterToInvitee.containsKey(uuid); }
    public int     getMaxPartySize() { return maxPartySize; }

    // ═══════════════════════════════════════════════════════════════
    //  Lifecycle
    // ═══════════════════════════════════════════════════════════════

    /**
     * Cancels all scheduled expiry tasks and clears all state.
     * Called by {@link CustomDuels#onDisable()}.
     */
    public void cleanup() {
        expiryTasks.values().forEach(BukkitTask::cancel);
        expiryTasks.clear();
        invitesByInvitee.clear();
        inviterToInvitee.clear();
        playerToParty.clear();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Private implementation
    // ═══════════════════════════════════════════════════════════════

    /**
     * Core leave logic shared by {@link #leaveParty(Player)} and
     * {@link #handleDisconnect(UUID)}.
     */
    private boolean leavePartyByUuid(final UUID uuid, final String displayName) {
        final Party party = playerToParty.remove(uuid);
        if (party == null) return false;

        // Cancel any invite this player sent (as leader)
        final UUID invitedUuid = inviterToInvitee.get(uuid);
        if (invitedUuid != null) {
            removeInvite(invitedUuid);
            final Player invitee = Bukkit.getPlayer(invitedUuid);
            if (invitee != null) {
                lang().send(invitee, "party.invite-cancelled", "player", displayName);
            }
        }
        // Cancel any invite this player received
        removeInvite(uuid);

        final Optional<UUID> newLeader = party.removeMember(uuid);

        if (party.isEmpty()) return true; // Party was solo — just discard

        // Notify remaining members
        broadcastToParty(party,
                lang().getPrefixed("party.player-left", "player", displayName));

        // Notify the newly promoted leader
        newLeader.ifPresent(newLeaderUuid -> {
            final Player newLeaderPlayer = Bukkit.getPlayer(newLeaderUuid);
            if (newLeaderPlayer != null) {
                lang().send(newLeaderPlayer, "party.you-are-now-leader");
            }
        });

        return true;
    }

    /**
     * Disbands a party: removes every member, cancels outgoing invites,
     * and broadcasts {@code message} to all members before clearing.
     */
    private void disbandInternal(final Party party, final Component message) {
        // Broadcast BEFORE removing from maps so we can still find online players
        broadcastToParty(party, message);

        for (final UUID memberUuid : party.getMembers()) {
            playerToParty.remove(memberUuid);

            // Cancel outgoing invites (in case non-leader had none, but leader might)
            final UUID invitedUuid = inviterToInvitee.remove(memberUuid);
            if (invitedUuid != null) {
                invitesByInvitee.remove(invitedUuid);
                cancelExpiryTask(invitedUuid);
            }
            // Cancel incoming invites
            removeInvite(memberUuid);
        }
    }

    // ── Invite housekeeping ───────────────────────────────────────

    /** Removes an invite record, its reverse mapping, and the associated expiry task. */
    private void removeInvite(final UUID inviteeUuid) {
        final PartyInvite invite = invitesByInvitee.remove(inviteeUuid);
        if (invite != null) {
            inviterToInvitee.remove(invite.inviterUuid());
        }
        cancelExpiryTask(inviteeUuid);
    }

    private void cancelExpiryTask(final UUID inviteeUuid) {
        final BukkitTask task = expiryTasks.remove(inviteeUuid);
        if (task != null) task.cancel();
    }

    /**
     * Schedules a Bukkit task to expire the invite for {@code inviteeUuid}
     * after {@link #inviteTimeoutSeconds} seconds.
     * Cancels any previously scheduled task for the same invitee first.
     */
    private void scheduleExpiry(final UUID inviteeUuid) {
        cancelExpiryTask(inviteeUuid);

        final long ticks = inviteTimeoutSeconds * 20L;
        final BukkitTask task = plugin.getServer().getScheduler()
                .runTaskLater(plugin, () -> expireInvite(inviteeUuid), ticks);
        expiryTasks.put(inviteeUuid, task);
    }

    /** Called by the scheduled task when an invite reaches its deadline. */
    private void expireInvite(final UUID inviteeUuid) {
        final PartyInvite invite = invitesByInvitee.get(inviteeUuid);
        if (invite == null) return; // Already accepted/denied — nothing to do

        removeInvite(inviteeUuid);

        // Notify invitee
        final Player invitee = Bukkit.getPlayer(inviteeUuid);
        if (invitee != null) {
            lang().send(invitee, "party.invite-expired",
                    "sender", resolveOfflineName(invite.inviterUuid()));
        }

        // Notify inviter
        final Player inviter = Bukkit.getPlayer(invite.inviterUuid());
        if (inviter != null) {
            lang().send(inviter, "party.invite-expired-sent",
                    "player", resolveOfflineName(inviteeUuid));
        }
    }

    // ── Broadcast helpers ─────────────────────────────────────────

    /** Sends a component to all online party members. */
    private static void broadcastToParty(final Party party, final Component message) {
        broadcastToParty(party, message, null);
    }

    /** Sends a component to all online party members, optionally excluding one UUID. */
    private static void broadcastToParty(final Party party, final Component message,
                                         final UUID exclude) {
        for (final UUID memberUuid : party.getMembers()) {
            if (memberUuid.equals(exclude)) continue;
            final Player p = Bukkit.getPlayer(memberUuid);
            if (p != null) p.sendMessage(message);
        }
    }

    // ── Misc helpers ──────────────────────────────────────────────

    private LanguageManager lang() {
        return plugin.getLanguageManager();
    }

    /** Best-effort name resolution for offline players (uses Bukkit's cache). */
    private static String resolveOfflineName(final UUID uuid) {
        final String cached = Bukkit.getOfflinePlayer(uuid).getName();
        return cached != null ? cached : uuid.toString().substring(0, 8);
    }
}
