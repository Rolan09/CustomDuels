package com.customduels.commands;

import com.customduels.CustomDuels;
import com.customduels.managers.LanguageManager;
import com.customduels.managers.RatingManager;
import com.customduels.objects.PlayerData;
import net.kyori.adventure.text.Component;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.List;

/**
 * {@code /dueltop} — displays the top-10 players by rating in chat.
 */
public final class DuelTopCommand implements CommandExecutor, TabCompleter {

    private static final int TOP_COUNT = 10;

    private final RatingManager  ratingManager;
    private final LanguageManager lang;

    public DuelTopCommand(final CustomDuels plugin) {
        this.ratingManager = plugin.getRatingManager();
        this.lang          = plugin.getLanguageManager();
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("customduels.player")) {
            lang.send(sender, "general.no-permission");
            return true;
        }

        ratingManager.getTopPlayers(TOP_COUNT, topList -> {
            // get() — no-arg, no ambiguity
            sender.sendMessage(lang.get("rating.top-header"));

            if (topList.isEmpty()) {
                sender.sendMessage(lang.get("rating.top-empty"));
            } else {
                for (int i = 0; i < topList.size(); i++) {
                    final PlayerData data = topList.get(i);
                    // getf() — String pairs variant
                    final Component line = lang.getf("rating.top-entry",
                            "pos",    String.valueOf(i + 1),
                            "player", data.getName(),
                            "rating", String.valueOf(data.getRating()));
                    sender.sendMessage(line);
                }
            }

            sender.sendMessage(lang.get("rating.top-footer"));
        });

        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String label, @NotNull String[] args) {
        return Collections.emptyList();
    }
}
