package com.customduels.managers;

import com.customduels.CustomDuels;
import com.customduels.hooks.DiscordWebhookClient;
import com.customduels.objects.*;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Manages the full lifecycle of the tournament system.
 *
 * <p>States:
 * <pre>
 *   IDLE → REGISTRATION → WAITING → IN_PROGRESS → IDLE
 * </pre>
 *
 * <p>All heavy operations (Discord, bracket init) are run async.
 * All Bukkit calls (duel start, teleport, messages) run sync.
 */
public final class TournamentManager {

    // ── State ──────────────────────────────────────────────────────
    public enum State { IDLE, REGISTRATION, WAITING, IN_PROGRESS }

    private final CustomDuels          plugin;
    private final Logger               log;
    private       DiscordWebhookClient discord;

    private volatile State             state         = State.IDLE;
    private final    Set<UUID>         registrants   = ConcurrentHashMap.newKeySet();
    private          TournamentBracket bracket       = null;

    /** Maps sessionId → TournamentMatch for active tournament duels. */
    private final Map<UUID, TournamentMatch> activeDuelMap = new ConcurrentHashMap<>();
    /** Pending tournament rewards for offline players — delivered on next login. */
    private final Map<UUID, java.util.List<String>> pendingRewards = new ConcurrentHashMap<>();
    /** Draw replay counter: matchId → number of draws so far. */
    private final Map<Integer, Integer> drawAttempts = new ConcurrentHashMap<>();

    private BukkitTask scheduleTask  = null;
    private BukkitTask countdownTask = null;

    // ── Config cache ──────────────────────────────────────────────
    private int    registrationDuration; // seconds
    private int    minPlayers;
    private int    maxPlayers;
    private int    waitBeforeFirst;      // seconds before first match after bracket posted
    private int    delayBetweenMatches;  // seconds between consecutive matches
    private String serverName;
    private boolean discordEnabled;

    // ── Constructor ───────────────────────────────────────────────

    public TournamentManager(final CustomDuels plugin) {
        this.plugin  = plugin;
        this.log     = plugin.getLogger();
        reload();
        startScheduleWatcher();
    }

    /** Reload config values (called by /duel reload). */
    public void reload() {
        // Always re-read from the live config object (after reloadConfig() was called)
        registrationDuration = plugin.getConfig().getInt("tournament.registration-duration", 300);
        minPlayers           = plugin.getConfig().getInt("tournament.min-players", 4);
        maxPlayers           = plugin.getConfig().getInt("tournament.max-players", 32);
        waitBeforeFirst      = plugin.getConfig().getInt("tournament.wait-before-first-match", 300);
        delayBetweenMatches  = plugin.getConfig().getInt("tournament.delay-between-matches", 30);
        serverName           = plugin.getConfig().getString("tournament.server-name", "CustomDuels");
        // Discord — re-init on every reload so webhook URL changes take effect
        final String webhookUrl = plugin.getConfig().getString("tournament.discord.webhook-url", "");
        discordEnabled = plugin.getConfig().getBoolean("tournament.discord.enabled", false)
                && webhookUrl.startsWith("https://discord.com/api/webhooks/");
        // Recreate client only when URL changes (null-safe)
        if (discord == null || !webhookUrl.equals(discord.getWebhookUrl())) {
            discord = new com.customduels.hooks.DiscordWebhookClient(webhookUrl, log, plugin.getLanguageManager());
        }
        log.info("[Tournament] Config loaded — min-players=" + minPlayers
                + ", max-players=" + maxPlayers
                + ", reg-duration=" + registrationDuration + "s"
                + ", enabled=" + plugin.getConfig().getBoolean("tournament.enabled", false)
                + ", discord=" + discordEnabled);
    }

    // ── Schedule watcher ──────────────────────────────────────────

