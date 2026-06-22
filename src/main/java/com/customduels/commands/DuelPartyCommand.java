package com.customduels.commands;

import com.customduels.CustomDuels;
import com.customduels.managers.LanguageManager;
import com.customduels.managers.PartyManager;
import com.customduels.managers.PartyManager.AcceptResult;
import com.customduels.managers.PartyManager.DenyResult;
import com.customduels.managers.PartyManager.InviteResult;
import com.customduels.objects.Party;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.util.*;
import java.util.stream.Collectors;

/**
 * /duelparty command handler — invites, accept/deny/leave/disband, party info.
 */
public final class DuelPartyCommand implements CommandExecutor, TabCompleter {

    private final CustomDuels    plugin;
    private final PartyManager   partyManager;
    private final LanguageManager lang;

    public DuelPartyCommand(final CustomDuels plugin) {
        this.plugin       = plugin;
        this.partyManager = plugin.getPartyManager();
        this.lang         = plugin.getLanguageManager();
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof final Player player)) { lang.send(sender, "general.player-only"); return true; }
        if (!player.hasPermission("customduels.player")) { lang.send(player, "general.no-permission"); return true; }
        if (args.length == 0) { lang.send(player, "general.invalid-usage", "usage", lang.getRaw("usage.duelparty")); return true; }

        return switch (args[0].toLowerCase(Locale.ROOT)) {
            case "accept"  -> handleAccept(player);
            case "deny"    -> handleDeny(player);
            case "leave"   -> handleLeave(player);
            case "disband" -> handleDisband(player);
            case "info"    -> handleInfo(player);
            case "kick"    -> handleKick(player, args);
            default        -> handleInvite(player, args[0]);
        };
    }

    // ── Invite ───────────────────────────────────────────────────

    private boolean handleInvite(final Player inviter, final String targetName) {
        final Player target = Bukkit.getPlayerExact(targetName);
        if (target == null) { lang.send(inviter, "general.player-not-found", "player", targetName); return true; }

        final InviteResult result = partyManager.invite(inviter, target);
        switch (result) {
            case SUCCESS -> {
                lang.send(inviter, "party.invite-sent", "player", target.getName());
                // Header line
                lang.send(target, "party.invite-received-header", "sender", inviter.getName());

                // Separate Components for Accept and Decline with their respective commands.
                final Component acceptBtn = lang.get("party.invite-accept-button")
                        .clickEvent(ClickEvent.runCommand("/duelparty accept"));
                final Component declineBtn = lang.get("party.invite-decline-button")
                        .clickEvent(ClickEvent.runCommand("/duelparty deny"));
                target.sendMessage(
                        acceptBtn
                                .append(Component.text("   "))
                                .append(declineBtn));
            }
            case CANNOT_INVITE_SELF  -> lang.send(inviter, "ignore.self");
            case NOT_LEADER          -> lang.send(inviter, "party.not-leader");
            case TARGET_IN_PARTY     -> lang.send(inviter, "party.already-in-party", "player", target.getName());
            case TARGET_HAS_INVITE   -> lang.send(inviter, "party.already-in-party", "player", target.getName());
            case PARTY_FULL          -> lang.send(inviter, "party.full", "max", String.valueOf(partyManager.getMaxPartySize()));
            case TARGET_OFFLINE      -> lang.send(inviter, "general.player-not-found", "player", targetName);
        }
        return true;
    }

    // ── Accept ────────────────────────────────────────────────────

    private boolean handleAccept(final Player invitee) {
        final AcceptResult result = partyManager.acceptInvite(invitee);
        switch (result) {
            case SUCCESS -> {
                final String leader = partyManager.getParty(invitee)
                        .map(p -> resolveOfflineName(p.getLeaderUuid())).orElse("?");
                lang.send(invitee, "party.joined", "leader", leader);
            }
            case NO_INVITE      -> lang.send(invitee, "party.no-invite");
            case ALREADY_IN_PARTY -> lang.send(invitee, "party.not-in-party");
            case PARTY_FULL     -> lang.send(invitee, "party.full", "max", String.valueOf(partyManager.getMaxPartySize()));
        }
        return true;
    }

    // ── Deny ──────────────────────────────────────────────────────

    private boolean handleDeny(final Player sender) {
        final DenyResult result = partyManager.denyOrRevoke(sender);
        switch (result.status()) {
            case DENIED -> {
                lang.send(sender, "party.invite-denied");
                final Player inviter = Bukkit.getPlayer(result.otherPartyUuid());
                if (inviter != null) lang.send(inviter, "party.invite-denied-notify", "player", sender.getName());
            }
            case REVOKED -> {
                lang.send(sender, "party.invite-revoked");
                final Player invitee = Bukkit.getPlayer(result.otherPartyUuid());
                if (invitee != null) lang.send(invitee, "party.invite-cancelled", "player", sender.getName());
            }
            case NO_INVITE -> lang.send(sender, "party.no-invite");
        }
        return true;
    }

    // ── Leave ─────────────────────────────────────────────────────

    private boolean handleLeave(final Player player) {
        if (!partyManager.isInParty(player)) { lang.send(player, "party.not-in-party"); return true; }
        partyManager.leaveParty(player);
        lang.send(player, "party.left");
        return true;
    }

    // ── Disband ───────────────────────────────────────────────────

    private boolean handleDisband(final Player player) {
        if (!partyManager.isInParty(player)) { lang.send(player, "party.not-in-party"); return true; }
        if (!partyManager.isLeader(player))   { lang.send(player, "party.not-leader");   return true; }
        partyManager.disbandParty(player);
        return true;
    }

    // ── Info ─────────────────────────────────────────────────────

    private boolean handleInfo(final Player player) {
        if (!partyManager.isInParty(player)) { lang.send(player, "party.not-in-party"); return true; }

        final Party party = partyManager.getParty(player).orElse(null);
        if (party == null) { lang.send(player, "party.not-in-party"); return true; }

        player.sendMessage(lang.get("party.info-header"));
        player.sendMessage(lang.getf("party.info-leader",
                "leader", resolveOfflineName(party.getLeaderUuid())));
        player.sendMessage(lang.getf("party.info-size",
                "size", String.valueOf(party.getMemberList().size()),
                "max",  String.valueOf(partyManager.getMaxPartySize())));

        // Fetch ratings async, then send each member line
        final List<UUID> members = new ArrayList<>(party.getMemberList());
        plugin.getRatingManager().getTopPlayers(Integer.MAX_VALUE, allData -> {
            final Map<UUID, Integer> ratingMap = new HashMap<>();
            for (final var d : allData) ratingMap.put(d.getUuid(), d.getRating());

            // Display winrate per member. The allData list already contains the
            // PlayerData objects needed, so no extra round-trip is required.
            final java.util.Map<UUID, com.customduels.objects.PlayerData> dataMap = new java.util.HashMap<>();
            for (final var d : allData) dataMap.put(d.getUuid(), d);

            for (final UUID uuid : members) {
                final Player onlineMember = Bukkit.getPlayer(uuid);
                final String name    = onlineMember != null
                        ? onlineMember.getName()
                        : resolveOfflineName(uuid);
                final var    data    = dataMap.get(uuid);
                final int    rating  = data != null ? data.getRating()        : 0;
                final int    winrate = data != null ? data.getWinRatePercent(): 0;

                if (onlineMember != null) {
                    player.sendMessage(lang.getf("party.info-member-online",
                            "player", name, "rating", String.valueOf(rating),
                            "winrate", String.valueOf(winrate)));
                } else {
                    player.sendMessage(lang.getf("party.info-member-offline",
                            "player", name, "rating", String.valueOf(rating),
                            "winrate", String.valueOf(winrate)));
                }
            }
            player.sendMessage(lang.get("party.info-footer"));
        });
        return true;
    }

    // ── Tab completion ────────────────────────────────────────────

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String label, @NotNull String[] args) {
        if (args.length == 1) {
            final List<String> opts = new ArrayList<>(List.of("accept", "deny", "leave", "disband", "info", "kick"));
            Bukkit.getOnlinePlayers().stream().filter(p -> !p.equals(sender))
                    .map(Player::getName).forEach(opts::add);
            final String prefix = args[0].toLowerCase(Locale.ROOT);
            return opts.stream().filter(s -> s.toLowerCase().startsWith(prefix))
                    .sorted().collect(Collectors.toList());
        }
        return Collections.emptyList();
    }

    // /duelparty kick <player>
    private boolean handleKick(final Player leader, final String[] args) {
        if (args.length < 2) {
            lang.send(leader, "general.invalid-usage", "usage", lang.getRaw("usage.duelparty-kick"));
            return true;
        }
        final Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) { lang.send(leader, "general.player-not-found", "player", args[1]); return true; }

        switch (partyManager.kickMember(leader, target.getUniqueId())) {
            case SUCCESS        -> lang.send(leader, "party.kicked-notify", "player", target.getName());
            case NOT_LEADER     -> lang.send(leader, "party.not-leader");
            case NOT_IN_PARTY   -> lang.send(leader, "party.target-not-in-party", "player", target.getName());
            case CANNOT_KICK_SELF -> lang.send(leader, "party.cannot-kick-self");
        }
        return true;
    }

    private static String resolveOfflineName(final UUID uuid) {
        final Player p = Bukkit.getPlayer(uuid);
        if (p != null) return p.getName();
        final String cached = Bukkit.getOfflinePlayer(uuid).getName();
        return cached != null ? cached : uuid.toString().substring(0, 8);
    }
}