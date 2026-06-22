package com.customduels.managers;

import com.customduels.CustomDuels;
import com.customduels.objects.DuelSession;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * Manages spectator betting on active duels.
 *
 * <h3>Flow</h3>
 * <ol>
 *   <li>DuelManager.startSession() → {@link #openPool(DuelSession)}</li>
 *   <li>Spectators use /duel bets to list matches + odds</li>
 *   <li>Spectators use /duel bet &lt;player&gt; &lt;amount&gt; to place a bet</li>
 *   <li>DuelManager.endSession() → {@link #resolveBets(DuelSession, UUID winnerUuid)}</li>
 *   <li>Draw / forfeit → {@link #refundBets(DuelSession)}</li>
 * </ol>
 *
 * <h3>Anti-abuse</h3>
 * <ul>
 *   <li>Participants cannot bet on their own duel</li>
 *   <li>Players in the same party as a participant cannot bet</li>
 *   <li>Only one active bet per player</li>
 *   <li>Maximum bet is configurable in config.yml (betting.max-bet)</li>
 * </ul>
 */
public final class BettingManager {

    // ── Result codes ──────────────────────────────────────────────
    public enum BetResult {
        SUCCESS,
        NO_ECONOMY,
        NO_DUEL,            // target is not in an active duel
        IS_PARTICIPANT,     // bettor is in a duel themselves
        ALREADY_BETTING,    // bettor already has an active bet
        SAME_PARTY,         // bettor shares a party with a participant (anti-smurf)
        INSUFFICIENT_FUNDS,
        EXCEEDS_LIMIT,
        BETTING_CLOSED      // pool not yet open or duel already ended
    }

    // ── Data ──────────────────────────────────────────────────────

    private record Bet(UUID sessionId, UUID targetUuid, String targetName,
                       double amount, double odds) {}

    /** Active duel pools: sessionId → odds snapshot */
    public record Pool(UUID sessionId,
                       List<UUID> team1, String rep1Name, int rating1, double odds1,
                       List<UUID> team2, String rep2Name, int rating2, double odds2) {}

    private final Map<UUID, Pool> pools    = new ConcurrentHashMap<>();  // sessionId
    private final Map<UUID, Bet>  bets     = new ConcurrentHashMap<>();  // bettorUUID

    private final CustomDuels plugin;

    public BettingManager(final CustomDuels plugin) {
        this.plugin = plugin;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Pool lifecycle
    // ═══════════════════════════════════════════════════════════════

    /** Called by DuelManager when a session starts. Fetches ratings async and opens pool. */
    public void openPool(final DuelSession session) {
        final UUID rep1 = session.getTeam1().get(0);
        final UUID rep2 = session.getTeam2().get(0);
        final String name1 = playerName(rep1);
        final String name2 = playerName(rep2);

        final var f1 = plugin.getRatingManager().getPlayerDataAsync(rep1, name1);
        final var f2 = plugin.getRatingManager().getPlayerDataAsync(rep2, name2);

        CompletableFuture.allOf(f1, f2).thenRunAsync(() -> {
            // If the duel ended before ratings finished loading (a very short
            // match), skip creating a stale pool that would linger in /duel bets.
            if (session.isEnded()) return;
            try {
                final int r1 = f1.get().getRating();
                final int r2 = f2.get().getRating();
                final double[] odds = calculateOdds(r1, r2);
                pools.put(session.getSessionId(),
                        new Pool(session.getSessionId(),
                                session.getTeam1(), name1, r1, odds[0],
                                session.getTeam2(), name2, r2, odds[1]));
            } catch (Exception ignored) {}
        }, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    /** Called when duel ends with a winner. Pays winners, removes losers' stakes. */
    public void resolveBets(final DuelSession session, final UUID winnerUuid) {
        pools.remove(session.getSessionId());
        final List<UUID> winnerTeam = session.getWinners();

        new ArrayList<>(bets.entrySet()).stream()
                .filter(e -> e.getValue().sessionId().equals(session.getSessionId()))
                .forEach(e -> {
                    final UUID bettorUuid = e.getKey();
                    final Bet  bet        = e.getValue();
                    bets.remove(bettorUuid);

                    if (winnerTeam.contains(bet.targetUuid())) {
                        // Bettor wins — depositPlayer(OfflinePlayer) works even when offline
                        final double payout = Math.round(bet.amount() * bet.odds() * 100.0) / 100.0;
                        if (plugin.hasEconomy()) {
                            plugin.getEconomy().depositPlayer(
                                    Bukkit.getOfflinePlayer(bettorUuid), payout);
                        }
                        // Notify only if online
                        final Player bettor = Bukkit.getPlayer(bettorUuid);
                        if (bettor != null) {
                            plugin.getLanguageManager().send(bettor, "betting.won",
                                    "amount", fmt(payout), "player", bet.targetName(),
                                    "odds", fmt(bet.odds()));
                        }
                    } else {
                        // Bettor loses — stake already deducted, just notify if online
                        final Player bettor = Bukkit.getPlayer(bettorUuid);
                        if (bettor != null) {
                            plugin.getLanguageManager().send(bettor, "betting.lost",
                                    "amount", fmt(bet.amount()), "player", bet.targetName());
                        }
                    }
                });
    }

    /** Called on draw or forfeit — refunds all bets for this session. */
    public void refundBets(final DuelSession session) {
        pools.remove(session.getSessionId());

        new ArrayList<>(bets.entrySet()).stream()
                .filter(e -> e.getValue().sessionId().equals(session.getSessionId()))
                .forEach(e -> {
                    final UUID   bettorUuid = e.getKey();
                    final Bet    bet        = e.getValue();
                    bets.remove(bettorUuid);

                    if (plugin.hasEconomy()) {
                        plugin.getEconomy().depositPlayer(
                                Bukkit.getOfflinePlayer(bettorUuid), bet.amount());
                    }
                    final Player bettor = Bukkit.getPlayer(bettorUuid);
                    if (bettor != null)
                        plugin.getLanguageManager().send(bettor, "betting.refunded",
                                "amount", fmt(bet.amount()));
                });
    }

    // ═══════════════════════════════════════════════════════════════
    //  Place bet
    // ═══════════════════════════════════════════════════════════════

    public BetResult placeBet(final Player bettor, final String targetName, final double amount) {
        if (!plugin.getConfig().getBoolean("betting.spectator-bets", true)) {
            return BetResult.BETTING_CLOSED; // spectator betting disabled in config
        }
        if (!plugin.hasEconomy()) return BetResult.NO_ECONOMY;

        final double maxBet = plugin.getConfig().getDouble("betting.max-bet", 10_000.0);
        if (amount > maxBet) return BetResult.EXCEEDS_LIMIT;

        // Bettor not in a duel
        if (plugin.getDuelManager().getSession(bettor) != null) return BetResult.IS_PARTICIPANT;

        // Not already betting
        if (bets.containsKey(bettor.getUniqueId())) return BetResult.ALREADY_BETTING;

        // Find target's session
        final Player targetPlayer = Bukkit.getPlayerExact(targetName);
        if (targetPlayer == null) return BetResult.NO_DUEL;
        final DuelSession session = plugin.getDuelManager().getSession(targetPlayer);
        if (session == null || session.isEnded()) return BetResult.NO_DUEL;
        // Block betting on tournament matches
        if (plugin.getTournamentManager().isInActiveTournamentMatch(targetPlayer.getUniqueId())) {
            return BetResult.BETTING_CLOSED;
        }

        // Pool must be open
        final Pool pool = pools.get(session.getSessionId());
        if (pool == null) return BetResult.BETTING_CLOSED;

        // Anti-smurf: bettor not in same party as any participant
        if (plugin.getPartyManager().isInParty(bettor)) {
            final boolean sameParty = session.getAllPlayers().stream().anyMatch(pid ->
                    plugin.getPartyManager().getParty(bettor)
                            .map(p -> p.getMembers().contains(pid)).orElse(false));
            if (sameParty) return BetResult.SAME_PARTY;
        }

        // Funds
        if (!plugin.getEconomy().has(bettor, amount)) return BetResult.INSUFFICIENT_FUNDS;

        // Determine odds for target's team
        final UUID   targetUuid = targetPlayer.getUniqueId();
        final boolean onTeam1   = pool.team1().contains(targetUuid);
        final double  odds       = onTeam1 ? pool.odds1() : pool.odds2();

        // Deduct stake
        plugin.getEconomy().withdrawPlayer(bettor, amount);

        bets.put(bettor.getUniqueId(),
                new Bet(session.getSessionId(), targetUuid, targetPlayer.getName(), amount, odds));
        return BetResult.SUCCESS;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Queries
    // ═══════════════════════════════════════════════════════════════

    public Collection<Pool> getActivePools() {
        // Remove stale pools: sessions that ended before the async pool creation completed
        pools.keySet().removeIf(sessionId ->
                plugin.getDuelManager().getSessionById(sessionId) == null
                        || plugin.getDuelManager().getSessionById(sessionId).isEnded());
        return Collections.unmodifiableCollection(pools.values());
    }

    public Optional<Bet> getBet(final UUID bettorUuid) {
        return Optional.ofNullable(bets.get(bettorUuid));
    }

    public boolean hasBet(final Player player) {
        return bets.containsKey(player.getUniqueId());
    }

    // ═══════════════════════════════════════════════════════════════
    //  Odds calculation
    // ═══════════════════════════════════════════════════════════════

    /**
     * Calculates payout multipliers based on the rating difference.
     *
     * <p>Formula: {@code odds[i] = 1.0 + (opponent_share × 0.4)} where
     * {@code share = rating / totalRating}. The underdog (lower rating) has
     * a smaller share and therefore a higher opponent share → higher odds.
     *
     * <p>Example: A=10, B=20 → oddsA ≈ 1.3, oddsB ≈ 1.1.
     *
     * @return double[]{oddsA, oddsB} rounded to one decimal place
     */
    public static double[] calculateOdds(final int ratingA, final int ratingB) {
        final double rA    = Math.max(1, ratingA);
        final double rB    = Math.max(1, ratingB);
        final double total = rA + rB;
        final double oA    = Math.round((1.0 + (rB / total) * 0.4) * 10.0) / 10.0;
        final double oB    = Math.round((1.0 + (rA / total) * 0.4) * 10.0) / 10.0;
        return new double[]{oA, oB};
    }

    // ═══════════════════════════════════════════════════════════════
    //  Helpers
    // ═══════════════════════════════════════════════════════════════

    private static String playerName(final UUID uuid) {
        final Player p = Bukkit.getPlayer(uuid);
        if (p != null) return p.getName();
        final String cached = Bukkit.getOfflinePlayer(uuid).getName();
        return cached != null ? cached : uuid.toString().substring(0, 8);
    }

    public static String fmt(final double v) {
        return v == Math.floor(v) ? String.valueOf((long) v) : String.format("%.1f", v);
    }
}