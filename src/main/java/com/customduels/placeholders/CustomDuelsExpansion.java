package com.customduels.placeholders;

import com.customduels.CustomDuels;
import com.customduels.objects.PlayerData;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PlaceholderAPI expansion for CustomDuels.
 *
 * <h3>Available placeholders</h3>
 * <pre>
 * %customduels_rating%          — current Elo rating of the requesting player
 * %customduels_top_name_N%      — display name of the player at rank N (1-indexed)
 * %customduels_top_rating_N%    — rating of the player at rank N (1-indexed)
 * </pre>
 *
 * <h3>Caching</h3>
 * PlaceholderAPI can call these dozens of times per second (scoreboards,
 * tab lists, etc.), so every result is backed by a short-lived cache.
 * On cache miss or expiry, an async DB refresh is triggered and the
 * <em>stale</em> value is returned immediately — the UI updates on the next tick.
 *
 * <ul>
 *   <li>Player rating cache: 30-second TTL per UUID.</li>
 *   <li>Top-N list cache:    60-second TTL (shared across all players).</li>
 * </ul>
 */
public final class CustomDuelsExpansion extends PlaceholderExpansion {

    private static final int TOP_LIMIT       = 10;
    private static final long RATING_TTL_MS  = 30_000L;  // 30 seconds
    private static final long TOP_TTL_MS     = 60_000L;  // 60 seconds

    private final CustomDuels plugin;

    // ── Per-player rating cache ───────────────────────────────────
    private final Map<UUID, Integer> ratingCache  = new ConcurrentHashMap<>();
    private final Map<UUID, Long>    ratingExpiry = new ConcurrentHashMap<>();

    // ── Shared top-N cache ────────────────────────────────────────
    private volatile List<PlayerData> topCache      = Collections.emptyList();
    private volatile long             topCacheExpiry = 0L;
    /** Guard flag: only one refresh runs at a time. */
    private volatile boolean          topRefreshing  = false;

    // ── Constructor ───────────────────────────────────────────────

    public CustomDuelsExpansion(final CustomDuels plugin) {
        this.plugin = plugin;
    }

    // ═══════════════════════════════════════════════════════════════
    //  PlaceholderExpansion metadata
    // ═══════════════════════════════════════════════════════════════

    @Override public @NotNull String getIdentifier() { return "customduels"; }
    @Override public @NotNull String getAuthor()     { return "CustomDuels"; }
    @Override public @NotNull String getVersion()    { return plugin.getDescription().getVersion(); }
    @Override public boolean persist()               { return true; } // stay registered through /papi reload

    // ═══════════════════════════════════════════════════════════════
    //  Placeholder resolution
    // ═══════════════════════════════════════════════════════════════

    @Override
    public @Nullable String onPlaceholderRequest(final @Nullable Player player,
                                                  final @NotNull String identifier) {
        // ── %customduels_rating% ──────────────────────────────────
        if ("rating".equals(identifier)) {
            if (player == null) return "0";
            return getRatingCached(player);
        }

        // ── %customduels_top_name_N% ──────────────────────────────
        if (identifier.startsWith("top_name_")) {
            final int pos = parsePos(identifier, "top_name_");
            if (pos < 1) return "";
            final List<PlayerData> top = getTopCached();
            return pos <= top.size() ? top.get(pos - 1).getName() : "";
        }

        // ── %customduels_top_rating_N% ────────────────────────────
        if (identifier.startsWith("top_rating_")) {
            final int pos = parsePos(identifier, "top_rating_");
            if (pos < 1) return "";
            final List<PlayerData> top = getTopCached();
            return pos <= top.size() ? String.valueOf(top.get(pos - 1).getRating()) : "0";
        }

        return null; // unknown placeholder
    }

    // ═══════════════════════════════════════════════════════════════
    //  Rating cache
    // ═══════════════════════════════════════════════════════════════

    private String getRatingCached(final Player player) {
        final UUID uuid = player.getUniqueId();
        final Long expiry = ratingExpiry.get(uuid);

        if (expiry == null || System.currentTimeMillis() > expiry) {
            // Trigger background refresh (fire-and-forget)
            plugin.getRatingManager().getPlayerDataAsync(uuid, player.getName())
                    .thenAccept(data -> {
                        ratingCache.put(uuid, data.getRating());
                        ratingExpiry.put(uuid, System.currentTimeMillis() + RATING_TTL_MS);
                    })
                    .exceptionally(ex -> null);
        }

        // Return stale or 0 while refresh is in progress
        return String.valueOf(ratingCache.getOrDefault(uuid, 0));
    }

    // ═══════════════════════════════════════════════════════════════
    //  Top-N cache
    // ═══════════════════════════════════════════════════════════════

    private List<PlayerData> getTopCached() {
        if (System.currentTimeMillis() < topCacheExpiry) {
            return topCache; // still fresh
        }

        // Only one refresh at a time
        if (!topRefreshing) {
            topRefreshing = true;
            plugin.getRatingManager().getTopPlayersAsync(TOP_LIMIT)
                    .thenAccept(list -> {
                        topCache      = list;
                        topCacheExpiry = System.currentTimeMillis() + TOP_TTL_MS;
                        topRefreshing  = false;
                    })
                    .exceptionally(ex -> { topRefreshing = false; return null; });
        }

        return topCache; // return stale list until refresh completes
    }

    // ─── Helpers ──────────────────────────────────────────────────

    private static int parsePos(final String identifier, final String prefix) {
        try {
            return Integer.parseInt(identifier.substring(prefix.length()));
        } catch (final NumberFormatException e) {
            return -1;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  Cache invalidation (called by RatingManager after match)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Forces the rating cache to expire for a specific player.
     * Called by {@link com.customduels.managers.RatingManager} after processing
     * a match result, so scoreboards update immediately on the next tick.
     */
    public void invalidateRating(final UUID uuid) {
        ratingExpiry.remove(uuid);
        topCacheExpiry = 0L; // also invalidate top list
    }
}
