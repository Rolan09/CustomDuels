package com.customduels.commands;

import com.customduels.CustomDuels;
import com.customduels.managers.*;
import com.customduels.objects.Arena;
import com.customduels.objects.DuelRequest;
import com.customduels.objects.DuelSession;
import com.customduels.objects.Party;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Handles the {@code /duel} command and all its subcommands.
 *
 * <h3>Subcommand routing</h3>
 * <pre>
 * /duel [player] [wager]         → challenge a player (opens GUI)
 * /duel accept                   → accept incoming duel request
 * /duel reject                   → decline incoming duel request
 * /duel ignore [player]          → toggle ignore (blocks their requests)
 * /duel reload              [A]  → hot-reload all configs
 * /duel admin create [name] [A]  → create arena
 * /duel admin setpos1 [name] [A] → set region corner 1
 * /duel admin setpos2 [name] [A] → set region corner 2
 * /duel admin setspawn [name] [team] [slot] [A] → set spawn point
 * </pre>
 * [A] = requires {@code customduels.admin} permission.
 */
public final class DuelCommand implements CommandExecutor, TabCompleter {

    private final CustomDuels        plugin;
    private final LanguageManager    lang;
    private final DuelManager        duelManager;
    private final PartyManager       partyManager;
    private final ArenaManager       arenaManager;
    private final IgnoreManager      ignoreManager;
    private final InventoryCacheManager invManager;

    public DuelCommand(final CustomDuels plugin) {
        this.plugin       = plugin;
        this.lang         = plugin.getLanguageManager();
        this.duelManager  = plugin.getDuelManager();
        this.partyManager = plugin.getPartyManager();
        this.arenaManager = plugin.getArenaManager();
        this.ignoreManager = plugin.getIgnoreManager();
        this.invManager   = plugin.getInventoryCacheManager();
    }

    // ═══════════════════════════════════════════════════════════════
    //  onCommand
    // ═══════════════════════════════════════════════════════════════

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (args.length == 0) {
            lang.send(sender, "general.invalid-usage", "usage", "/" + label + " " + lang.getRaw("usage.args.player-wager"));
            return true;
        }

        final String sub = args[0].toLowerCase(Locale.ROOT);

        // ── Admin-accessible from console ─────────────────────────
        if (sub.equals("reload")) return handleReload(sender);
        if (sub.equals("admin"))  return handleAdmin(sender, args);

        // ── Player-only below ─────────────────────────────────────
        if (!(sender instanceof final Player player)) {
            lang.send(sender, "general.player-only");
            return true;
        }

