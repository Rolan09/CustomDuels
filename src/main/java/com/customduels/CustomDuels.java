package com.customduels;

import com.customduels.commands.*;
import com.customduels.commands.DuelStatCommand;
import com.customduels.listeners.ArenaBlockListener;
import com.customduels.listeners.ArenaProtectionListener;
import com.customduels.listeners.DuelCombatListener;
import com.customduels.listeners.InventoryListener;
import com.customduels.listeners.PlayerConnectionListener;
import com.customduels.managers.*;
import com.customduels.managers.SpectatorManager;
import com.customduels.managers.BettingManager;
import com.customduels.placeholders.CustomDuelsExpansion;
import com.customduels.storage.DatabaseManager;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.logging.Level;

/**
 * CustomDuels — Main plugin entry point.
 *
 * <p>Initialization order:
 * <ol>
 *   <li>Save default configs (config.yml, kits.yml)</li>
 *   <li>LanguageManager  — loads the correct locale file</li>
 *   <li>DatabaseManager  — opens HikariCP / SQLite connection pool</li>
 *   <li>Vault Economy    — soft-linked via Vault API</li>
 *   <li>Domain managers  — KitManager, ArenaManager, …, DuelManager</li>
 *   <li>Event listeners  — registered in Step 6</li>
 *   <li>Commands         — registered in Step 7</li>
 * </ol>
 */
public final class CustomDuels extends JavaPlugin {

    // ── Singleton ────────────────────────────────────────────────
    private static CustomDuels instance;

    // ── Managers ─────────────────────────────────────────────────
    private LanguageManager languageManager;
    private DatabaseManager databaseManager;
    private KitManager      kitManager;
    private ArenaManager    arenaManager;
    private InventoryCacheManager inventoryCacheManager;
    private PartyManager    partyManager;
    private RatingManager   ratingManager;
    private DuelManager     duelManager;

    private IgnoreManager      ignoreManager;
    private SpectatorManager    spectatorManager;
    private BettingManager      bettingManager;
    private com.customduels.listeners.ArenaBlockListener arenaBlockListener;
    private CustomDuelsExpansion papiExpansion;
    private Economy economy;
    private com.customduels.hooks.UltraCosmeticsHook          ultraCosmeticsHook;
    private com.customduels.managers.TournamentManager         tournamentManager;
    private com.customduels.utils.DuelLogger          duelLogger;

    // ═══════════════════════════════════════════════════════════════
    //  Lifecycle
    // ═══════════════════════════════════════════════════════════════

