package com.customduels.objects;

import java.util.UUID;

/**
 * Immutable record representing a pending party invitation sent from one
 * player (the inviter) to another (the invitee).
 *
 * <h3>Lifecycle</h3>
 * <ol>
 *   <li>Created by {@link com.customduels.managers.PartyManager#invite} and
 *       stored in an in-memory map keyed by invitee UUID.</li>
 *   <li>Consumed (and removed) when the invitee calls {@code accept} or
 *       {@code deny}, or when the server-side expiry task fires.</li>
 * </ol>
 *
 * <h3>Expiry</h3>
 * The invite carries an absolute expiry timestamp ({@code expiresAtMs}),
 * computed as {@code System.currentTimeMillis() + timeoutMs} at creation.
 * A Bukkit scheduler task is registered alongside every invite to call
 * {@code PartyManager.expireInvite()} at the right time; {@link #isExpired()}
 * is a secondary guard for edge-case race conditions.
 */
public record PartyInvite(

    /** UUID of the player who sent the invite (always a party leader). */
    UUID inviterUuid,

    /** UUID of the player the invite was sent to. */
    UUID inviteeUuid,

    /**
     * Absolute expiry time in milliseconds ({@link System#currentTimeMillis()}).
     * The invite is considered stale once {@code System.currentTimeMillis() > expiresAtMs}.
     */
    long expiresAtMs

) {

    // ── Compact constructor ───────────────────────────────────────
    public PartyInvite {
        if (inviterUuid == null) throw new IllegalArgumentException("inviterUuid is null");
        if (inviteeUuid == null) throw new IllegalArgumentException("inviteeUuid is null");
        if (inviterUuid.equals(inviteeUuid))
            throw new IllegalArgumentException("inviterUuid and inviteeUuid must differ");
    }

    // ── Factory ───────────────────────────────────────────────────

    /**
     * Creates a new {@code PartyInvite} that expires {@code timeoutSeconds}
     * seconds from now.
     */
    public static PartyInvite create(final UUID inviter, final UUID invitee,
                                      final int timeoutSeconds) {
        return new PartyInvite(inviter, invitee,
                System.currentTimeMillis() + timeoutSeconds * 1_000L);
    }

    // ── Helpers ───────────────────────────────────────────────────

    /** Returns {@code true} when the invite's deadline has passed. */
    public boolean isExpired() {
        return System.currentTimeMillis() > expiresAtMs;
    }

    /**
     * Returns the number of whole seconds remaining until expiry,
     * or {@code 0} if already expired.
     */
    public long remainingSeconds() {
        return Math.max(0L, (expiresAtMs - System.currentTimeMillis()) / 1_000L);
    }
}
