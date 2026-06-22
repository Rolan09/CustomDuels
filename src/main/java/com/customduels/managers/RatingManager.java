package com.customduels.managers;

import com.customduels.CustomDuels;
import com.customduels.objects.MatchResult;
import com.customduels.objects.PlayerData;
import com.customduels.storage.PlayerRepository;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Async wrapper around {@link PlayerRepository} for rating and statistics.
 *
 * <h3>processMatch vs processMatchForfeit</h3>
 * <ul>
 *   <li>{@link #processMatch} — normal duel end: increments kills + deaths.</li>
 *   <li>{@link #processMatchForfeit} — disconnect/quit: only wins/losses; no kill credit
 *       (no physical kill happened on the arena).</li>
 * </ul>
 *
 * <h3>Party rating (N vs N)</h3>
 * The caller in DuelManager pairs winners[i] with losers[i] and calls processMatch
 * once per pair, so each player gets rated exactly once per duel regardless of party size.
 */
public final class RatingManager {

    private final CustomDuels      plugin;
    private final PlayerRepository repository;

    /**
     * Primary constructor — creates its own {@link PlayerRepository} and calls
     * {@code createTables()} so the schema is always up-to-date on startup.
     */
    public RatingManager(final CustomDuels plugin) {
        this.plugin     = plugin;
        this.repository = new PlayerRepository(plugin, plugin.getDatabaseManager());
        try {
            this.repository.createTables();
        } catch (java.sql.SQLException e) {
            plugin.getLogger().severe("RatingManager: failed to initialize DB schema! " + e.getMessage());
        }
    }

    // ── Normal match (kills + deaths counted) ─────────────────────

    public void processMatch(final UUID winnerUuid, final String winnerName,
                             final UUID loserUuid,  final String loserName,
                             final Consumer<MatchResult> callback) {
        repository.processMatch(winnerUuid, winnerName, loserUuid, loserName)
                .thenAcceptAsync(callback, runnable -> Bukkit.getScheduler()
                        .runTask(plugin, runnable));
    }

    // ── Forfeit match (only wins/losses; no kills/deaths) ─────────

    /**
     * Used when a player disconnects mid-duel. Awards the win to the opponent
     * but does NOT increment kills/deaths because no physical fight concluded.
     */
    public void processMatchForfeit(final UUID winnerUuid, final String winnerName,
                                    final UUID loserUuid,  final String loserName,
                                    final Consumer<MatchResult> callback) {
        repository.processMatchForfeit(winnerUuid, winnerName, loserUuid, loserName)
                .thenAcceptAsync(callback, runnable -> Bukkit.getScheduler()
                        .runTask(plugin, runnable));
    }

    // ── Top list ──────────────────────────────────────────────────

    public void getTopPlayers(final int limit, final Consumer<List<PlayerData>> callback) {
        repository.getTopPlayers(limit)
                .thenAcceptAsync(callback, runnable -> Bukkit.getScheduler()
                        .runTask(plugin, runnable));
    }

    public CompletableFuture<List<PlayerData>> getTopPlayersAsync(final int limit) {
        return repository.getTopPlayers(limit);
    }

    // ── Player data ───────────────────────────────────────────────

    /** Adjusts a player's rating by {@code delta}. Calls back with the new rating (-1 if not found). */
    public void adjustRating(final UUID uuid, final int delta, final Consumer<Integer> callback) {
        repository.adjustRating(uuid, delta)
                .thenAcceptAsync(callback, r -> Bukkit.getScheduler().runTask(plugin, r));
    }

    public void getPlayerData(final Player player, final Consumer<PlayerData> callback) {
        repository.getOrCreatePlayer(player.getUniqueId(), player.getName())
                .thenAcceptAsync(callback, runnable -> Bukkit.getScheduler()
                        .runTask(plugin, runnable));
    }

    public CompletableFuture<PlayerData> getPlayerDataAsync(final UUID uuid,
                                                            final String name) {
        return repository.getOrCreatePlayer(uuid, name);
    }
}
