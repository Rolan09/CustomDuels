package com.customduels.hooks;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.logging.Logger;

/**
 * Optional soft-dependency integration with UltraCosmetics.
 * Clears all cosmetics before a duel by dispatching: /uc clear <player>
 * Enable/disable via config: integrations.ultracosmetics: true
 */
public final class UltraCosmeticsHook {

    private final Plugin plugin;
    private final Logger log;
    private final boolean present;
    private final boolean enabled;

    public UltraCosmeticsHook(final Plugin plugin) {
        this.plugin  = plugin;
        this.log     = plugin.getLogger();
        this.present = Bukkit.getPluginManager().isPluginEnabled("UltraCosmetics");
        this.enabled = plugin.getConfig().getBoolean("integrations.ultracosmetics", true);
        if (present && enabled)
            log.info("[UltraCosmetics] Integration active — /uc clear will be run before duels.");
        else if (!present)
            log.fine("[UltraCosmetics] Plugin not found — integration skipped.");
    }

    public boolean isActive() { return present && enabled; }

    /**
     * Clears all UC cosmetics for the player via the /uc clear command.
     * Also force-dismounts any vehicle (handles mounts at Bukkit level too).
     */
    public void suspend(final Player player) {
        if (player.isInsideVehicle()) player.leaveVehicle();
        player.getPassengers().forEach(player::removePassenger);

        if (!isActive()) return;
        // Run /uc clear as the player — clears mount, pet, effect, gadget, morph, hat
        player.performCommand("uc clear");
        log.fine("[UltraCosmetics] /uc clear executed for " + player.getName());
    }

    /**
     * Notifies the player that their cosmetics were suspended.
     * UC stores selections internally — player re-equips from /uc menu.
     */
    public void restore(final Player player) {
        if (!isActive() || !player.isOnline()) return;
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline() && plugin instanceof com.customduels.CustomDuels cd) {
                player.sendMessage(cd.getLanguageManager().get("hooks.ultracosmetics-disabled"));
            }
        }, 40L);
    }
}
