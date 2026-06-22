package com.customduels.utils;

import com.customduels.CustomDuels;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Structured console logger for duel events.
 * Toggle via config: logging.enabled (+ sub-keys requests/start/end/forfeit).
 *
 * <p>All messages are sourced from {@code log.*} language keys so console
 * output follows the server's configured language ({@code lang:} in
 * config.yml) — server admins may not all be Russian or English speakers.
 */
public final class DuelLogger {

    private final CustomDuels plugin;
    private final Logger      log;

    public DuelLogger(final CustomDuels plugin) {
        this.plugin = plugin;
        this.log    = plugin.getLogger();
    }

    public void logRequest(String sender, String target, String kit,
                           double wager, String preferredArena) {
        if (!check("requests")) return;
        final var lang = plugin.getLanguageManager();
        log.info(lang.getRawf("log.duel-request",
                "sender", sender,
                "target", target,
                "kit", kit,
                "wager", wager > 0 ? String.format("%.0f", wager) : lang.getRaw("log.no-wager"),
                "arena", preferredArena != null ? preferredArena : lang.getRaw("log.auto-arena")));
    }

    public void logStart(List<UUID> team1, List<UUID> team2,
                         String arenaName, String kit) {
        if (!check("start")) return;
        log.info(plugin.getLanguageManager().getRawf("log.duel-start",
                "team1", names(team1), "team2", names(team2),
                "arena", arenaName, "kit", kit));
    }

    public void logEnd(List<UUID> winners, List<UUID> losers,
                       double prize) {
        if (!check("end")) return;
        final var lang = plugin.getLanguageManager();
        final String prizeSuffix = prize > 0
                ? lang.getRawf("log.duel-end-prize", "amount", String.format("%.0f", prize))
                : "";
        log.info(lang.getRawf("log.duel-end",
                "winners", names(winners), "prize", prizeSuffix, "losers", names(losers)));
    }

    public void logDraw(List<UUID> all) {
        if (!check("end")) return;
        log.info(plugin.getLanguageManager().getRawf("log.duel-draw", "players", names(all)));
    }

    public void logForfeit(String quitter, List<UUID> winners) {
        if (!check("forfeit")) return;
        log.info(plugin.getLanguageManager().getRawf("log.duel-forfeit",
                "player", quitter, "winners", names(winners)));
    }

    public void logForceEnd(List<UUID> all) {
        if (!check("end")) return;
        log.info(plugin.getLanguageManager().getRawf("log.duel-force-end", "players", names(all)));
    }

    private boolean check(final String subKey) {
        return plugin.getConfig().getBoolean("logging.enabled", true)
                && plugin.getConfig().getBoolean("logging." + subKey, true);
    }

    private static String names(final List<UUID> uuids) {
        return uuids.stream()
                .map(uuid -> {
                    final OfflinePlayer p = Bukkit.getOfflinePlayer(uuid);
                    return p.getName() != null ? p.getName() : uuid.toString().substring(0, 8);
                })
                .collect(Collectors.joining(", "));
    }
}