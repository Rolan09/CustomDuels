package com.customduels.objects;

import java.util.UUID;

/**
 * Immutable result produced by
 * {@link com.customduels.storage.PlayerRepository#processMatch} after a duel ends.
 *
 * <p>Carries the before/after rating for both participants, the actual points
 * gained and lost, and an anti-abuse flag that the DuelManager (Step 6) uses to
 * pick the right chat message ({@code "no points – opponent was at 0"} vs the
 * normal result message).
 *
 * <p>Using a Java 21 {@code record} keeps the class concise and guarantees
 * immutability without boilerplate.
 */
public record MatchResult(

    // ── Winner ────────────────────────────────────────────────────
    UUID winnerUuid,
    int  winnerOldRating,
    int  winnerNewRating,
    /** Points actually awarded (0 when anti-abuse protection fires). */
    int  winnerPointsGained,

    // ── Loser ─────────────────────────────────────────────────────
    UUID loserUuid,
    int  loserOldRating,
    int  loserNewRating,
    /** Points actually deducted (may be < 3 if loser was near 0). */
    int  loserPointsLost,

    // ── Meta ──────────────────────────────────────────────────────
    /** {@code true} when the winner gained 0 points due to anti-abuse logic. */
    boolean abuseProtectionTriggered

) {

    // ── Compact constructor (validation) ──────────────────────────

    public MatchResult {
        if (winnerUuid == null) throw new IllegalArgumentException("winnerUuid is null");
        if (loserUuid  == null) throw new IllegalArgumentException("loserUuid is null");
    }

    // ── Convenience queries ───────────────────────────────────────

    /** {@code true} if the winner's rating actually increased this match. */
    public boolean didWinnerGainPoints() {
        return winnerPointsGained > 0;
    }

    /** {@code true} if the loser's rating actually decreased this match. */
    public boolean didLoserLosePoints() {
        return loserPointsLost > 0;
    }

    /** The winner's net rating delta (always {@code >= 0}). */
    public int winnerDelta() {
        return winnerNewRating - winnerOldRating;
    }

    /** The loser's net rating delta (always {@code <= 0}). */
    public int loserDelta() {
        return loserNewRating - loserOldRating;
    }
}
