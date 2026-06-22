package com.customduels.objects;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Immutable snapshot of a player's persistent data: rating, wins, losses,
 * kills, and deaths.
 */
public final class PlayerData {

    public static final int MIN_RATING = 0;

    private final UUID   uuid;
    private final String name;
    private final int    rating;
    private final int    wins;
    private final int    losses;
    private final int    kills;
    private final int    deaths;

    private PlayerData(UUID uuid, String name, int rating,
                       int wins, int losses, int kills, int deaths) {
        this.uuid   = uuid;
        this.name   = name;
        this.rating = Math.max(MIN_RATING, rating);
        this.wins   = wins;
        this.losses = losses;
        this.kills  = kills;
        this.deaths = deaths;
    }

    // ── Factories ────────────────────────────────────────────────

    public static PlayerData fromResultSet(final ResultSet rs) throws SQLException {
        return new PlayerData(
                UUID.fromString(rs.getString("uuid")),
                rs.getString("name"),
                rs.getInt("rating"),
                rs.getInt("wins"),
                rs.getInt("losses"),
                safeInt(rs, "kills"),
                safeInt(rs, "deaths")
        );
    }

    /** Safely read an integer column that might not exist yet (migration). */
    private static int safeInt(ResultSet rs, String col) {
        try { return rs.getInt(col); } catch (SQLException e) { return 0; }
    }

    public static PlayerData newPlayer(UUID uuid, String name) {
        return new PlayerData(uuid, name, 0, 0, 0, 0, 0);
    }

    public static PlayerData of(UUID uuid, String name, int rating,
                                int wins, int losses, int kills, int deaths) {
        return new PlayerData(uuid, name, rating, wins, losses, kills, deaths);
    }

    // ── Accessors ─────────────────────────────────────────────────

    public UUID   getUuid()    { return uuid;    }
    public String getName()    { return name;    }
    public int    getRating()  { return rating;  }
    public int    getWins()    { return wins;    }
    public int    getLosses()  { return losses;  }
    public int    getKills()   { return kills;   }
    public int    getDeaths()  { return deaths;  }

    /** Win-rate as integer percentage 0–100. Returns 0 when no games played. */
    public int getWinRatePercent() {
        int total = wins + losses;
        return total == 0 ? 0 : (wins * 100) / total;
    }

    public boolean isAtFloor() { return rating <= MIN_RATING; }

    @Override
    public String toString() {
        return "PlayerData{uuid=" + uuid + ", name=" + name + ", rating=" + rating
                + ", wins=" + wins + ", losses=" + losses
                + ", kills=" + kills + ", deaths=" + deaths + "}";
    }
}