    /**
     * Checks every minute if a scheduled tournament time has arrived.
     * Only triggers once per configured time slot (tracks last trigger minute).
     */
    private void startScheduleWatcher() {
        final Set<String> firedToday = ConcurrentHashMap.newKeySet();
        scheduleTask = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, () -> {
            if (state != State.IDLE) return;
            if (!plugin.getConfig().getBoolean("tournament.enabled", false)) return;

            final ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
            final String dayName    = now.getDayOfWeek().name(); // e.g. "SATURDAY"
            final String timeNow    = String.format("%02d:%02d", now.getHour(), now.getMinute());

            final var schedule = plugin.getConfig().getMapList("tournament.schedule");
            for (final var entry : schedule) {
                final String day  = String.valueOf(entry.get("day")).toUpperCase();
                final String time = String.valueOf(entry.get("time"));
                if (day.equals(dayName) && time.equals(timeNow)) {
                    final String key = day + "@" + time;
                    if (firedToday.add(key)) {
                        // Reset fired keys at midnight
                        Bukkit.getScheduler().runTaskLater(plugin,
                                () -> firedToday.remove(key), 20L * 60 * 60);
                        Bukkit.getScheduler().runTask(plugin, this::openRegistration);
                    }
                }
            }
        }, 20L, 20L * 60); // every 60 seconds
    }

    // ── Registration ──────────────────────────────────────────────

    public void openRegistration() {
        if (state != State.IDLE) {
            log.warning("[Tournament] openRegistration called while not IDLE — ignored.");
            return;
        }
        state = State.REGISTRATION;
        registrants.clear();
        bracket = null;
        // Reset Discord message ID so each tournament gets its own bracket message
        if (discord != null) discord.resetMessageId();
        // Clear draw-replay counters — matchId numbering restarts at 1 for each new
        // TournamentBracket, so stale entries from a PREVIOUS tournament could
        // collide with an unrelated match in this one (e.g., a single real draw
        // here would incorrectly trigger an immediate coin-flip if matchId=3
        // already had a leftover count of 1 from last time).
        drawAttempts.clear();

        broadcast("tournament.registration.opened",
                "time", String.valueOf(registrationDuration / 60));

        // Schedule close
        countdownTask = Bukkit.getScheduler().runTaskLater(plugin,
                this::closeRegistration, 20L * registrationDuration);
    }

    /** Called by /tournament join */
    public boolean register(final Player player) {
        if (state != State.REGISTRATION) {
            plugin.getLanguageManager().send(player, "tournament.registration.not-open");
            return false;
        }
        if (registrants.size() >= maxPlayers) {
            plugin.getLanguageManager().send(player, "tournament.registration.full");
            return false;
        }
        if (plugin.getDuelManager().getSession(player) != null) {
            plugin.getLanguageManager().send(player, "tournament.registration.in-duel");
            return false;
        }
        if (!registrants.add(player.getUniqueId())) {
            plugin.getLanguageManager().send(player, "tournament.registration.already-registered");
            return false;
        }
        broadcast("tournament.registration.player-joined",
                "player", player.getName(),
                "count", String.valueOf(registrants.size()));
        return true;
    }

    /** Called by /tournament leave */
    public boolean unregister(final Player player) {
        if (state != State.REGISTRATION) {
            plugin.getLanguageManager().send(player, "tournament.registration.not-open");
            return false;
        }
        if (registrants.remove(player.getUniqueId())) {
            plugin.getLanguageManager().send(player, "tournament.registration.left");
            return true;
        }
        plugin.getLanguageManager().send(player, "tournament.registration.not-registered");
        return false;
    }

    private void closeRegistration() {
        if (countdownTask != null) { countdownTask.cancel(); countdownTask = null; }
        if (state != State.REGISTRATION) return;

        // Remove offline players
        registrants.removeIf(uuid -> Bukkit.getPlayer(uuid) == null);

        if (registrants.size() < minPlayers) {
            state = State.IDLE;
            broadcast("tournament.cancelled.not-enough",
                    "min", String.valueOf(minPlayers),
                    "count", String.valueOf(registrants.size()));
            if (discordEnabled) {
                final LanguageManager _lang = plugin.getLanguageManager();
                final String _msg = _lang.getRawf("discord.cancelled-not-enough",
                        "count", String.valueOf(registrants.size()),
                        "min",   String.valueOf(minPlayers));
                Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> discord.announce(_msg));
            }
            return;
        }

        state   = State.WAITING;
        bracket = new TournamentBracket(new ArrayList<>(registrants));

        broadcast("tournament.bracket.generated",
                "count", String.valueOf(bracket.getTotalParticipants()),
                "wait",  String.valueOf(waitBeforeFirst / 60));

        // Post bracket to Discord async
        if (discordEnabled) {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () ->
                    discord.postOrUpdate(bracket, serverName));
        }

        // Schedule first match — notify players
        broadcast("tournament.match.first-in",
                "seconds", String.valueOf(waitBeforeFirst / 60));
        countdownTask = Bukkit.getScheduler().runTaskLater(plugin,
                this::startNextMatch, 20L * waitBeforeFirst);
    }

    // ── Match scheduling ──────────────────────────────────────────

    private void startNextMatch() {
        if (bracket == null) return;

        final TournamentMatch match = bracket.getNextPendingMatch();
        if (match == null) {
            // All matches in current round done — advance
            if (bracket.isCurrentRoundComplete()) {
                if (bracket.isTournamentComplete()) {
                    finishTournament();
                    return;
                }
                bracket.advanceRound();
                executeRoundRewards(); // rewards for eliminated players
                if (discordEnabled) {
                    Bukkit.getScheduler().runTaskAsynchronously(plugin, () ->
                            discord.postOrUpdate(bracket, serverName));
                }
                startNextMatch(); // recurse into new round
            }
            return;
        }

        // Verify both players are online
        final Player p1 = Bukkit.getPlayer(match.getPlayer1());
        final Player p2 = match.getPlayer2() != null ? Bukkit.getPlayer(match.getPlayer2()) : null;

        if (p1 == null || (match.getPlayer2() != null && p2 == null)) {
            // Forfeit absent player
            if (p1 == null && p2 != null) {
                completeMatch(match, match.getPlayer2(), match.getPlayer1(), "offline");
            } else if (p2 == null && p1 != null) {
                completeMatch(match, match.getPlayer1(), match.getPlayer2(), "offline");
            } else {
                // Both offline — cancel tournament
                cancelTournament(null);
            }
            return;
        }

        // Acquire arena BEFORE marking the match IN_PROGRESS. If no arena is free,
        // the match must stay PENDING so getNextPendingMatch() can find it again on
        // retry — marking it in-progress too early would permanently soft-lock the
        // tournament once this was the only remaining pending match in the round.
        final Arena arena = plugin.getArenaManager().acquireArena(1).orElse(null);
        if (arena == null) {
            broadcast("tournament.match.no-arena");
            // Retry in 30s — match is still PENDING, so it will be picked up again
            countdownTask = Bukkit.getScheduler().runTaskLater(plugin,
                    this::startNextMatch, 20L * 30);
            return;
        }

        state = State.IN_PROGRESS;
        match.markInProgress();
        broadcast("tournament.match.starting",
                "p1", p1.getName(), "p2", p2.getName());

        // Start duel via DuelManager
        final DuelSettings settings = DuelSettings.builder()
                .mode(DuelSettings.DuelMode.KIT)
                .randomKit(true)
                .wager(0)
                .build();

        final DuelSession session = plugin.getDuelManager()
                .startTournamentSession(p1, p2, arena, settings);

        if (session != null) {
            activeDuelMap.put(session.getSessionId(), match);
            log.info("[Tournament] Match #" + match.getMatchId()
                    + " started. Session=" + session.getSessionId()
                    + " stored in activeDuelMap.");
        } else {
            log.warning("[Tournament] Failed to start duel for match #" + match.getMatchId()
                    + " — releasing arena and resetting match to retry.");
            // Without this, the arena leaks (never released) AND the match stays
            // stuck IN_PROGRESS forever — getNextPendingMatch() would never find it
            // again, permanently soft-locking the tournament.
            plugin.getArenaManager().releaseArena(arena);
            match.resetForReplay();
            state = State.WAITING;
            countdownTask = Bukkit.getScheduler().runTaskLater(plugin,
                    this::startNextMatch, 20L * 30);
        }
    }

    // ── Duel result callbacks ─────────────────────────────────────

    /**
     * Called by DuelManager.endSession() when a tournament duel concludes normally.
     */
    public void onDuelEnd(final DuelSession session, final UUID winner, final UUID loser) {
        final TournamentMatch match = activeDuelMap.remove(session.getSessionId());
        if (match == null) {
            // Expected for any non-tournament duel — most duels never enter
            // activeDuelMap at all. Not a warning condition; fine-level only.
            log.fine("[Tournament] Session " + session.getSessionId()
                    + " ended (not a tournament match) — ignoring.");
            return;
        }
        completeMatch(match, winner, loser, "combat");
    }

    /**
     * Called by DuelManager.forceEndSession() (admin command).
     * Cancels the match and advances the bracket if possible.
     */
    public void onDuelForceEnd(final DuelSession session) {
        final TournamentMatch match = activeDuelMap.remove(session.getSessionId());
        if (match == null) return;
        log.info("[Tournament] Match #" + match.getMatchId() + " force-ended by admin.");
        // Cancel the match without a winner → advance bracket after delay
        broadcast("tournament.match.admin-cancelled");
        countdownTask = Bukkit.getScheduler().runTaskLater(plugin,
                this::startNextMatch, 20L * delayBetweenMatches);
    }

    /**
     * Called by DuelManager.endSessionDraw() when a tournament match ends in a draw.
     * First draw → 30s delay then replay. Second draw → random winner (coin flip).
     */
    public void onDuelDraw(final DuelSession session) {
        final TournamentMatch match = activeDuelMap.remove(session.getSessionId());
        if (match == null) return; // not a tournament session

        final int attempts = drawAttempts.merge(match.getMatchId(), 1, Integer::sum);

        if (attempts >= 2) {
            // Second draw — coin flip
            drawAttempts.remove(match.getMatchId());
            final UUID winner = Math.random() < 0.5 ? match.getPlayer1() : match.getPlayer2();
            final UUID loser  = winner.equals(match.getPlayer1()) ? match.getPlayer2() : match.getPlayer1();
            broadcast("tournament.match.draw-coinflip",
                    "winner", name(winner), "loser", name(loser));
            // completeMatch runs after the session is fully cleaned up
            Bukkit.getScheduler().runTaskLater(plugin,
                    () -> completeMatch(match, winner, loser, "coin-flip"), 5L);
        } else {
            // First draw — reset match to PENDING, replay via startNextMatch after delay
            // runTaskLater(5L) ensures endSessionDraw finishes cleanup first
            // (arena released, players removed from playerIndex) before we re-queue.
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                match.resetForReplay();
                broadcast("tournament.match.draw-replay",
                        "p1", name(match.getPlayer1()),
                        "p2", name(match.getPlayer2()),
                        "seconds", String.valueOf(delayBetweenMatches));
                // startNextMatch finds the PENDING match and handles arena + delay
                countdownTask = Bukkit.getScheduler().runTaskLater(plugin,
                        this::startNextMatch, 20L * delayBetweenMatches);
            }, 5L);
        }
    }

    /**
     * Called by DuelManager.forfeitSession() when a participant disconnects.
     */
    public void onDuelForfeit(final DuelSession session, final UUID forfeiter) {
        final TournamentMatch match = activeDuelMap.remove(session.getSessionId());
        if (match == null) return;
        final UUID winner = forfeiter.equals(match.getPlayer1())
                ? match.getPlayer2() : match.getPlayer1();
        completeMatch(match, winner, forfeiter, "disconnect");
    }

    private void completeMatch(final TournamentMatch match,
                               final UUID winner, final UUID loser,
                               final String reason) {
        match.markComplete(winner);
        state = bracket.getNextPendingMatch() != null ? State.IN_PROGRESS : State.WAITING;

        final Player winnerP = winner != null ? Bukkit.getPlayer(winner) : null;
        final Player loserP  = loser  != null ? Bukkit.getPlayer(loser)  : null;

        final String winName  = name(winner);
        final String lostName = name(loser);

        // Post match result to Discord
        if (discordEnabled) {
            final String _winner = winName;
            final String _loser  = lostName;
            final String _round  = bracket != null
                    ? roundDisplayName(bracket.getCurrentRoundMatches().size(),
                    bracket.getCurrentRoundIndex() + 1)
                    : "";
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () ->
                    discord.postMatchResult(_winner, _loser, _round));
        }
        broadcast("tournament.match.result",
                "winner", winName, "loser", lostName,
                "reason", reason.equals("disconnect")
                        ? plugin.getLanguageManager().getRaw("tournament.match.reason-dc") : "");

        // Update Discord async
        if (discordEnabled) {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () ->
                    discord.postOrUpdate(bracket, serverName));
        }

        if (bracket.isCurrentRoundComplete()) {
            if (bracket.isTournamentComplete()) {
                finishTournament();
                return;
            }
            bracket.advanceRound();
            executeRoundRewards();
        }

        // Broadcast next match countdown
        if (!bracket.isTournamentComplete()) {
            broadcast("tournament.match.next-in",
                    "seconds", String.valueOf(delayBetweenMatches));
        }
        // Schedule next match
        countdownTask = Bukkit.getScheduler().runTaskLater(plugin,
                this::startNextMatch, 20L * delayBetweenMatches);
    }

    // ── Tournament end ────────────────────────────────────────────

    private void finishTournament() {
        final UUID champion = bracket.getChampion();
        state = State.IDLE;
        log.info("[Tournament] finishTournament called. Champion=" + name(champion));

        broadcast("tournament.champion", "player", name(champion));

        // Give finalist (loser of the final) their reward
        final java.util.List<TournamentMatch> finalMatches = bracket.getCurrentRoundMatches();
        if (!finalMatches.isEmpty() && finalMatches.get(0).getLoser() != null) {
            executeRewardsForRound("final", List.of(finalMatches.get(0).getLoser()));
        }
        // Execute champion rewards
        executeRewardsForRound("champion", List.of(champion));

        if (discordEnabled) {
            final java.util.List<String> semifinalists = new java.util.ArrayList<>();
            final String[] secondPlace = {null};
            if (bracket.getAllRounds().size() >= 1) {
                final java.util.List<TournamentMatch> finalRound =
                        bracket.getAllRounds().get(bracket.getAllRounds().size() - 1);
                if (!finalRound.isEmpty() && finalRound.get(0).getLoser() != null)
                    secondPlace[0] = name(finalRound.get(0).getLoser());
                if (bracket.getAllRounds().size() >= 2) {
                    bracket.getAllRounds().get(bracket.getAllRounds().size() - 2)
                            .stream().map(TournamentMatch::getLoser)
                            .filter(java.util.Objects::nonNull)
                            .map(TournamentManager::name)
                            .forEach(semifinalists::add);
                }
            }
            final String _champion = name(champion);
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                discord.postOrUpdate(bracket, serverName);
                discord.postPrizes(_champion, semifinalists, secondPlace[0]);
            });
        }

        registrants.clear();
        activeDuelMap.clear();
    }

    /** Admin cancel */
    public void cancelTournament(final Player admin) {
        if (countdownTask != null) { countdownTask.cancel(); countdownTask = null; }
        state = State.IDLE;
        registrants.clear();
        activeDuelMap.clear();
        bracket = null;
        broadcast("tournament.cancelled.admin",
                "admin", admin != null ? admin.getName() : "Console");
    }

    // ── Rewards ───────────────────────────────────────────────────

    /**
     * Gives round-end rewards to players eliminated in the JUST-COMPLETED round.
     * The current round has already advanced when this is called.
     */
    private void executeRoundRewards() {
        if (bracket == null) return;
        final int prevIdx = bracket.getCurrentRoundIndex() - 1;
        if (prevIdx < 0) return;
        final List<TournamentMatch> prevRound = bracket.getAllRounds().get(prevIdx);
        // Use match count to determine round name — independent of total rounds
        final String roundName = roundNameByMatchCount(prevRound.size());

        final List<UUID> losers = prevRound.stream()
                .map(TournamentMatch::getLoser)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());

        executeRewardsForRound(roundName, losers);
    }

    /** Returns the config key used in tournament.rewards.<key> */
    private static String roundNameByMatchCount(final int matchCount) {
        final int players = matchCount * 2;
        return switch (players) {
            case 2  -> "final";
            case 4  -> "semi-final";
            case 8  -> "quarter-final";
            case 16 -> "round-of-16";
            case 32 -> "round-of-32";
            case 64 -> "round-of-64";
            default -> "round-of-" + players;
        };
    }

    /**
     * Returns a human-readable round label for chat/Discord display.
     * Reuses the same {@code discord.round.*} keys as {@link
     * com.customduels.hooks.DiscordWebhookClient} so the wording stays
     * consistent and follows the server's configured language.
     */
    private String roundDisplayName(final int matchCount, final int roundNumber) {
        final LanguageManager lang = plugin.getLanguageManager();
        final int players = matchCount * 2;
        return switch (players) {
            case 2  -> lang.getRaw("discord.round.final");
            case 4  -> lang.getRaw("discord.round.semi-final");
            case 8  -> lang.getRaw("discord.round.quarter-final");
            case 16 -> lang.getRaw("discord.round.round-of-16");
            default -> lang.getRawf("discord.round.generic", "num", String.valueOf(roundNumber));
        };
    }

    private void executeRewardsForRound(final String roundName, final List<UUID> players) {
        final List<String> commands = plugin.getConfig()
                .getStringList("tournament.rewards." + roundName);
        log.fine("[Tournament] executeRewards round='" + roundName
                + "' players=" + players.stream().map(TournamentManager::name)
                .collect(java.util.stream.Collectors.toList())
                + " commands=" + commands.size());
        if (commands.isEmpty()) {
            log.warning("[Tournament] No rewards configured for round '" + roundName
                    + "'. Check tournament.rewards." + roundName + " in config.yml");
            return;
        }

        for (final UUID uuid : players) {
            final String playerName = name(uuid);
            final java.util.List<String> resolved = new java.util.ArrayList<>();
            for (final String cmd : commands) {
                String r = cmd.replace("{player}", playerName).trim();
                if (r.startsWith("/")) r = r.substring(1);
                resolved.add(r);
            }
            final org.bukkit.entity.Player online = Bukkit.getPlayer(uuid);
            if (online != null && !online.isDead()) {
                // Online and alive — give immediately
                resolved.forEach(r -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), r));
            } else {
                // Dead or offline — queue rewards.
                // Dead players: delivered in DuelCombatListener.scheduleRestore() AFTER
                //   inventory is restored from cache, so items don't get wiped.
                // Offline players: delivered on next login via PlayerJoinEvent.
                pendingRewards.computeIfAbsent(uuid, k -> new java.util.ArrayList<>())
                        .addAll(resolved);
                log.info("[Tournament] Queued " + resolved.size() + " reward(s) for "
                        + (online != null ? "dead" : "offline") + " player " + name(uuid));
            }
        }
    }

    /**
     * Deliver queued rewards immediately (no extra delay).
     * Called from DuelCombatListener.scheduleRestore() AFTER inventory is restored,
     * so item rewards land in the correct final inventory.
     */
    public void deliverPendingRewardsNow(final org.bukkit.entity.Player player) {
        final java.util.List<String> cmds = pendingRewards.remove(player.getUniqueId());
        if (cmds == null || cmds.isEmpty()) return;
        log.info("[Tournament] Delivering " + cmds.size()
                + " queued reward(s) to " + player.getName() + " (post-restore)");
        cmds.forEach(r -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), r));
        plugin.getLanguageManager().send(player, "tournament.reward.pending",
                "count", String.valueOf(cmds.size()));
    }

    /**
     * Called by PlayerConnectionListener on join.
     * Delivers any tournament rewards queued while the player was offline.
     */
    public void deliverPendingRewards(final org.bukkit.entity.Player player) {
        final java.util.List<String> cmds = pendingRewards.remove(player.getUniqueId());
        if (cmds == null || cmds.isEmpty()) return;
        log.info("[Tournament] Delivering " + cmds.size()
                + " pending reward(s) to " + player.getName());
        plugin.getServer().getScheduler().runTaskLater(plugin,
                () -> cmds.forEach(r -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), r)),
                20L);
        plugin.getLanguageManager().send(player, "tournament.reward.pending",
                "count", String.valueOf(cmds.size()));
    }

    private static String getRoundName(final int roundIdx, final int totalRounds) {
        final int fromEnd = totalRounds - 1 - roundIdx;
        return switch (fromEnd) {
            case 0 -> "final";
            case 1 -> "semi-final";
            case 2 -> "quarter-final";
            case 3 -> "round-of-16";
            case 4 -> "round-of-32";
            default -> "round-" + (roundIdx + 1);
        };
    }

    // ── Public queries ────────────────────────────────────────────

    public State              getState()        { return state;       }
    public int                getRegistrantCount() { return registrants.size(); }
    public boolean            isRegistered(UUID uuid) { return registrants.contains(uuid); }
    public TournamentBracket  getBracket()      { return bracket;     }
    public Set<UUID>          getRegistrants()  { return Collections.unmodifiableSet(registrants); }

    public boolean isInActiveTournamentMatch(final UUID uuid) {
        return activeDuelMap.values().stream().anyMatch(m -> m.involves(uuid));
    }

    // ── Helpers ───────────────────────────────────────────────────

    private void broadcast(final String key, final String... replacements) {
        final net.kyori.adventure.text.Component comp = plugin.getLanguageManager().getf(key, replacements);
        Bukkit.getOnlinePlayers().forEach(p -> p.sendMessage(comp));
    }




    private static String name(final UUID uuid) {
        if (uuid == null) return "TBD";
        final var p = Bukkit.getOfflinePlayer(uuid);
        return p.getName() != null ? p.getName() : uuid.toString().substring(0, 8);
    }

    private static boolean nonNull(final Object o) { return o != null; }

    public void shutdown() {
        if (scheduleTask  != null) scheduleTask.cancel();
        if (countdownTask != null) countdownTask.cancel();
    }
}