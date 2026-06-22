package com.customduels.objects;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Single-elimination bracket with proper BYE distribution.
 *
 * <p>The bracket size is rounded UP to the nearest power of 2.
 * BYEs are given ONLY in round 1 to top seeds (random shuffle = random seeding),
 * so all subsequent rounds always have even player counts — no cascading BYEs.
 *
 * <p>Example — 5 players, bracket size = 8:
 * <pre>
 *   Round 1: P1(BYE) P2(BYE) P3(BYE) | P4 vs P5
 *   Round 2: P1 vs winner(P4/P5) | P2 vs P3
 *   Final:   winner(R2a) vs winner(R2b)
 * </pre>
 * Every player fights at most once per round; no one reaches the final
 * without having played a real match (except in the degenerate 2-player case).
 */
public final class TournamentBracket {

    private final List<UUID>                   originalSeeding;
    private final List<List<TournamentMatch>>  rounds       = new ArrayList<>();
    private       int                          currentRound = 0;
    private       int                          matchCounter = 0;

    public TournamentBracket(final List<UUID> participants) {
        final List<UUID> seeded = new ArrayList<>(participants);
        Collections.shuffle(seeded);
        this.originalSeeding = Collections.unmodifiableList(new ArrayList<>(seeded));
        buildFirstRound(seeded);
    }

    // ── Round building ─────────────────────────────────────────────

    /**
     * Builds round 1 with BYEs padded to the nearest power of 2.
     * BYE players are placed first so they are visible at the top of the bracket;
     * the real matches follow.
     */
    private void buildFirstRound(final List<UUID> players) {
        // Next power of 2 >= players.size()
        int bracketSize = 1;
        while (bracketSize < players.size()) bracketSize <<= 1;

        final int byeCount      = bracketSize - players.size(); // slots filled with BYE
        final int fightingCount = players.size() - byeCount;    // players in real matches

        final List<TournamentMatch> round = new ArrayList<>();

        // Top-seeded players advance via BYE (all randomised, so BYE is random)
        for (int i = 0; i < byeCount; i++) {
            final TournamentMatch bye =
                    new TournamentMatch(++matchCounter, players.get(i), null);
            bye.markComplete(players.get(i));
            round.add(bye);
        }

        // Remaining players fight each other in pairs
        for (int i = byeCount; i < players.size(); i += 2) {
            round.add(new TournamentMatch(++matchCounter,
                    players.get(i), players.get(i + 1)));
        }

        rounds.add(round);
    }

    /**
     * Builds a subsequent round from a list of winners.
     * By design these lists are always even (from power-of-2 padding),
     * so no BYEs should occur here.  A safety BYE is added if somehow odd.
     */
    private void buildRound(final List<UUID> players) {
        final List<TournamentMatch> round = new ArrayList<>();
        for (int i = 0; i + 1 < players.size(); i += 2) {
            round.add(new TournamentMatch(++matchCounter,
                    players.get(i), players.get(i + 1)));
        }
        // Safety BYE for unexpected odd count (should not happen after proper round 1)
        if (players.size() % 2 != 0) {
            final UUID last = players.get(players.size() - 1);
            final TournamentMatch bye = new TournamentMatch(++matchCounter, last, null);
            bye.markComplete(last);
            round.add(bye);
        }
        rounds.add(round);
    }

    /**
     * Collects winners from the current round and builds the next.
     * Call only after {@link #isCurrentRoundComplete()}.
     */
    public void advanceRound() {
        final List<UUID> winners = rounds.get(currentRound).stream()
                .map(TournamentMatch::getWinner)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        if (winners.size() > 1) {
            currentRound++;
            buildRound(winners);
        }
    }

    // ── Match access ───────────────────────────────────────────────

    /** Next PENDING non-BYE match in the current round, or null if round is done. */
    public TournamentMatch getNextPendingMatch() {
        for (final TournamentMatch m : rounds.get(currentRound)) {
            if (m.getState() == TournamentMatch.State.PENDING && !m.isBye()) return m;
        }
        return null;
    }

    /** IN_PROGRESS match involving the given player, or null. */
    public TournamentMatch findActiveMatchFor(final UUID uuid) {
        for (final TournamentMatch m : rounds.get(currentRound)) {
            if (m.getState() == TournamentMatch.State.IN_PROGRESS && m.involves(uuid)) return m;
        }
        return null;
    }

    // ── State queries ──────────────────────────────────────────────

    public boolean isCurrentRoundComplete() {
        return rounds.get(currentRound).stream()
                .allMatch(m -> m.getState() == TournamentMatch.State.COMPLETE);
    }

    public boolean isTournamentComplete() {
        if (!isCurrentRoundComplete()) return false;
        // Tournament is done when exactly 1 player is left standing across all matches.
        // Counting non-bye matches == 1 is WRONG (would trigger after round 1 with 1 real match + BYE).
        final long winnerCount = rounds.get(currentRound).stream()
                .map(TournamentMatch::getWinner)
                .filter(java.util.Objects::nonNull)
                .count();
        return winnerCount == 1;
    }

    public UUID getChampion() {
        if (!isTournamentComplete()) return null;
        return rounds.get(currentRound).stream()
                .map(TournamentMatch::getWinner)
                .filter(java.util.Objects::nonNull)
                .findFirst().orElse(null);
    }

    // ── Getters ────────────────────────────────────────────────────

    public List<UUID>                  getOriginalSeeding()      { return originalSeeding;                      }
    public List<List<TournamentMatch>> getAllRounds()             { return Collections.unmodifiableList(rounds); }
    public List<TournamentMatch>       getCurrentRoundMatches()  { return rounds.get(currentRound);             }
    public int                         getCurrentRoundIndex()    { return currentRound;                         }
    public int                         getTotalParticipants()    { return originalSeeding.size();               }
}