        return switch (sub) {
            case "accept"   -> { if (args.length > 1) handleAcceptFrom(player, args[1]);
            else handleAccept(player); yield true; }
            case "reject"   -> handleReject(player);
            case "ignore"   -> handleIgnore(player, args);
            case "unignore" -> handleUnignore(player, args);
            case "ignorelist" -> handleIgnoreList(player);
            case "cancel"   -> handleCancel(player);
            case "bets"     -> handleBetsList(player);
            case "bet"      -> handlePlaceBet(player, args);
            case "spectate",
                 "watch"    -> handleSpectate(player, args);
            case "leave"    -> handleLeave(player);
            case "help"     -> handleHelp(player);
            default         -> handleChallenge(player, args);
        };
    }

    // ═══════════════════════════════════════════════════════════════
    //  /duel [player] [wager]
    // ═══════════════════════════════════════════════════════════════

    private boolean handleChallenge(final Player sender, final String[] args) {
        if (!sender.hasPermission("customduels.player")) {
            lang.send(sender, "general.no-permission"); return true;
        }
        // ── Pre-checks ────────────────────────────────────────────
        if (duelManager.isInDuel(sender)) {
            lang.send(sender, "duel.request.you-in-duel"); return true;
        }
        if (invManager.hasShulkerBox(sender)) {
            lang.send(sender, "duel.shulker-blocked"); return true;
        }
        // Also check the sender's party members for shulkers.
        final var sParty = partyManager.getParty(sender);
        if (sParty.isPresent()) {
            for (final java.util.UUID mid : sParty.get().getMembers()) {
                if (mid.equals(sender.getUniqueId())) continue;
                final Player mp = Bukkit.getPlayer(mid);
                if (mp != null && invManager.hasShulkerBox(mp)) {
                    lang.send(sender, "duel.shulker-blocked-party", "player", mp.getName()); return true;
                }
            }
        }

        // ── Find target ───────────────────────────────────────────
        final Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            lang.send(sender, "general.player-not-found", "player", args[0]); return true;
        }
        if (target.equals(sender)) {
            lang.send(sender, "duel.request.self"); return true;
        }
        if (duelManager.isInDuel(target)) {
            lang.send(sender, "duel.request.target-in-duel", "target", target.getName()); return true;
        }
        // Check ignore: has target blocked sender?
        if (ignoreManager.isIgnoredBy(sender.getUniqueId(), target.getUniqueId())) {
            lang.send(sender, "duel.request.target-ignored-you"); return true;
        }
        // A sender may only have one outgoing request at a time, regardless of target.
        if (duelManager.hasOutgoingRequest(sender.getUniqueId())) {
            lang.send(sender, "duel.request.already-sent-other"); return true;
        }

        // ── Parse wager ───────────────────────────────────────────
        double wager = 0.0;
        if (args.length > 1) {
            try {
                wager = Double.parseDouble(args[1]);
                if (wager < 0) { lang.send(sender, "duel.wager.invalid"); return true; }
                if (wager > 0 && !plugin.getConfig().getBoolean("betting.participant-wagers", true)) {
                    lang.send(sender, "duel.wager.disabled"); return true;
                }
            } catch (final NumberFormatException e) {
                lang.send(sender, "duel.wager.invalid"); return true;
            }
            if (wager > 0 && !plugin.hasEconomy()) {
                lang.send(sender, "duel.wager.no-economy"); return true;
            }
            if (wager > 0 && plugin.getEconomy().getBalance(sender) < wager) {
                lang.send(sender, "duel.wager.insufficient-funds",
                        "amount", fmt(wager),
                        "balance", fmt(plugin.getEconomy().getBalance(sender)));
                return true;
            }
        }

        // ── Resolve party matchup ─────────────────────────────────
        final PartyManager.MatchupType matchup = partyManager.resolveMatchupType(sender, target);
        final Party senderParty = partyManager.getParty(sender).orElse(null);
        final Party targetParty = partyManager.getParty(target).orElse(null);

        switch (matchup) {
            case SIZE_MISMATCH -> {
                lang.send(sender, "duel.party.size-mismatch"); return true;
            }
            case TARGET_NOT_LEADER -> {
                // Target is in a party but not the leader — allow 1v1 anyway
            }
            case SENDER_NOT_LEADER -> {
                // Sender is in a party but not the leader — 1v1 only, party not involved
            }
            default -> { /* ONE_VS_ONE or PARTY_VS_PARTY — proceed */ }
        }

        // ── Open configuration GUI ────────────────────────────────
        duelManager.openGui(sender, target, wager, matchup,
                matchup == PartyManager.MatchupType.PARTY_VS_PARTY ? senderParty : null,
                matchup == PartyManager.MatchupType.PARTY_VS_PARTY ? targetParty : null);
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  /duel accept
    // ═══════════════════════════════════════════════════════════════

    private boolean handleAccept(final Player player) {
        if (!player.hasPermission("customduels.player")) {
            lang.send(player, "general.no-permission"); return true;
        }
        if (duelManager.isInDuel(player)) {
            lang.send(player, "duel.request.you-in-duel"); return true;
        }
        if (!duelManager.hasPendingRequest(player.getUniqueId())) {
            lang.send(player, "duel.request.no-incoming"); return true;
        }
        final int count = duelManager.pendingRequestCount(player.getUniqueId());
        if (count > 1) {
            // Multiple incoming — list senders, ask to specify
            lang.send(player, "duel.request.multiple-incoming");
            duelManager.getAllPendingRequests(player.getUniqueId()).forEach(r ->
                    player.sendMessage(net.kyori.adventure.text.Component.text(
                            "  §7/duel accept " + r.getSenderName())));
            return true;
        }
        if (invManager.hasShulkerBox(player)) {
            lang.send(player, "duel.shulker-blocked"); return true;
        }
        final DuelRequest req = duelManager.getPendingRequest(player.getUniqueId());
        if (req != null) {
            final Player sender = Bukkit.getPlayer(req.getSenderUuid());
            if (sender != null) lang.send(sender, "duel.accepted.sender", "target", player.getName());
        }
        lang.send(player, "duel.accepted.you", "sender",
                req == null ? "?" : req.getSenderName());
        duelManager.acceptRequest(player);
        return true;
    }

    private boolean handleAcceptFrom(final Player player, final String senderName) {
        if (!player.hasPermission("customduels.player")) {
            lang.send(player, "general.no-permission"); return true;
        }
        if (duelManager.isInDuel(player)) {
            lang.send(player, "duel.request.you-in-duel"); return true;
        }
        final org.bukkit.OfflinePlayer op = Bukkit.getOfflinePlayerIfCached(senderName);
        if (op == null) {
            lang.send(player, "general.player-not-found", "player", senderName); return true;
        }
        final com.customduels.objects.DuelRequest req =
                duelManager.getPendingRequestFrom(player.getUniqueId(), op.getUniqueId());
        if (req == null) {
            lang.send(player, "duel.request.no-request-from", "player", senderName); return true;
        }
        if (invManager.hasShulkerBox(player)) {
            lang.send(player, "duel.shulker-blocked"); return true;
        }
        final Player sender = Bukkit.getPlayer(req.getSenderUuid());
        if (sender != null) lang.send(sender, "duel.accepted.sender", "target", player.getName());
        lang.send(player, "duel.accepted.you", "sender", req.getSenderName());
        duelManager.acceptRequestFrom(player, op.getUniqueId());
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  /duel reject
    // ═══════════════════════════════════════════════════════════════

    private boolean handleReject(final Player player) {
        duelManager.rejectRequest(player);
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  /duel ignore [player]
    // ═══════════════════════════════════════════════════════════════

    private boolean handleIgnore(final Player player, final String[] args) {
        if (!player.hasPermission("customduels.player")) {
            lang.send(player, "general.no-permission"); return true;
        }
        if (args.length < 2) {
            lang.send(player, "general.invalid-usage", "usage", lang.getRaw("usage.duel-ignore")); return true;
        }
        final String targetName = args[1];
        if (player.getName().equalsIgnoreCase(targetName)) {
            lang.send(player, "ignore.self"); return true;
        }

        // Fast path: target is online — no lookup needed at all
        final Player onlineTarget = Bukkit.getPlayerExact(targetName);
        if (onlineTarget != null) {
            applyIgnoreToggle(player, onlineTarget.getUniqueId(), targetName);
            return true;
        }

        // Target offline — resolve UUID OFF the main thread.
        // Bukkit.getOfflinePlayer(String) can trigger a blocking Mojang API
        // HTTP request if the name isn't in the local usercache — running
        // this on the main thread would freeze the ENTIRE server for every
        // player until that request completes (sometimes several seconds).
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            @SuppressWarnings("deprecation")
            final var offline = Bukkit.getOfflinePlayer(targetName);
            final UUID resolvedUuid = offline.hasPlayedBefore() ? offline.getUniqueId() : null;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!player.isOnline()) return;
                if (resolvedUuid == null) {
                    lang.send(player, "general.player-not-found", "player", targetName);
                    return;
                }
                applyIgnoreToggle(player, resolvedUuid, targetName);
            });
        });
        return true;
    }

    private void applyIgnoreToggle(final Player player, final UUID targetUUID, final String targetName) {
        final boolean nowIgnored = ignoreManager.toggleIgnore(player.getUniqueId(), targetUUID);
        if (nowIgnored) {
            lang.send(player, "ignore.added",   "player", targetName);
        } else {
            lang.send(player, "ignore.removed", "player", targetName);
        }
    }

    private void applyUnignore(final Player player, final UUID targetUUID, final String targetName) {
        final boolean removed = ignoreManager.removeIgnore(player.getUniqueId(), targetUUID);
        if (removed) lang.send(player, "ignore.removed",     "player", targetName);
        else         lang.send(player, "ignore.not-ignored", "player", targetName);
    }

    // ═══════════════════════════════════════════════════════════════
    //  /duel reload  (admin)
    // ═══════════════════════════════════════════════════════════════

    private boolean handleReload(final CommandSender sender) {
        if (!sender.hasPermission("customduels.admin")) {
            lang.send(sender, "general.no-permission"); return true;
        }
        plugin.reload();
        lang.send(sender, "plugin.reloaded");
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  /duel admin ...  (admin)
    // ═══════════════════════════════════════════════════════════════

    private boolean handleAdmin(final CommandSender sender, final String[] args) {
        if (!sender.hasPermission("customduels.admin")) {
            lang.send(sender, "general.no-permission"); return true;
        }
        if (args.length < 2) {
            lang.send(sender, "general.see-admin-help");
            return true;
        }

        final String action = args[1].toLowerCase(Locale.ROOT);
        return switch (action) {
            case "create"   -> handleArenaCreate(sender, args);
            case "setpos1"  -> handleSetPos(sender, args, 1);
            case "setpos2"  -> handleSetPos(sender, args, 2);
            case "setspawn" -> handleSetSpawn(sender, args);
            case "forceend"    -> handleForceEnd(sender, args);
            case "setspec"     -> handleSetSpec(sender, args);
            case "delete"      -> handleDeleteArena(sender, args);
            case "forceendall" -> handleForceEndAll(sender);
            case "arenalist"   -> handleArenaList(sender);
            case "rating"      -> handleRatingAdjust(sender, args);
            case "help"        -> handleAdminHelp(sender);
            default -> { lang.send(sender, "general.see-admin-help"); yield true; }
        };
    }

    private boolean handleArenaCreate(final CommandSender sender, final String[] args) {
        if (args.length < 3) {
            lang.send(sender, "general.invalid-usage", "usage", lang.getRaw("usage.duel-admin-create")); return true;
        }
        final String name = args[2].toLowerCase(Locale.ROOT);
        arenaManager.createArena(name).ifPresentOrElse(
                arena -> lang.send(sender, "arena.created", "name", name),
                ()    -> lang.send(sender, "arena.already-exists", "name", name));
        return true;
    }

    private boolean handleSetPos(final CommandSender sender, final String[] args,
                                 final int posNumber) {
        if (!(sender instanceof final Player player)) {
            lang.send(sender, "general.player-only"); return true;
        }
        if (args.length < 3) {
            lang.send(sender, "general.invalid-usage",
                    "usage", "/duel admin setpos" + posNumber + " " + lang.getRaw("usage.args.arena")); return true;
        }
        final String name = args[2].toLowerCase(Locale.ROOT);
        if (arenaManager.getArena(name).isEmpty()) {
            lang.send(player, "arena.not-found", "name", name); return true;
        }

        final boolean ok = posNumber == 1
                ? arenaManager.setPos1(name, player.getLocation())
                : arenaManager.setPos2(name, player.getLocation());

        if (ok) {
            final var loc = player.getLocation();
            lang.send(player, "arena.pos" + posNumber + "-set",
                    "name", name,
                    "x", String.valueOf(loc.getBlockX()),
                    "y", String.valueOf(loc.getBlockY()),
                    "z", String.valueOf(loc.getBlockZ()));
        } else {
            lang.send(player, "arena.not-found", "name", name);
        }
        return true;
    }

    private boolean handleSetSpawn(final CommandSender sender, final String[] args) {
        if (!(sender instanceof final Player player)) {
            lang.send(sender, "general.player-only"); return true;
        }
        if (args.length < 5) {
            lang.send(sender, "general.invalid-usage",
                    "usage", lang.getRaw("usage.duel-admin-setspawn")); return true;
        }
        final String arenaName = args[2].toLowerCase(Locale.ROOT);
        final String team      = args[3].toLowerCase(Locale.ROOT);
        if (!team.equals(Arena.TEAM1) && !team.equals(Arena.TEAM2)) {
            lang.send(player, "arena.invalid-team"); return true;
        }
        int slot;
        try {
            slot = Integer.parseInt(args[4]);
            if (slot < 1) throw new NumberFormatException();
        } catch (final NumberFormatException e) {
            lang.send(player, "general.invalid-usage",
                    "usage", lang.getRaw("usage.duel-admin-setspawn-slot")); return true;
        }

        if (arenaManager.setSpawn(arenaName, team, slot, player.getLocation())) {
            lang.send(player, "arena.spawn-set",
                    "name", arenaName, "team", team, "slot", String.valueOf(slot));
        } else {
            lang.send(player, "arena.not-found", "name", arenaName);
        }
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  /duel spectate <arena>
    // ═══════════════════════════════════════════════════════════════

    private boolean handleSpectate(final Player player, final String[] args) {
        // Permission: customduels.spectate (separate from general player perms)
        if (!player.hasPermission("customduels.spectate")) { lang.send(player, "general.no-permission"); return true; }
        if (args.length < 2) { lang.send(player, "general.invalid-usage", "usage", lang.getRaw("usage.duel-spectate")); return true; }
        // Block players who are themselves mid-duel — without this, a player
        // could abandon their own fight by teleporting into spectator mode
        // (no forfeit triggers, no inventory loss, opponent left fighting an
        // empty arena indefinitely).
        if (duelManager.isInDuel(player)) { lang.send(player, "duel.request.you-in-duel"); return true; }
        if (plugin.getSpectatorManager().isSpectating(player)) { lang.send(player, "duel.spectate.already-spectating"); return true; }

        // Spectate by ARENA name, not by player nickname — lets you watch
        // a specific fight without needing to know who's in it.
        final var arenaOpt = arenaManager.getArena(args[1]);
        if (arenaOpt.isEmpty()) { lang.send(player, "duel.spectate.arena-not-found", "arena", args[1]); return true; }

        final var session = duelManager.getSessionForArena(arenaOpt.get());
        if (session == null) { lang.send(player, "duel.spectate.arena-empty", "arena", args[1]); return true; }

        final var specPoint = session.getArena().getSpecPoint();
        if (specPoint.isEmpty()) { lang.send(player, "duel.spectate.no-spec-point"); return true; }

        plugin.getSpectatorManager().startSpectating(player, session, specPoint.get());
        return true;
    }

    private boolean handleLeave(final Player player) {
        if (!plugin.getSpectatorManager().isSpectating(player)) {
            lang.send(player, "duel.spectate.stopped"); return true;
        }
        plugin.getSpectatorManager().stopSpectating(player);
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  /duel admin forceend <player>
    // ═══════════════════════════════════════════════════════════════

    private boolean handleForceEnd(final CommandSender sender, final String[] args) {
        if (args.length < 3) { lang.send(sender, "general.invalid-usage", "usage", lang.getRaw("usage.duel-admin-forceend")); return true; }
        final Player target = Bukkit.getPlayerExact(args[2]);
        if (target == null) { lang.send(sender, "general.player-not-found", "player", args[2]); return true; }
        final var session = duelManager.getSession(target);
        if (session == null) { lang.send(sender, "duel.admin.not-in-duel", "player", target.getName()); return true; }
        duelManager.forceEndSession(session);
        lang.send(sender, "duel.admin.force-ended", "player", target.getName());
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  /duel admin setspec <arena>
    // ═══════════════════════════════════════════════════════════════

    private boolean handleSetSpec(final CommandSender sender, final String[] args) {
        if (!(sender instanceof final Player player)) { lang.send(sender, "general.player-only"); return true; }
        if (args.length < 3) { lang.send(sender, "general.invalid-usage", "usage", lang.getRaw("usage.duel-admin-setspec")); return true; }
        final String name = args[2].toLowerCase(java.util.Locale.ROOT);
        if (arenaManager.setSpecPoint(name, player.getLocation())) {
            lang.send(player, "duel.spectate.spec-point-set", "name", name);
        } else {
            lang.send(player, "arena.not-found", "name", name);
        }
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  /duel admin delete <arena>
    // ═══════════════════════════════════════════════════════════════

    private boolean handleDeleteArena(final CommandSender sender, final String[] args) {
        if (args.length < 3) {
            lang.send(sender, "general.invalid-usage", "usage", lang.getRaw("usage.duel-admin-delete"));
            return true;
        }
        final String name = args[2].toLowerCase(java.util.Locale.ROOT);
        if (plugin.getArenaManager().deleteArena(name)) {
            lang.send(sender, "arena.deleted", "name", name);
        } else {
            // Either not found, or arena is currently in use
            lang.send(sender, "arena.not-found", "name", name);
        }
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  /duel admin forceendall
    // ═══════════════════════════════════════════════════════════════

    private boolean handleForceEndAll(final CommandSender sender) {
        final int count = duelManager.forceEndAllSessions();
        lang.send(sender, "duel.admin.force-ended-all", "count", String.valueOf(count));
        return true;
    }

    // /duel cancel
    private boolean handleCancel(final Player player) {
        if (!duelManager.cancelOwnRequest(player.getUniqueId())) {
            lang.send(player, "duel.request.no-outgoing");
        }
        return true;
    }

    // /duel unignore <player>
    private boolean handleUnignore(final Player player, final String[] args) {
        if (args.length < 2) { lang.send(player, "general.invalid-usage", "usage", lang.getRaw("usage.duel-unignore")); return true; }
        final String targetName = args[1];

        // Fast path: target is online — UUID is already known, no lookup needed
        final Player onlineTarget = Bukkit.getPlayerExact(targetName);
        if (onlineTarget != null) {
            applyUnignore(player, onlineTarget.getUniqueId(), targetName);
            return true;
        }

        // Target offline — resolve OFF the main thread. Bukkit.getOfflinePlayer(String)
        // can trigger a blocking Mojang API request, freezing the whole server.
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            @SuppressWarnings("deprecation")
            final var offline = Bukkit.getOfflinePlayer(targetName);
            final UUID resolvedUuid = offline.getUniqueId();
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!player.isOnline()) return;
                applyUnignore(player, resolvedUuid, targetName);
            });
        });
        return true;
    }

    // /duel ignorelist
    private boolean handleIgnoreList(final Player player) {
        final java.util.Set<java.util.UUID> list = plugin.getIgnoreManager().getIgnoreList(player.getUniqueId());
        if (list.isEmpty()) { lang.send(player, "ignore.list-empty"); return true; }
        player.sendMessage(lang.get("ignore.list-header"));
        list.forEach(uuid -> {
            final String name = org.bukkit.Bukkit.getOfflinePlayer(uuid).getName();
            player.sendMessage(lang.getf("ignore.list-entry", "player", name != null ? name : uuid.toString().substring(0,8)));
        });
        return true;
    }

    // /duel admin arenalist
    private boolean handleArenaList(final CommandSender sender) {
        final var arenas = plugin.getArenaManager().getAllArenas();
        if (arenas.isEmpty()) { lang.send(sender, "arena.list-empty"); return true; }
        sender.sendMessage(lang.get("arena.list-header"));
        arenas.forEach(a -> {
            if (a.isOccupied()) {
                final var session = plugin.getDuelManager().getSessionForArena(a);
                final String players = session == null ? "?" :
                        session.getAllPlayers().stream()
                                .map(u -> { final var p = org.bukkit.Bukkit.getPlayer(u); return p != null ? p.getName() : u.toString().substring(0,8); })
                                .collect(java.util.stream.Collectors.joining(", "));
                sender.sendMessage(lang.getf("arena.list-entry-busy", "name", a.getName(), "players", players));
            } else {
                sender.sendMessage(lang.getf("arena.list-entry-free", "name", a.getName()));
            }
        });
        return true;
    }

    // /duel bets — list active duels with odds
    private boolean handleBetsList(final Player player) {
        final var pools = plugin.getBettingManager().getActivePools();
        if (pools.isEmpty()) { lang.send(player, "betting.no-matches"); return true; }
        player.sendMessage(lang.get("betting.list-header"));
        pools.forEach(pool -> {
            player.sendMessage(lang.getf("betting.list-entry",
                    "player1", pool.rep1Name(),
                    "odds1",   com.customduels.managers.BettingManager.fmt(pool.odds1()),
                    "player2", pool.rep2Name(),
                    "odds2",   com.customduels.managers.BettingManager.fmt(pool.odds2()),
                    "rating1", String.valueOf(pool.rating1()),
                    "rating2", String.valueOf(pool.rating2())));
        });
        return true;
    }

    // /duel bet <player> <amount>
    private boolean handlePlaceBet(final Player player, final String[] args) {
        if (args.length < 3) {
            lang.send(player, "general.invalid-usage", "usage", lang.getRaw("usage.duel-bet"));
            return true;
        }
        final double amount;
        try {
            amount = Double.parseDouble(args[2]);
            if (amount <= 0) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            lang.send(player, "duel.wager.invalid"); return true;
        }
        final var result = plugin.getBettingManager().placeBet(player, args[1], amount);
        switch (result) {
            case SUCCESS            -> lang.send(player, "betting.placed",
                    "target", args[1],
                    "amount", com.customduels.managers.BettingManager.fmt(amount));
            case NO_ECONOMY         -> lang.send(player, "duel.wager.no-economy");
            case NO_DUEL            -> lang.send(player, "betting.no-duel", "player", args[1]);
            case IS_PARTICIPANT     -> lang.send(player, "betting.is-participant");
            case ALREADY_BETTING    -> lang.send(player, "betting.already-betting");
            case SAME_PARTY         -> lang.send(player, "betting.same-party");
            case INSUFFICIENT_FUNDS -> lang.send(player, "duel.wager.insufficient-funds",
                    "amount", com.customduels.managers.BettingManager.fmt(amount),
                    "balance", com.customduels.managers.BettingManager.fmt(plugin.getEconomy().getBalance(player)));
            case EXCEEDS_LIMIT      -> {
                double max = plugin.getConfig().getDouble("betting.max-bet", 10_000.0);
                lang.send(player, "betting.exceeds-limit", "max", com.customduels.managers.BettingManager.fmt(max));
            }
            case BETTING_CLOSED     -> lang.send(player, "betting.closed");
        }
        return true;
    }

    // /duel admin rating <player> <+/-amount>
    private boolean handleRatingAdjust(final CommandSender sender, final String[] args) {
        if (args.length < 4) {
            lang.send(sender, "general.invalid-usage", "usage", lang.getRaw("usage.duel-admin-rating"));
            return true;
        }
        final String targetName = args[2];
        final int delta;
        try {
            delta = Integer.parseInt(args[3].replace("+", ""));
        } catch (NumberFormatException e) {
            lang.send(sender, "general.invalid-usage", "usage", lang.getRaw("usage.duel-admin-rating"));
            return true;
        }

        final Player target = Bukkit.getPlayerExact(targetName);
        if (target != null) {
            // Fast path — target online, UUID already known
            applyRatingAdjust(sender, target.getUniqueId(), targetName, delta, target);
            return true;
        }

        // Target offline — resolve UUID OFF the main thread. Bukkit.getOfflinePlayer(String)
        // can trigger a blocking Mojang API request, freezing the whole server for everyone
        // until it returns — unacceptable for a simple admin command.
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            @SuppressWarnings("deprecation")
            final var offline = Bukkit.getOfflinePlayer(targetName);
            final java.util.UUID resolvedUuid = offline.getUniqueId();
            Bukkit.getScheduler().runTask(plugin, () -> {
                // If sender was a Player, make sure they're still online before messaging.
                // Console senders are always valid to message.
                if (sender instanceof Player p && !p.isOnline()) return;
                applyRatingAdjust(sender, resolvedUuid, targetName, delta, null);
            });
        });
        return true;
    }

    private void applyRatingAdjust(final CommandSender sender, final java.util.UUID targetUuid,
                                   final String targetName, final int delta, final Player targetIfOnline) {
        plugin.getRatingManager().adjustRating(targetUuid, delta, newRating -> {
            if (newRating == -1) {
                lang.send(sender, "general.player-not-found", "player", targetName);
                return;
            }
            lang.send(sender, "duel.admin.rating-adjusted",
                    "player", targetName,
                    "delta",  (delta >= 0 ? "+" : "") + delta,
                    "new",    String.valueOf(newRating));
            if (targetIfOnline != null && targetIfOnline.isOnline())
                lang.send(targetIfOnline, "duel.admin.rating-adjusted-notify",
                        "delta", (delta >= 0 ? "+" : "") + delta,
                        "new",   String.valueOf(newRating));
        });
    }

    // ═══════════════════════════════════════════════════════════════
    //  Tab completion
    // ═══════════════════════════════════════════════════════════════

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String label, @NotNull String[] args) {
        if (args.length == 1) {
            final List<String> opts = new ArrayList<>();
            Bukkit.getOnlinePlayers().stream()
                    .filter(p -> !p.equals(sender))
                    .map(Player::getName)
                    .forEach(opts::add);
            opts.addAll(List.of("accept", "reject", "ignore", "unignore", "ignorelist", "cancel", "bets", "bet", "spectate", "leave", "help"));
            if (sender.hasPermission("customduels.admin")) {
                opts.addAll(List.of("reload", "admin"));
            }
            return filter(opts, args[0]);
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("ignore")) {
            return filterPlayers(args[1]);
        }

        // /duel bet <player> — suggest only players currently in an active duel
        // (anyone else would just get NO_DUEL anyway, so don't clutter the list).
        if (args.length == 2 && args[0].equalsIgnoreCase("bet")) {
            return filterDuelingPlayers(args[1]);
        }

        // /duel spectate <arena> — suggest arena names, not player names
        if (args.length == 2 && args[0].equalsIgnoreCase("spectate")) {
            return filterArenas(args[1]);
        }

        if (args[0].equalsIgnoreCase("admin") && sender.hasPermission("customduels.admin")) {
            if (args.length == 2) {
                return filter(List.of("create", "setpos1", "setpos2", "setspawn",
                        "forceend", "setspec", "delete", "forceendall", "arenalist",
                        "rating", "help"), args[1]);
            }
            final String sub = args[1].toLowerCase(Locale.ROOT);
            if ((sub.equals("setpos1") || sub.equals("setpos2") || sub.equals("setspawn"))
                    && args.length == 3) {
                return filterArenas(args[2]);
            }
            if (sub.equals("setspawn") && args.length == 4) {
                return filter(List.of(Arena.TEAM1, Arena.TEAM2), args[3]);
            }
            if (sub.equals("setspawn") && args.length == 5) {
                return filter(List.of("1", "2", "3", "4", "5"), args[4]);
            }
        }
        return Collections.emptyList();
    }

    // ── Helpers ───────────────────────────────────────────────────

    private List<String> filter(final List<String> list, final String prefix) {
        final String lower = prefix.toLowerCase(Locale.ROOT);
        return list.stream()
                .filter(s -> s.toLowerCase(Locale.ROOT).startsWith(lower))
                .sorted()
                .collect(Collectors.toList());
    }

    private List<String> filterPlayers(final String prefix) {
        return filter(Bukkit.getOnlinePlayers().stream()
                .map(Player::getName).toList(), prefix);
    }

    private List<String> filterDuelingPlayers(final String prefix) {
        return filter(Bukkit.getOnlinePlayers().stream()
                .filter(duelManager::isInDuel)
                .map(Player::getName).toList(), prefix);
    }

    private List<String> filterArenas(final String prefix) {
        return filter(arenaManager.getAllArenas().stream()
                .map(Arena::getName).toList(), prefix);
    }

    /** Tries to resolve a UUID by online name, then offline cache. */
    private static UUID resolveUUID(final String name) {
        final Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online.getUniqueId();
        @SuppressWarnings("deprecation")
        final var offline = Bukkit.getOfflinePlayer(name);
        return offline.hasPlayedBefore() ? offline.getUniqueId() : null;
    }

    private static String fmt(final double v) {
        return v == Math.floor(v) ? String.format("%.0f", v) : String.format("%.2f", v);
    }

    // ═══════════════════════════════════════════════════════════════
    //  /duel help
    // ═══════════════════════════════════════════════════════════════

    private boolean handleHelp(final Player player) {
        final String[] keys = {
                "help.player.header",
                "help.player.section-duels",
                "help.player.duel-challenge",
                "help.player.duel-accept",
                "help.player.duel-reject",
                "help.player.duel-cancel",
                "help.player.duel-spectate",
                "help.player.section-rating",
                "help.player.dueltop",
                "help.player.duelme",
                "help.player.section-party",
                "help.player.party-invite",
                "help.player.party-accept",
                "help.player.party-deny",
                "help.player.party-kick",
                "help.player.party-leave",
                "help.player.party-info",
                "help.player.section-betting",
                "help.player.bets",
                "help.player.bet",
                "help.player.section-ignore",
                "help.player.ignore",
                "help.player.unignore",
                "help.player.ignorelist",
                "help.player.section-tournament",
                "help.player.tournament-join",
                "help.player.tournament-leave",
                "help.player.tournament-status",
                "help.player.footer",
        };
        for (final String key : keys) player.sendMessage(lang.get(key));
        return true;
    }

    private boolean handleAdminHelp(final CommandSender sender) {
        final String[] keys = {
                "help.admin.header",
                "help.admin.section-arenas",
                "help.admin.create",
                "help.admin.setpos1",
                "help.admin.setpos2",
                "help.admin.setspawn",
                "help.admin.setspec",
                "help.admin.arenalist",
                "help.admin.delete",
                "help.admin.section-management",
                "help.admin.forceend",
                "help.admin.forceendall",
                "help.admin.rating",
                "help.admin.section-system",
                "help.admin.reload",
                "help.admin.section-tournament",
                "help.admin.tournament-start",
                "help.admin.tournament-cancel",
                "help.admin.section-setup",
                "help.admin.setup-1",
                "help.admin.setup-2",
                "help.admin.setup-3",
                "help.admin.setup-4",
                "help.admin.setup-5",
                "help.admin.footer",
        };
        for (final String key : keys) sender.sendMessage(lang.get(key));
        return true;
    }

}