package com.customduels.storage;

import com.customduels.CustomDuels;
import com.customduels.objects.MatchResult;
import com.customduels.objects.PlayerData;

import java.sql.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * SQL operations for player data — ratings, win/loss/kill/death stats,
 * and schema migration.
 */
public final class PlayerRepository {

    public static final int POINTS_WIN  = 2;
    public static final int POINTS_LOSS = 3;

    // ── SQL ───────────────────────────────────────────────────────

    private static final String SQL_CREATE_PLAYERS = """
        CREATE TABLE IF NOT EXISTS players (
            uuid    TEXT    PRIMARY KEY NOT NULL,
            name    TEXT                NOT NULL,
            rating  INTEGER NOT NULL DEFAULT 0,
            wins    INTEGER NOT NULL DEFAULT 0,
            losses  INTEGER NOT NULL DEFAULT 0,
            kills   INTEGER NOT NULL DEFAULT 0,
            deaths  INTEGER NOT NULL DEFAULT 0
        )
        """;
    private static final String SQL_CREATE_PLAYERS_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_players_rating ON players (rating DESC)";

    private static final String SQL_CREATE_ZRP = """
        CREATE TABLE IF NOT EXISTS zero_rating_protection (
            winner_uuid TEXT NOT NULL,
            victim_uuid TEXT NOT NULL,
            PRIMARY KEY (winner_uuid, victim_uuid)
        )
        """;
    private static final String SQL_CREATE_ZRP_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_zrp_victim ON zero_rating_protection (victim_uuid)";

    private static final String SQL_UPSERT_PLAYER = """
        INSERT INTO players (uuid, name, rating, wins, losses, kills, deaths)
        VALUES (?, ?, 10, 0, 0, 0, 0)
        ON CONFLICT(uuid) DO UPDATE SET name = excluded.name
        """;
    private static final String SQL_SELECT_PLAYER =
            "SELECT uuid, name, rating, wins, losses, kills, deaths FROM players WHERE uuid = ?";
    private static final String SQL_UPDATE_STATS = """
        UPDATE players SET rating = ?, wins = wins + ?, losses = losses + ?,
                           kills = kills + ?, deaths = deaths + ?
        WHERE uuid = ?
        """;
    private static final String SQL_SELECT_TOP =
            "SELECT uuid, name, rating, wins, losses, kills, deaths FROM players ORDER BY rating DESC LIMIT ?";

    private static final String SQL_HAS_ABUSE   = "SELECT 1 FROM zero_rating_protection WHERE winner_uuid=? AND victim_uuid=?";
    private static final String SQL_INSERT_ABUSE = "INSERT OR IGNORE INTO zero_rating_protection (winner_uuid,victim_uuid) VALUES (?,?)";
    private static final String SQL_CLEAR_ABUSE  = "DELETE FROM zero_rating_protection WHERE victim_uuid=?";

    // ── Fields ───────────────────────────────────────────────────

    private final CustomDuels     plugin;
    private final DatabaseManager db;
    private final Logger          log;

