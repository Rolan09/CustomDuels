package com.customduels.commands;

import com.customduels.CustomDuels;
import com.customduels.managers.LanguageManager;
import com.customduels.managers.RatingManager;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.List;

/**
 * {@code /duelme} — shows the executing player's personal rating and stats.
 * Creates a DB record for first-time players (rating = 0).
 */
public final class DuelMeCommand implements CommandExecutor, TabCompleter {

    private final RatingManager  ratingManager;
    private final LanguageManager lang;

    public DuelMeCommand(final CustomDuels plugin) {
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
                lang.send(player, "general.unknown-subcommand"); // fallback error
                return;
            }
            player.sendMessage(lang.getf("rating.own-stats",
                    "player", data.getName(),
                    "rating", String.valueOf(data.getRating())));
        });

        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String label, @NotNull String[] args) {
        return Collections.emptyList();
    }
}
