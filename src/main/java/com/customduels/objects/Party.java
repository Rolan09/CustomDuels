package com.customduels.objects;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Represents an active duel party — a named group of players with one leader.
 *
 * <h3>Leadership</h3>
 * The leader is always a member of the party. When the leader leaves or
 * disconnects, leadership is automatically transferred to the member who
 * has been in the party the longest (first in insertion order). If no
 * other members remain, the party is considered disbanded (empty).
 *
 * <h3>Ordering</h3>
 * Members are stored in a {@link LinkedHashSet} to preserve insertion order.
 * This order is used in Step 6 to assign spawn slots (slot 1 = first member
 * added, slot 2 = second, …), ensuring deterministic and fair spawn placement.
 *
 * <h3>Thread safety</h3>
 * All operations are performed on the Bukkit main thread via
 * {@link com.customduels.managers.PartyManager}. No explicit synchronisation
 * is applied here.
 */
public final class Party {

    // ── Identity ──────────────────────────────────────────────────
    private final UUID partyId;

    // ── Membership ────────────────────────────────────────────────
    /**
     * Ordered set of all member UUIDs.
     * Insertion order = time they joined. Leader is the first element only
     * if they were the original founder; leadership can transfer without
     * changing order.
     */
    private final LinkedHashSet<UUID> members = new LinkedHashSet<>();

    /** Current leader UUID; always present in {@link #members}. */
    private UUID leaderUuid;

    // ── Constructor ───────────────────────────────────────────────

    /**
     * Creates a new single-member party with {@code leaderUuid} as both
     * the first member and the leader.
     */
    public Party(final UUID leaderUuid) {
        this.partyId    = UUID.randomUUID();
        this.leaderUuid = leaderUuid;
        this.members.add(leaderUuid);
    }

    // ═══════════════════════════════════════════════════════════════
    //  Member management
    // ═══════════════════════════════════════════════════════════════

    /**
     * Adds a new member to the party.
     *
     * @return {@code true} if the member was added (was not already present)
     */
    public boolean addMember(final UUID uuid) {
        return members.add(uuid);
    }

    /**
     * Removes a member from the party and, if that member was the leader,
     * transfers leadership to the longest-standing remaining member.
     *
     * @param uuid the UUID of the member to remove
     * @return {@link Optional#of(UUID)} with the new leader's UUID when
     *         leadership was transferred; {@link Optional#empty()} when the
     *         removed player was not the leader, or when the party is now
     *         empty (no transfer needed).
     */
    public Optional<UUID> removeMember(final UUID uuid) {
        final boolean wasLeader = uuid.equals(leaderUuid);
        members.remove(uuid);

        if (wasLeader && !members.isEmpty()) {
            // Transfer to the member with the earliest join time
            final Iterator<UUID> it = members.iterator();
            leaderUuid = it.next();
            return Optional.of(leaderUuid);
        }
        return Optional.empty();
    }

    /**
     * Transfers leadership to a different member.
     * The new leader must already be in the party.
     *
     * @param newLeader UUID of the member to promote
     * @return {@code true} if the transfer succeeded
     */
    public boolean transferLeadership(final UUID newLeader) {
        if (!members.contains(newLeader)) return false;
        leaderUuid = newLeader;
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Queries
    // ═══════════════════════════════════════════════════════════════

    public boolean isLeader(final UUID uuid)  { return uuid.equals(leaderUuid); }
    public boolean isMember(final UUID uuid)  { return members.contains(uuid);  }
    public int     size()                      { return members.size();           }
    public boolean isEmpty()                   { return members.isEmpty();        }

    /** Unmodifiable, insertion-ordered view of all member UUIDs. */
    public Set<UUID> getMembers() {
        return Collections.unmodifiableSet(members);
    }

    /**
     * Returns an immutable, ordered list of member UUIDs.
     * Index 0 = first member added (typically the leader), index N-1 = last.
     * Used by {@link com.customduels.objects.DuelSession} to assign spawn slots.
     */
    public List<UUID> getMemberList() {
        return List.copyOf(members);
    }

    // ── Accessors ─────────────────────────────────────────────────

    public UUID getPartyId()    { return partyId;    }
    public UUID getLeaderUuid() { return leaderUuid; }

    @Override
    public String toString() {
        return "Party{id=" + partyId.toString().substring(0, 8)
                + ", leader=" + leaderUuid + ", size=" + members.size() + "}";
    }

    @Override
    public boolean equals(final Object o) {
        if (this == o) return true;
        if (!(o instanceof final Party other)) return false;
        return partyId.equals(other.partyId);
    }

    @Override
    public int hashCode() { return partyId.hashCode(); }
}