    public PlayerRepository(final CustomDuels plugin, final DatabaseManager db) {
        this.plugin = plugin;
        this.db     = db;
        this.log    = plugin.getLogger();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Schema init
    // ═══════════════════════════════════════════════════════════════

    public void createTables() throws SQLException {
        try (Connection conn = db.getConnection();
             Statement  stmt = conn.createStatement()) {

            stmt.executeUpdate(SQL_CREATE_PLAYERS);
            stmt.executeUpdate(SQL_CREATE_PLAYERS_INDEX);
            stmt.executeUpdate(SQL_CREATE_ZRP);
            stmt.executeUpdate(SQL_CREATE_ZRP_INDEX);

            // Migration: add columns for older databases created before
            // kill/death tracking existed.
            safeAddColumn(conn, "players", "kills",  "INTEGER NOT NULL DEFAULT 0");
            safeAddColumn(conn, "players", "deaths", "INTEGER NOT NULL DEFAULT 0");

            log.info("Database schema verified.");
        }
    }

    /** Adds a column only if it doesn't already exist (SQLite-safe migration). */
    private void safeAddColumn(Connection conn, String table, String col, String def) {
        try (ResultSet rs = conn.getMetaData().getColumns(null, null, table, col)) {
            if (!rs.next()) {
                try (Statement s = conn.createStatement()) {
                    s.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + col + " " + def);
                    log.info("DB migration: added column '" + col + "' to '" + table + "'.");
                }
            }
        } catch (SQLException e) {
            log.log(Level.WARNING, "Migration check failed for column '" + col + "'", e);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  Public async API
    // ═══════════════════════════════════════════════════════════════

    public CompletableFuture<PlayerData> getOrCreatePlayer(UUID uuid, String name) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection conn = db.getConnection()) {
                upsertPlayerSync(conn, uuid, name);
                return selectPlayerSync(conn, uuid)
                        .orElseThrow(() -> new IllegalStateException("Player not found after upsert: " + uuid));
            } catch (SQLException e) { throw new CompletionException(e); }
        }, db.getDbExecutor());
    }

    public CompletableFuture<Optional<PlayerData>> getPlayer(UUID uuid) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection conn = db.getConnection()) { return selectPlayerSync(conn, uuid); }
            catch (SQLException e) { throw new CompletionException(e); }
        }, db.getDbExecutor());
    }

    /**
     * Adjusts a player's rating by {@code delta} (positive = add, negative = subtract).
     * The result is clamped to {@link PlayerData#MIN_RATING}.
     *
     * @return the new rating, or -1 if the player was not found.
     */
    public CompletableFuture<Integer> adjustRating(final UUID uuid, final int delta) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection conn = db.getConnection()) {
                final Optional<PlayerData> data = selectPlayerSync(conn, uuid);
                if (data.isEmpty()) return -1;
                final int newRating = Math.max(PlayerData.MIN_RATING, data.get().getRating() + delta);
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE players SET rating = ? WHERE uuid = ?")) {
                    ps.setInt(1, newRating);
                    ps.setString(2, uuid.toString());
                    ps.executeUpdate();
                }
                return newRating;
            } catch (java.sql.SQLException e) { throw new java.util.concurrent.CompletionException(e); }
        }, db.getDbExecutor());
    }

    public CompletableFuture<List<PlayerData>> getTopPlayers(int limit) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection conn = db.getConnection();
                 PreparedStatement ps = conn.prepareStatement(SQL_SELECT_TOP)) {
                ps.setInt(1, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    List<PlayerData> result = new ArrayList<>();
                    while (rs.next()) result.add(PlayerData.fromResultSet(rs));
                    return Collections.unmodifiableList(result);
                }
            } catch (SQLException e) { throw new CompletionException(e); }
        }, db.getDbExecutor());
    }

    /** Normal match: kills and deaths ARE counted. */
    public CompletableFuture<MatchResult> processMatch(
            UUID winnerUuid, String winnerName,
            UUID loserUuid,  String loserName) {
        return processMatch(winnerUuid, winnerName, loserUuid, loserName, true);
    }

    /** Forfeit match: only wins/losses counted. No kill/death credit (player disconnected). */
    public CompletableFuture<MatchResult> processMatchForfeit(
            UUID winnerUuid, String winnerName,
            UUID loserUuid,  String loserName) {
        return processMatch(winnerUuid, winnerName, loserUuid, loserName, false);
    }

    public CompletableFuture<MatchResult> processMatch(
            UUID winnerUuid, String winnerName,
            UUID loserUuid,  String loserName, boolean countKillDeath) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection conn = db.getConnection()) {
                conn.setAutoCommit(false);
                try {
                    MatchResult result = processMatchInTransaction(conn, winnerUuid, winnerName, loserUuid, loserName, countKillDeath);
                    conn.commit();
                    return result;
                } catch (Exception e) {
                    conn.rollback();
                    log.log(Level.SEVERE, "Match transaction rolled back", e);
                    throw new CompletionException(e);
                }
            } catch (SQLException e) { throw new CompletionException(e); }
        }, db.getDbExecutor());
    }

    // ═══════════════════════════════════════════════════════════════
    //  Transaction
    // ═══════════════════════════════════════════════════════════════

    private MatchResult processMatchInTransaction(
            Connection conn,
            UUID winnerUuid, String winnerName,
            UUID loserUuid,  String loserName,
            boolean countKillDeath) throws SQLException {

        upsertPlayerSync(conn, winnerUuid, winnerName);
        upsertPlayerSync(conn, loserUuid,  loserName);

        PlayerData winner = selectPlayerSync(conn, winnerUuid).orElseThrow();
        PlayerData loser  = selectPlayerSync(conn, loserUuid).orElseThrow();

        int oldWinnerRating = winner.getRating();
        int oldLoserRating  = loser.getRating();

        // Anti-abuse
        final int winPoints;
        final boolean abuseTriggered;
        if (oldLoserRating == 0) {
            if (hasAbuseEntrySync(conn, winnerUuid, loserUuid)) {
                winPoints = 0; abuseTriggered = true;
            } else {
                winPoints = POINTS_WIN; abuseTriggered = false;
                insertAbuseEntrySync(conn, winnerUuid, loserUuid);
            }
        } else {
            winPoints = POINTS_WIN; abuseTriggered = false;
        }

        int newWinnerRating = oldWinnerRating + winPoints;
        int newLoserRating  = Math.max(PlayerData.MIN_RATING, oldLoserRating - POINTS_LOSS);
        int actualLost      = oldLoserRating - newLoserRating;

        if (oldWinnerRating == 0 && newWinnerRating > 0)
            clearAbuseEntriesForVictimSync(conn, winnerUuid);

        // winner: +1 win, +kill if physical match; loser: +1 loss, +death if physical match
        updateStatsSync(conn, winnerUuid, newWinnerRating, 1, 0, countKillDeath ? 1 : 0, 0);
        updateStatsSync(conn, loserUuid,  newLoserRating,  0, 1, 0, countKillDeath ? 1 : 0);

        return new MatchResult(
                winnerUuid, oldWinnerRating, newWinnerRating, winPoints,
                loserUuid,  oldLoserRating,  newLoserRating,  actualLost,
                abuseTriggered);
    }

    // ── Sync helpers ─────────────────────────────────────────────

    private void upsertPlayerSync(Connection conn, UUID uuid, String name) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SQL_UPSERT_PLAYER)) {
            ps.setString(1, uuid.toString()); ps.setString(2, name); ps.executeUpdate();
        }
    }

    private Optional<PlayerData> selectPlayerSync(Connection conn, UUID uuid) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SQL_SELECT_PLAYER)) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(PlayerData.fromResultSet(rs)) : Optional.empty();
            }
        }
    }

    private void updateStatsSync(Connection conn, UUID uuid, int rating,
                                 int dWins, int dLosses, int dKills, int dDeaths) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SQL_UPDATE_STATS)) {
            ps.setInt(1, rating);
            ps.setInt(2, dWins); ps.setInt(3, dLosses);
            ps.setInt(4, dKills); ps.setInt(5, dDeaths);
            ps.setString(6, uuid.toString());
            ps.executeUpdate();
        }
    }

    private boolean hasAbuseEntrySync(Connection conn, UUID winner, UUID victim) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SQL_HAS_ABUSE)) {
            ps.setString(1, winner.toString()); ps.setString(2, victim.toString());
            try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
        }
    }

    private void insertAbuseEntrySync(Connection conn, UUID winner, UUID victim) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SQL_INSERT_ABUSE)) {
            ps.setString(1, winner.toString()); ps.setString(2, victim.toString()); ps.executeUpdate();
        }
    }

    private void clearAbuseEntriesForVictimSync(Connection conn, UUID victim) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SQL_CLEAR_ABUSE)) {
            ps.setString(1, victim.toString()); ps.executeUpdate();
        }
    }
}