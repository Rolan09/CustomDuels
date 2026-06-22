package com.customduels.hooks;

import com.customduels.managers.LanguageManager;
import com.customduels.objects.TournamentBracket;
import com.customduels.objects.TournamentMatch;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Posts and edits the tournament bracket as a Discord Embed via Webhook.
 * Uses java.net.http.HttpClient (Java 11+) — supports PATCH natively.
 *
 * <p>All player-visible text is sourced from {@code discord.*} language
 * keys via {@link LanguageManager#getRawf}, so Discord output follows the
 * server's configured language ({@code lang:} in config.yml) the same way
 * in-game messages do.
 */
public final class DiscordWebhookClient {

    private static final int COLOUR_ACTIVE   = 0xFFD700;
    private static final int COLOUR_COMPLETE = 0x57F287;

    private final String          webhookUrl;
    private final Logger          log;
    private final LanguageManager lang;
    private String                lastMessageId = null;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(8))
            .build();

    public DiscordWebhookClient(final String webhookUrl, final Logger log, final LanguageManager lang) {
        this.webhookUrl = webhookUrl;
        this.log        = log;
        this.lang       = lang;
    }

    public String  getWebhookUrl() { return webhookUrl; }
    /** Call at the start of each new tournament to get a fresh bracket message. */
    public void    resetMessageId() { lastMessageId = null; }
    public boolean isConfigured()  {
        return webhookUrl != null
                && webhookUrl.startsWith("https://discord.com/api/webhooks/");
    }

    // ── Public API ─────────────────────────────────────────────────

    public void postOrUpdate(final TournamentBracket bracket, final String serverName) {
        final String json = buildBracketEmbed(bracket, serverName);
        if (lastMessageId == null) {
            lastMessageId = post(json);
        } else {
            if (!patch(json, lastMessageId)) {
                lastMessageId = post(json);
            }
        }
    }

    public void postMatchResult(final String winner, final String loser, final String round) {
        final String text = lang.getRawf("discord.match-result",
                "round", round, "winner", winner, "loser", loser);
        post(embed(text, 5763719));
    }

    public void postPrizes(final String champion, final List<String> semis, final String second) {
        final StringBuilder sb = new StringBuilder();
        sb.append(lang.getRawf("discord.champion-line", "player", champion)).append("\n");
        if (second != null && !second.isEmpty())
            sb.append(lang.getRawf("discord.finalist-line", "player", second)).append("\n");
        if (!semis.isEmpty())
            sb.append(lang.getRawf("discord.semifinalists-line", "players", String.join(", ", semis)));
        post(titledEmbed(lang.getRaw("discord.results-title"), sb.toString(), 16766720));
    }

    public void announce(final String message) {
        post("{\"content\":\"" + esc(message) + "\"}");
    }

    // ── Network ─────────────────────────────────────────────────────

    private String post(final String json) {
        log.info("[Discord] POST → webhook...");
        try {
            final var req = HttpRequest.newBuilder()
                    .uri(URI.create(webhookUrl + "?wait=true"))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            final var res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) {
                final String id = extractId(res.body());
                log.info("[Discord] ✔ Posted, ID=" + id);
                return id;
            }
            log.warning("[Discord] POST " + res.statusCode() + ": " + res.body());
        } catch (final Exception e) {
            log.warning("[Discord] POST error: " + e.getMessage());
        }
        return null;
    }

    private boolean patch(final String json, final String msgId) {
        try {
            final var req = HttpRequest.newBuilder()
                    .uri(URI.create(webhookUrl + "/messages/" + msgId))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .method("PATCH",
                            HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            final var res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 200) return true;
            log.warning("[Discord] PATCH " + res.statusCode() + ": " + res.body());
            return false;
        } catch (final Exception e) {
            log.warning("[Discord] PATCH error: " + e.getMessage());
            return false;
        }
    }

    // ── Embed builders ───────────────────────────────────────────────

    private String buildBracketEmbed(final TournamentBracket bracket,
                                     final String serverName) {
        final boolean done = bracket.isTournamentComplete();
        final int colour   = done ? COLOUR_COMPLETE : COLOUR_ACTIVE;
        final String title = esc(lang.getRawf("discord.bracket-title", "server", serverName));

        final StringBuilder fields = new StringBuilder();
        final var allRounds = bracket.getAllRounds();
        for (int ri = 0; ri < allRounds.size(); ri++) {
            final var    round      = allRounds.get(ri);
            final String label      = esc(roundLabel(ri, allRounds.size()));
            final String body       = esc(renderRound(round));
            if (fields.length() > 0) fields.append(",");
            fields.append("{\"name\":\"").append(label)
                    .append("\",\"value\":\"").append(body)
                    .append("\",\"inline\":false}");
        }

        String footer = "";
        if (done && bracket.getChampion() != null)
            footer = ",\"footer\":{\"text\":\""
                    + esc(lang.getRawf("discord.champion-footer", "player", pName(bracket.getChampion())))
                    + "\"}";

        return "{\"embeds\":[{\"title\":\"" + title
                + "\",\"color\":" + colour
                + ",\"fields\":[" + fields + "]"
                + footer + "}]}";
    }

    /** Wrap plain text in a minimal embed. */
    private static String embed(final String text, final int colour) {
        return "{\"embeds\":[{\"description\":\"" + esc(text) + "\",\"color\":" + colour + "}]}";
    }

    private static String titledEmbed(final String title, final String text, final int colour) {
        return "{\"embeds\":[{\"title\":\"" + esc(title)
                + "\",\"description\":\"" + esc(text)
                + "\",\"color\":" + colour + "}]}";
    }

    // ── Rendering ────────────────────────────────────────────────────

    private String renderRound(final List<TournamentMatch> round) {
        final var sb = new StringBuilder();
        for (final TournamentMatch m : round) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(renderMatch(m));
        }
        return sb.toString();
    }

    private String renderMatch(final TournamentMatch m) {
        if (m.isBye())
            return lang.getRawf("discord.match-bye", "player", pName(m.getPlayer1()));
        final String p1 = m.getPlayer1() != null ? pName(m.getPlayer1()) : lang.getRaw("discord.tbd");
        final String p2 = m.getPlayer2() != null ? pName(m.getPlayer2()) : lang.getRaw("discord.tbd");
        return switch (m.getState()) {
            case PENDING     -> lang.getRawf("discord.match-pending", "p1", p1, "p2", p2);
            case IN_PROGRESS -> lang.getRawf("discord.match-in-progress", "p1", p1, "p2", p2);
            case COMPLETE    -> lang.getRawf("discord.match-complete",
                    "winner", pName(m.getWinner()), "loser", pName(m.getLoser()));
        };
    }

    private String roundLabel(final int idx, final int total) {
        return switch (total - 1 - idx) {
            case 0  -> lang.getRaw("discord.round.final");
            case 1  -> lang.getRaw("discord.round.semi-final");
            case 2  -> lang.getRaw("discord.round.quarter-final");
            case 3  -> lang.getRaw("discord.round.round-of-16");
            default -> lang.getRawf("discord.round.generic", "num", String.valueOf(idx + 1));
        };
    }

    // ── Helpers ──────────────────────────────────────────────────────

    private static String extractId(final String json) {
        final int i = json.indexOf("\"id\":\"");
        if (i < 0) return null;
        final int s = i + 6, e = json.indexOf('"', s);
        return e > s ? json.substring(s, e) : null;
    }

    private String pName(final UUID uuid) {
        if (uuid == null) return lang.getRaw("discord.tbd");
        final OfflinePlayer p = Bukkit.getOfflinePlayer(uuid);
        return p.getName() != null ? p.getName() : uuid.toString().substring(0, 8);
    }

    /**
     * Escapes a Java string for embedding in a JSON string value.
     * Real newline (0x0A) → \n,  backslash → \\,  quote → \".
     */
    private static String esc(final String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "");
    }
}
