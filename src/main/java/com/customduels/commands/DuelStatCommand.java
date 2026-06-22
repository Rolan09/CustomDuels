package com.customduels.commands;

import com.customduels.CustomDuels;
import com.customduels.managers.LanguageManager;
import com.customduels.managers.RatingManager;
import com.customduels.objects.PlayerData;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.List;

/**
 * {@code /duelstat} — shows the executing player's full statistics.
 * Passes all six placeholder pairs ({@code player}, {@code rating},
 * {@code wins}, {@code losses}, {@code kills}, {@code deaths}, {@code winrate})
 * to the message template so none render as raw tags.
 */
public final class DuelStatCommand implements CommandExecutor, TabCompleter {

    private final RatingManager  ratingManager;
    private final LanguageManager lang;

    public DuelStatCommand(final CustomDuels plugin) {
        this.ratingManager = plugin.getRatingManager();
        this.lang          = plugin.getLanguageManager();
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof final Player player)) {
            lang.send(sender, "general.player-only");
            return true;
        }
        if (!player.hasPermission("customduels.player")) {
            lang.send(player, "general.no-permission");
            return true;
        }

        ratingManager.getPlayerData(player, data -> {
            if (data == null) {
                lang.send(player, "general.unknown-subcommand");
                return;
            }
            // Pass all placeholder pairs so none render as raw tags.
            player.sendMessage(lang.getf("rating.own-stats",
                    "player",   data.getName(),
                    "rating",   String.valueOf(data.getRating()),
                    "wins",     String.valueOf(data.getWins()),
                    "losses",   String.valueOf(data.getLosses()),
                    "kills",    String.valueOf(data.getKills()),
                    "deaths",   String.valueOf(data.getDeaths()),
                    "winrate",  String.valueOf(data.getWinRatePercent())));
        });

        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String label, @NotNull String[] args) {
        return Collections.emptyList();
    }
}