package com.customduels.commands;

import com.customduels.CustomDuels;
import com.customduels.managers.LanguageManager;
import com.customduels.managers.TournamentManager;
import net.kyori.adventure.text.Component;
import org.bukkit.command.*;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * /tournament — command for players and admins.
 * Uses LanguageManager for all messages — no direct MiniMessage.
 */
public final class TournamentCommand implements CommandExecutor, TabCompleter {

    private final CustomDuels       plugin;
    private final TournamentManager tm;
    private final LanguageManager   lang;

    public TournamentCommand(final CustomDuels plugin) {
        this.plugin = plugin;
        this.tm     = plugin.getTournamentManager();
        this.lang   = plugin.getLanguageManager();
    }

    @Override
    public boolean onCommand(final CommandSender sender,
                             final Command command,
                             final String label,
                             final String[] args) {

        final String sub = args.length > 0 ? args[0].toLowerCase() : "help";

        switch (sub) {
            case "join" -> {
                if (!isPlayer(sender)) return true;
                if (!checkPerm(sender, "customduels.player")) return true;
                tm.register((Player) sender);
            }
            case "leave" -> {
                if (!isPlayer(sender)) return true;
                if (!checkPerm(sender, "customduels.player")) return true;
                tm.unregister((Player) sender);
            }
            case "status" -> {
                if (!checkPerm(sender, "customduels.player")) return true;
                sendStatus(sender);
            }
            case "start" -> {
                if (!checkPerm(sender, "customduels.admin")) return true;
                if (tm.getState() != TournamentManager.State.IDLE) {
                    lang.send(sender, "tournament.error.already-active"); return true;
                }
                tm.openRegistration();
                lang.send(sender, "tournament.admin.registration-opened");
            }
            case "cancel" -> {
                if (!checkPerm(sender, "customduels.admin")) return true;
                if (tm.getState() == TournamentManager.State.IDLE) {
                    lang.send(sender, "tournament.error.not-active"); return true;
                }
                tm.cancelTournament(sender instanceof Player p ? p : null);
                lang.send(sender, "tournament.admin.cancelled");
            }
            default -> sendHelp(sender);
        }
        return true;
    }

    private void sendStatus(final CommandSender sender) {
        lang.send(sender, "tournament.status.header");
        switch (tm.getState()) {
            case IDLE ->
                    lang.send(sender, "tournament.status.idle");
            case REGISTRATION ->
                    lang.send(sender, "tournament.status.registration",
                            "count", String.valueOf(tm.getRegistrantCount()));
            case WAITING ->
                    lang.send(sender, "tournament.status.waiting",
                            "count", String.valueOf(tm.getRegistrantCount()));
            case IN_PROGRESS -> {
                lang.send(sender, "tournament.status.in-progress");
                final var bracket = tm.getBracket();
                if (bracket != null)
                    lang.send(sender, "tournament.status.round",
                            "round", String.valueOf(bracket.getCurrentRoundIndex() + 1),
                            "total", String.valueOf(bracket.getTotalParticipants()));
            }
        }
        lang.send(sender, "tournament.status.footer");
    }

    private void sendHelp(final CommandSender sender) {
        lang.send(sender, "tournament.help.header");
        lang.send(sender, "tournament.help.join");
        lang.send(sender, "tournament.help.leave");
        lang.send(sender, "tournament.help.status");
        if (sender.hasPermission("customduels.admin")) {
            lang.send(sender, "tournament.help.start");
            lang.send(sender, "tournament.help.cancel");
        }
    }

    private boolean isPlayer(final CommandSender s) {
        if (s instanceof Player) return true;
        lang.send(s, "general.player-only");
        return false;
    }

    private boolean checkPerm(final CommandSender s, final String perm) {
        if (s.hasPermission(perm)) return true;
        lang.send(s, "general.no-permission");
        return false;
    }

    @Override
    public List<String> onTabComplete(final CommandSender sender, final Command cmd,
                                      final String alias, final String[] args) {
        if (args.length == 1) {
            final List<String> tabs = new ArrayList<>(List.of("join", "leave", "status"));
            if (sender.hasPermission("customduels.admin")) { tabs.add("start"); tabs.add("cancel"); }
            return tabs.stream().filter(t -> t.startsWith(args[0].toLowerCase())).collect(Collectors.toList());
        }
        return List.of();
    }
}