package com.customduels.objects;

import java.util.UUID;

/**
 * Represents a single 1v1 match inside a tournament bracket.
 * player2 == null means a BYE (player1 advances automatically).
 */
public final class TournamentMatch {

    public enum State { PENDING, IN_PROGRESS, COMPLETE }

    private final int  matchId;
    private final UUID player1;
    private final UUID player2; // null = BYE

    private UUID  winner;
    private UUID  loser;
    private State state = State.PENDING;

    public TournamentMatch(final int matchId, final UUID player1, final UUID player2) {
        this.matchId = matchId;
        this.player1 = player1;
        this.player2 = player2;
    }

    /** BYE: only one player, they advance automatically. */
    public boolean isBye() { return player2 == null; }

    public void markInProgress() {
        this.state = State.IN_PROGRESS;
    }

    public void markComplete(final UUID winner) {
        this.winner = winner;
        this.loser  = winner.equals(player1) ? player2 : player1;
        this.state  = State.COMPLETE;
    }

    /** Resets to PENDING so the match can be replayed after a draw. */
    public void resetForReplay() {
        this.winner = null;
        this.loser  = null;
        this.state  = State.PENDING;
    }

    // ── Getters ───────────────────────────────────────────────────
    public int   getMatchId() { return matchId;  }
    public UUID  getPlayer1() { return player1;  }
    public UUID  getPlayer2() { return player2;  }
    public UUID  getWinner()  { return winner;   }
    public UUID  getLoser()   { return loser;    }
    public State getState()   { return state;    }

    /** Returns true if the given player is part of this match. */
    public boolean involves(final UUID uuid) {
        return uuid.equals(player1) || uuid.equals(player2);
    }
}