    @Override
    public void onEnable() {
        instance = this;

        // 1. Persist default resource files
        saveDefaultConfig();
        saveDefaultResource("kits.yml");

        // 2. Language manager (must be first — everything else may log messages)
        try {
            languageManager = new LanguageManager(this);
        } catch (IOException e) {
            getLogger().log(Level.SEVERE,
                    "LanguageManager failed to initialize — disabling plugin.", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // 3. Database / connection pool
        try {
            databaseManager = new DatabaseManager(this);
            databaseManager.initialize();
        } catch (Exception e) {
            getLogger().log(Level.SEVERE,
                    "DatabaseManager failed to initialize — disabling plugin.", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // 4. Vault Economy (soft dependency — plugin still works without it)
        if (isVaultPresent()) {
            if (!setupEconomy()) {
                getLogger().warning(
                        "Vault is installed but no Economy provider was found. " +
                                "Wager duels will be unavailable.");
            }
        } else {
            getLogger().warning("Vault not found. Economy features are disabled.");
        }

        // 5. Domain managers (order matters — DuelManager depends on all others)
        kitManager            = new KitManager(this);
        arenaManager          = new ArenaManager(this);
        inventoryCacheManager = new InventoryCacheManager(this);
        partyManager          = new PartyManager(this);
        ratingManager         = new RatingManager(this);
        duelManager           = new DuelManager(this);
        ignoreManager         = new IgnoreManager(this);
        spectatorManager      = new SpectatorManager(this);
        bettingManager        = new BettingManager(this);

        // 6. UltraCosmetics soft-dependency hook (cosmetic suspension during duels)
        ultraCosmeticsHook  = new com.customduels.hooks.UltraCosmeticsHook(this);
        tournamentManager   = new com.customduels.managers.TournamentManager(this);
        duelLogger         = new com.customduels.utils.DuelLogger(this);

        // 6.a Block-change tracking listener for arena auto-regeneration (Step 3)
        // ArenaBlockListener registered above with field reference

        // 6.b Main duel listeners (Step 6)
        final var pm = getServer().getPluginManager();
        arenaBlockListener = new com.customduels.listeners.ArenaBlockListener(this);
        pm.registerEvents(arenaBlockListener, this);
        pm.registerEvents(new DuelCombatListener(this),      this);
        pm.registerEvents(new PlayerConnectionListener(this), this);
        pm.registerEvents(new ArenaProtectionListener(this),  this);
        pm.registerEvents(new InventoryListener(this),        this);

        // 7. Commands (Step 7)
        final DuelCommand      duelCmd  = new DuelCommand(this);
        final DuelPartyCommand partyCmd = new DuelPartyCommand(this);
        registerCmd("duel",      duelCmd,  duelCmd);
        registerCmd("dueltop",   new DuelTopCommand(this),  null);
        registerCmd("duelstat",  new DuelStatCommand(this),  null);
        // /duelme kept as alias for backward compatibility
        registerCmd("duelme",    new DuelStatCommand(this),  null);
        registerCmd("duelparty", partyCmd, partyCmd);
        final com.customduels.commands.TournamentCommand tournamentCmd =
                new com.customduels.commands.TournamentCommand(this);
        registerCmd("tournament", tournamentCmd, tournamentCmd);

        // 8. PlaceholderAPI expansion (Step 7)
        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            papiExpansion = new CustomDuelsExpansion(this);
            papiExpansion.register();
            getLogger().info("PlaceholderAPI expansion registered.");
        }

        getLogger().info("CustomDuels v" + getDescription().getVersion() + " enabled successfully.");
    }

    @Override
    public void onDisable() {
        if (tournamentManager != null) tournamentManager.shutdown();
        if (spectatorManager != null) spectatorManager.cleanup();
        // Emergency shutdown: restore inventories, teleport players, rollback arenas
        if (duelManager != null) duelManager.emergencyShutdown();

        // Return connection pool to the OS
        if (databaseManager != null) {
            databaseManager.close();
        }

        getLogger().info("CustomDuels disabled.");
    }

    // ═══════════════════════════════════════════════════════════════
    //  Hot-reload  (/duel reload)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Reloads config.yml, kits.yml and the active locale file
     * without restarting the server.
     *
     * <p>Called by {@code DuelCommand} when a player with
     * {@code customduels.admin} runs {@code /duel reload}.
     */
    public void reload() {
        reloadConfig();

        if (languageManager != null) {
            try {
                languageManager.reload();
            } catch (IOException e) {
                getLogger().log(Level.SEVERE, "Failed to reload LanguageManager!", e);
            }
        }

        if (kitManager != null) {
            kitManager.reload();
        }

        if (arenaManager != null) {
            arenaManager.reload();
        }

        if (tournamentManager != null) {
            tournamentManager.reload();
        }

        getLogger().info("CustomDuels configuration reloaded.");
    }

    // ═══════════════════════════════════════════════════════════════
    //  Internal helpers
    // ═══════════════════════════════════════════════════════════════

    /**
     * Copies a bundled resource to the plugin data folder only if
     * the file does not already exist there.
     */
    private void saveDefaultResource(String resourcePath) {
        File target = new File(getDataFolder(), resourcePath);
        if (!target.exists()) {
            saveResource(resourcePath, false);
        }
    }

    private boolean isVaultPresent() {
        return getServer().getPluginManager().getPlugin("Vault") != null;
    }

    /**
     * Hooks into the first available Economy provider registered with Vault.
     *
     * @return {@code true} when an Economy implementation was found.
     */
    private boolean setupEconomy() {
        RegisteredServiceProvider<Economy> rsp =
                getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) {
            return false;
        }
        economy = rsp.getProvider();
        return economy != null;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Public API / Getters
    // ═══════════════════════════════════════════════════════════════

    public com.customduels.hooks.UltraCosmeticsHook getUltraCosmeticsHook() { return ultraCosmeticsHook; }
    public com.customduels.managers.TournamentManager getTournamentManager() { return tournamentManager; }
    public com.customduels.utils.DuelLogger getDuelLogger()                  { return duelLogger; }

    /** Returns the singleton plugin instance. Never null after {@code onEnable}. */
    public static CustomDuels getInstance() {
        return instance;
    }

    public LanguageManager getLanguageManager() {
        return languageManager;
    }

    public DatabaseManager getDatabaseManager() {
        return databaseManager;
    }

    public KitManager getKitManager() {
        return kitManager;
    }

    public ArenaManager getArenaManager() {
        return arenaManager;
    }

    public InventoryCacheManager getInventoryCacheManager() {
        return inventoryCacheManager;
    }

    public PartyManager getPartyManager() {
        return partyManager;
    }

    public RatingManager getRatingManager() {
        return ratingManager;
    }

    public DuelManager getDuelManager() {
        return duelManager;
    }

    /**
     * Returns the Vault Economy provider, or {@code null} if unavailable.
     * Always null-check before use.
     */
    public Economy getEconomy() {
        return economy;
    }

    /** Convenience method — check once before every economy transaction. */
    public boolean hasEconomy() { return economy != null; }

    /** Convenience: registers a command executor and optional tab completer. */
    private void registerCmd(final String name,
                             final org.bukkit.command.CommandExecutor executor,
                             final org.bukkit.command.TabCompleter completer) {
        final var cmd = getCommand(name);
        if (cmd == null) { getLogger().warning("Command '" + name + "' not found in plugin.yml!"); return; }
        cmd.setExecutor(executor);
        if (completer != null) cmd.setTabCompleter(completer);
    }

    public IgnoreManager        getIgnoreManager()   { return ignoreManager;   }
    public SpectatorManager    getSpectatorManager() { return spectatorManager; }
    public BettingManager      getBettingManager()    { return bettingManager;   }
    public com.customduels.listeners.ArenaBlockListener getArenaBlockListener() { return arenaBlockListener; }
    public CustomDuelsExpansion getPapiExpansion()   { return papiExpansion;   }
}