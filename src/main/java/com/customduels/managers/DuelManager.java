package com.customduels.managers;

import com.customduels.CustomDuels;
import com.customduels.gui.DuelSetupGUI;
import com.customduels.objects.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.time.Duration;
import java.util.Objects;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Central orchestrator of the duel lifecycle.
 *
 * <h3>State maps</h3>
 * <pre>
 * sessions          sessionId → DuelSession   (active duels)
 * playerIndex       playerUUID → sessionId     (fast player lookup)
 * pendingRequests   targetUUID → DuelRequest   (awaiting accept/reject)
 * pendingGuiStates  senderUUID → DuelSetupState (GUI in progress)
 * requestTasks      targetUUID → BukkitTask    (request expiry)
 * </pre>
 *
 * <h3>Duel lifecycle</h3>
 * <pre>
 * /duel target → openGui()
 *   GUI confirm → sendRequest()
 *     [Accept] → acceptRequest() → startSession() → freeze countdown → COMBAT
 *       death  → eliminatePlayer()
 *         team wiped → endSession() [or startLootTimer() for OWN_DROP]
 *           loot timer → endSession()
 *     [Reject] → rejectRequest()
 *   disconnect → forfeitSession()
 * </pre>
 */
public final class DuelManager {

    // ── Nested setup state ────────────────────────────────────────
    /** Transient state while a player configures the duel in the GUI. */
    public static final class DuelSetupState {
        public final UUID   targetUuid;
        public final String targetName;
        public final double wager;
        public final PartyManager.MatchupType matchupType;
        public final Party  senderParty; // null for 1v1
        public final Party  targetParty; // null for 1v1

        public DuelSettings.DuelMode mode             = DuelSettings.DuelMode.KIT;
        public String                kitId            = null;
        public boolean               randomKit        = false; // pick random kit at start
        // keepInv removed: mode is the source of truth (OWN_KEEP vs OWN_DROP)
        public String                selectedArena    = null; // null = auto-pick first

        public DuelSetupState(UUID targetUuid, String targetName, double wager,
                              PartyManager.MatchupType matchupType,
                              Party senderParty, Party targetParty) {
            this.targetUuid  = targetUuid;
            this.targetName  = targetName;
            this.wager       = wager;
            this.matchupType = matchupType;
            this.senderParty = senderParty;
            this.targetParty = targetParty;
        }

        public boolean isReady() {
            return mode != DuelSettings.DuelMode.KIT || kitId != null || randomKit;
        }

        public DuelSettings buildSettings() {
            var b = DuelSettings.builder().wager(wager).mode(mode).preferredArena(selectedArena)
                    .randomKit(randomKit);
            if (mode == DuelSettings.DuelMode.KIT && kitId != null) b.kitId(kitId);
            return b.build();
        }

        public void cycleArena(final java.util.List<String> names) {
            if (names.isEmpty()) return;
            if (selectedArena == null || !names.contains(selectedArena)) { selectedArena = names.get(0); return; }
            selectedArena = names.get((names.indexOf(selectedArena) + 1) % names.size());
        }
    }

    // ── Fields ────────────────────────────────────────────────────
    private final CustomDuels plugin;
    private final Logger       log;

    private final Map<UUID, DuelSession>      sessions          = new ConcurrentHashMap<>();
    private final Map<UUID, UUID>             playerIndex       = new ConcurrentHashMap<>();
    /** Periodic cleanup tasks (items below arena floor) — separate from combat timer. */
    private final Map<UUID, org.bukkit.scheduler.BukkitTask> arenaCleanupTasks = new ConcurrentHashMap<>();
    /** Duel event logger (reads config logging.* flags). */
    private final com.customduels.utils.DuelLogger duelLog;
    /** Towny fix: balance snapshots taken just before kill processing in onPlayerDeath. */
    private final Map<UUID, Map<UUID, Double>> preDeathSnapshots = new ConcurrentHashMap<>();
    /** Outgoing requests: senderUUID → their active DuelRequest (one per sender). */
    private final Map<UUID, DuelRequest> outgoingRequests  = new ConcurrentHashMap<>();
    /** Incoming requests: targetUUID → list of sender UUIDs (oldest first). */
    private final Map<UUID, java.util.concurrent.CopyOnWriteArrayList<UUID>> incomingSenders
            = new ConcurrentHashMap<>();
    // Tracks respawn restoration data for players who die after their session
    // has already been cleaned up from the main sessions map.
    private final Map<UUID, Location> pendingRespawnLocations = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean>  pendingRespawnRestores  = new ConcurrentHashMap<>();
    private final Map<UUID, DuelSetupState>   pendingGuiStates  = new HashMap<>();
    private final Map<UUID, BukkitTask>       requestTasks      = new HashMap<>();

    private int freezeTime;
    private int lootTimer;
    private int requestTimeout;
    private double commissionPercent;

    // ── Constructor ───────────────────────────────────────────────

    public DuelManager(final CustomDuels plugin) {
        this.plugin = plugin;
        this.log    = plugin.getLogger();
        this.duelLog = new com.customduels.utils.DuelLogger(plugin);
        reload();
    }

    private void reload() {
        freezeTime        = plugin.getConfig().getInt("duel.freeze-time",        5);
        lootTimer         = plugin.getConfig().getInt("duel.loot-timer",        10);
        requestTimeout    = plugin.getConfig().getInt("duel.request-timeout",   60);
        commissionPercent = plugin.getConfig().getDouble("economy.commission-percent", 10.0);
    }

    // ═══════════════════════════════════════════════════════════════
    //  Step 1: Open GUI  (called by DuelCommand)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Stores the setup state and opens the duel configuration GUI for {@code sender}.
     * Called after all pre-checks (shulker, in duel, etc.) pass in DuelCommand.
     */
    public void openGui(final Player sender, final Player target, final double wager,
                        final PartyManager.MatchupType matchupType,
                        final Party senderParty, final Party targetParty) {
        final DuelSetupState state = new DuelSetupState(
                target.getUniqueId(), target.getName(), wager,
                matchupType, senderParty, targetParty);
        pendingGuiStates.put(sender.getUniqueId(), state);
        DuelSetupGUI.open(plugin, sender, state);
    }

    public DuelSetupState getGuiState(final UUID uuid) {
        return pendingGuiStates.get(uuid);
    }

    public void clearGuiState(final UUID uuid) {
        pendingGuiStates.remove(uuid);
    }

    // ═══════════════════════════════════════════════════════════════
    //  Step 2: Send request  (called by DuelSetupGUI on confirm)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Creates a {@link DuelRequest} and delivers a clickable chat invitation
     * to the target (or their party leader).
     */
    public void sendRequest(final Player sender, final DuelSetupState state) {
        pendingGuiStates.remove(sender.getUniqueId());

        final DuelSettings settings = state.buildSettings();

        // Log the duel request
        final String _logKit = settings.isRandomKit() ? lang().getRaw("log.kit.random") :
                settings.isKitMode() && settings.getKitId() != null ? settings.getKitId() : lang().getRaw("log.kit.own-items");
        duelLog.logRequest(
                sender.getName(), state.targetName, _logKit,
                settings.getWager(), settings.getPreferredArenaName());

        // Build team lists
        final List<UUID> senderTeam = state.senderParty != null
                ? state.senderParty.getMemberList()
                : List.of(sender.getUniqueId());
        final List<UUID> targetTeam = state.targetParty != null
                ? state.targetParty.getMemberList()
                : List.of(state.targetUuid);

        final DuelRequest request = new DuelRequest(
                sender.getUniqueId(), sender.getName(),
                state.targetUuid, state.targetName,
                settings, requestTimeout, senderTeam, targetTeam);

        // Safety: remove any stale previous request from this sender
        final DuelRequest _prev = outgoingRequests.remove(sender.getUniqueId());
        if (_prev != null) {
            final var _list = incomingSenders.get(_prev.getTargetUuid());
            if (_list != null) _list.remove(sender.getUniqueId());
        }
        outgoingRequests.put(sender.getUniqueId(), request);
        incomingSenders.computeIfAbsent(state.targetUuid,
                k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(sender.getUniqueId());

        // Schedule auto-expire keyed by SENDER (prevents overwrite when multiple senders target same player)
        final BukkitTask task = Bukkit.getScheduler().runTaskLater(plugin,
                () -> expireRequest(sender.getUniqueId()), requestTimeout * 20L);
        requestTasks.put(sender.getUniqueId(), task);

        // Notify sender
        lang().send(sender, "duel.request.sent", "target", state.targetName);

        // Deliver clickable message to target
        final Player target = Bukkit.getPlayer(state.targetUuid);
        if (target == null) { cancelRequest(state.targetUuid); return; }

        sendRequestMessage(target, request);
    }

    private void sendRequestMessage(final Player target, final DuelRequest req) {
        final LanguageManager l = lang();
        final DuelSettings s    = req.getSettings();

        final String modeKey = switch (s.getMode()) {
            case KIT      -> "duel.mode.kit";
            case OWN_KEEP -> "duel.mode.own-keep";
            case OWN_DROP -> "duel.mode.own-drop";
        };
        // Convert MiniMessage kit name to legacy §-format for chat display.
        // Raw MiniMessage tags (e.g. <gradient:...>) render as plain text if not parsed.
        final String kitDisplay;
        if (s.isKitMode() && s.isRandomKit()) {
            kitDisplay = l.getRaw("duel.kit.random-display");
        } else if (s.isKitMode() && s.getKitId() != null) {
            kitDisplay = plugin.getKitManager().getKit(s.getKitId())
                    .map(com.customduels.objects.Kit::getChatDisplayName)
                    .orElse(s.getKitId());
        } else {
            kitDisplay = "—";
        }
        // Falls back to "auto" when no arena preference was set, rather than empty/null.
        final String arenaDisplay = (req.getSettings().getPreferredArenaName() != null
                && !req.getSettings().getPreferredArenaName().isBlank())
                ? req.getSettings().getPreferredArenaName()
                : l.getRaw("duel.arena.auto-display");
        final String wagerDisplay = String.format("%.2f", s.getWager());

        target.sendMessage(l.get("duel.incoming.header"));
        target.sendMessage(l.getf("duel.incoming.from",   "sender", req.getSenderName()));
        // Arena line — always shown ("auto" when no preference is set)
        {
            final boolean occupied = s.getPreferredArenaName() != null
                    && !s.getPreferredArenaName().isBlank()
                    && plugin.getArenaManager().getAllArenas().stream()
                    .anyMatch(a -> a.getName().equals(s.getPreferredArenaName()) && a.isOccupied());
            final String aDisp = arenaDisplay
                    + (occupied ? " " + l.getRaw("duel.arena.will-pick-another") : "");
            target.sendMessage(l.getf("duel.incoming.arena", "arena", aDisp));
        }
        target.sendMessage(l.getf("duel.incoming.kit",    "kit",    kitDisplay));
        target.sendMessage(l.getf("duel.incoming.mode",   "mode",   l.getRaw(modeKey)));
        if (s.hasWager()) {
            target.sendMessage(l.getf("duel.incoming.wager", "wager", wagerDisplay));
        }

        // Clickable buttons
        final Component acceptBtn = l.get("duel.incoming.accept-button")
                .clickEvent(ClickEvent.runCommand("/duel accept"));
        final Component rejectBtn = l.get("duel.incoming.reject-button")
                .clickEvent(ClickEvent.runCommand("/duel reject"));
        target.sendMessage(acceptBtn.append(Component.text("  ")).append(rejectBtn));
    }

    public boolean cancelOwnRequest(final UUID senderUuid) {
        final DuelRequest req = outgoingRequests.get(senderUuid);
        if (req == null) return false;
        final UUID targetUuid = req.getTargetUuid();
        removeSenderRequest(senderUuid);

        // Cancel the expiry timer (stored in requestTasks, keyed by sender UUID)
        final BukkitTask expiryTask = requestTasks.remove(senderUuid);
        if (expiryTask != null) expiryTask.cancel();

        // Notify sender (need Player, not UUID — lang().send takes CommandSender)
        final Player sender = Bukkit.getPlayer(senderUuid);
        if (sender != null)
            lang().send(sender, "duel.request.cancelled-sender", "target", req.getTargetName());

        // Notify the target that the request was withdrawn
        final Player target = Bukkit.getPlayer(targetUuid);
        if (target != null)
            lang().send(target, "duel.request.cancelled-receiver", "sender", req.getSenderName());

        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Step 3: Accept / Reject
    // ═══════════════════════════════════════════════════════════════

    /**
     * Called when the target clicks [Accept]. Validates, deducts wager, starts duel.
     *
     * @return {@code true} if the duel started successfully
     */
    /** Stores a balance snapshot for Towny-fix reversal. Called from DuelCombatListener. */
    public void storePreDeathSnapshot(final UUID sessionId, final Map<UUID, Double> snapshot) {
        preDeathSnapshots.put(sessionId, snapshot);
    }

    /**
     * Removes and returns the stored balance snapshot for a session.
     * Returns null if endSession() already consumed it (full elimination path).
     */
    public Map<UUID, Double> consumePreDeathSnapshot(final UUID sessionId) {
        return preDeathSnapshots.remove(sessionId);
    }

    /**
     * Starts a duel session for a tournament match (no wager, random kit, no betting).
     * Returns the created DuelSession or null if the arena is occupied.
     */
    public DuelSession startTournamentSession(final Player p1, final Player p2,
                                              final Arena arena, final DuelSettings settings) {
        // Build request and delegate to the fully-tested startSession() path.
        // This ensures freeze countdown, inventory cache, spectator setup, etc.
        // all run exactly as in a normal duel.
        final DuelRequest req = new DuelRequest(
                p1.getUniqueId(), p1.getName(),
                p2.getUniqueId(), p2.getName(),
                settings, 0);
        startSession(req, arena);
        // Retrieve the session from the index populated by startSession()
        final UUID sid = playerIndex.get(p1.getUniqueId());
        return sid != null ? sessions.get(sid) : null;
    }

    public boolean acceptRequest(final Player target) {
        return acceptRequestFrom(target, null);
    }

    public boolean acceptRequestFrom(final Player target, final UUID senderUuid) {
        final DuelRequest req = senderUuid != null
                ? getPendingRequestFrom(target.getUniqueId(), senderUuid)
                : consumeIncomingRequest(target.getUniqueId(), null);
        if (req == null) {
            lang().send(target, "duel.request.no-incoming");
            return false;
        }
        // Consumed — remove from maps
        if (senderUuid == null) { /* already consumed by consumeIncomingRequest */ }
        else removeSenderRequest(senderUuid);

        cancelRequestTask(req.getSenderUuid()); // keyed by sender
        removeSenderByTarget(target.getUniqueId());

        final Player sender = Bukkit.getPlayer(req.getSenderUuid());
        if (sender == null) {
            lang().send(target, "duel.request.cancelled");
            return false;
        }

        // Bonus fix: verify sender hasn't joined another duel or gone AFK in a duel
        // between sending the request and the target accepting it.
        if (isInDuel(req.getSenderUuid())) {
            lang().send(target, "duel.request.cancelled");
            lang().send(sender, "duel.request.sender-now-in-duel");
            return false;
        }

        // Shulker box check on the target and all their party members, re-verified at accept time.
        final InventoryCacheManager _inv = plugin.getInventoryCacheManager();
        for (final UUID _pid : req.getTargetTeam()) {
            final Player _pm = Bukkit.getPlayer(_pid);
            if (_pm != null && _inv.hasShulkerBox(_pm)) {
                lang().send(target, "duel.shulker-blocked");
                lang().send(sender, "duel.shulker-blocked-other", "player", _pm.getName());
                return false;
            }
        }

        // Deduct wager from both — evaluate SEPARATELY to avoid losing money
        // when one player has enough but the other doesn't.
        if (req.getSettings().hasWager()) {
            final double wager = req.getSettings().getWager();
            final boolean senderOk = deductWager(sender, wager);
            final boolean targetOk = senderOk && deductWager(target, wager);
            if (!senderOk || !targetOk) {
                if (senderOk) refundWager(sender, wager); // partial: refund sender
                final Player poor = !senderOk ? sender : target;
                lang().send(poor, "duel.wager.insufficient-funds",
                        "amount", fmt(wager), "balance", fmt(balance(poor)));
                return false;
            }
        }

        // Find free arena
        final int teamSize = req.teamSize();
        final String preferredArena = req.getSettings().getPreferredArenaName();
        final Optional<Arena> arenaOpt = plugin.getArenaManager().acquireArena(teamSize, preferredArena);
        if (arenaOpt.isEmpty()) {
            lang().send(sender, "duel.arena.no-free");
            lang().send(target, "duel.arena.no-free");
            // Refund wager
            if (req.getSettings().hasWager()) {
                refundWager(sender, req.getSettings().getWager());
                refundWager(target, req.getSettings().getWager());
            }
            return false;
        }

        final Arena _arena = arenaOpt.get();
        // Validate that all required spawn points exist before starting the session.
        final int _teamSize = req.teamSize();
        boolean _spawnsMissing = false;
        for (int _si = 1; _si <= _teamSize && !_spawnsMissing; _si++) {
            if (_arena.getSpawn(Arena.TEAM1, _si).isEmpty()
                    || _arena.getSpawn(Arena.TEAM2, _si).isEmpty()) _spawnsMissing = true;
        }
        if (_spawnsMissing) {
            lang().send(sender, "duel.arena.spawns-not-configured");
            lang().send(target, "duel.arena.spawns-not-configured");
            plugin.getArenaManager().releaseArena(_arena);
            if (req.getSettings().hasWager()) {
                refundWager(sender, req.getSettings().getWager());
                refundWager(target, req.getSettings().getWager());
            }
            return false;
        }
        // All party members must be online before the session can start.
        final java.util.List<UUID> _allMembers = new java.util.ArrayList<>();
        _allMembers.addAll(req.getSenderTeam()); _allMembers.addAll(req.getTargetTeam());
        final java.util.List<String> _offline = _allMembers.stream()
                .filter(u -> Bukkit.getPlayer(u) == null)
                .map(u -> { String n = Bukkit.getOfflinePlayer(u).getName(); return n != null ? n : u.toString().substring(0,8); })
                .collect(java.util.stream.Collectors.toList());
        if (!_offline.isEmpty()) {
            final String _names = String.join(", ", _offline);
            lang().send(sender, "duel.party.member-offline", "players", _names);
            lang().send(target, "duel.party.member-offline", "players", _names);
            plugin.getArenaManager().releaseArena(_arena);
            if (req.getSettings().hasWager()) {
                refundWager(sender, req.getSettings().getWager());
                refundWager(target, req.getSettings().getWager());
            }
            return false;
        }

        // Verify party composition hasn't changed since the request was sent.
        // If a member joined/left one party, team sizes may no longer match.
        final int _reqSenderSize = req.getSenderTeam().size();
        final int _reqTargetSize = req.getTargetTeam().size();
        if (_reqSenderSize != _reqTargetSize) {
            lang().send(sender, "duel.party.size-mismatch");
            lang().send(target, "duel.party.size-mismatch");
            plugin.getArenaManager().releaseArena(_arena);
            if (req.getSettings().hasWager()) {
                refundWager(sender, req.getSettings().getWager());
                refundWager(target, req.getSettings().getWager());
            }
            return false;
        }
        startSession(req, _arena);
        return true;
    }

    public void rejectRequest(final Player target) {
        final DuelRequest req = consumeIncomingRequest(target.getUniqueId(), null);
        if (req != null) cancelRequestTask(req.getSenderUuid()); // keyed by sender
        if (req == null) { lang().send(target, "duel.request.no-incoming"); return; }

        lang().send(target, "duel.rejected.you",   "sender", req.getSenderName());
        final Player sender = Bukkit.getPlayer(req.getSenderUuid());
        if (sender != null) lang().send(sender, "duel.rejected.sender", "target", target.getName());
    }

    // ═══════════════════════════════════════════════════════════════
    //  Step 4: Start session
    // ═══════════════════════════════════════════════════════════════

    private void startSession(final DuelRequest req, final Arena arena) {
        final DuelSession session = new DuelSession(arena, req.getSettings(),
                req.getSenderTeam(), req.getTargetTeam());

        // Index session
        sessions.put(session.getSessionId(), session);
        for (final UUID uuid : session.getAllPlayers()) {
            playerIndex.put(uuid, session.getSessionId());
        }

        // Eject any non-participants who wandered onto the arena before the duel starts.
        ejectStrangers(session);
        // Remove any items/entities left on the arena before the duel begins
        // (e.g. items dropped by spectators or from a previous match cleanup gap)
        cleanupArenaEntitiesAndItems(session.getArena());

        // Teleport, cache inventories, save pre-locations
        teleportAndPrepare(session, req);

        // Open betting pool for spectators
        plugin.getBettingManager().openPool(session);

        // Periodic task: removes items that fell below the floor and mobs that wandered into the arena.
        final org.bukkit.scheduler.BukkitTask cleanupTask =
                plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
                    if (session.isEnded()) return;
                    cleanupItemsBelowArena(session.getArena());
                    // Evict any mob that walked or teleported into the arena.
                    if (plugin.getConfig().getBoolean("arena.mob-protection", true)) {
                        final com.customduels.objects.Arena _a = session.getArena();
                        final org.bukkit.Location _min = _a.getMinPoint();
                        if (_min != null && _min.getWorld() != null) {
                            _min.getWorld().getEntitiesByClass(org.bukkit.entity.Mob.class).stream()
                                    .filter(m -> _a.contains(m.getLocation()))
                                    .forEach(org.bukkit.entity.Entity::remove);
                        }
                    }
                }, 60L, 60L); // every 3s
        arenaCleanupTasks.put(session.getSessionId(), cleanupTask);

        // Start freeze countdown
        startFreeze(session);
    }

    private void teleportAndPrepare(final DuelSession session, final DuelRequest req) {
        final Arena arena         = session.getArena();
        final DuelSettings cfg    = session.getSettings();
        final InventoryCacheManager inv = plugin.getInventoryCacheManager();

        // Log duel start
        duelLog.logStart(
                new java.util.ArrayList<>(session.getTeam1()),
                new java.util.ArrayList<>(session.getTeam2()),
                arena.getName(),
                cfg.isRandomKit() ? lang().getRaw("log.kit.random") :
                        cfg.isKitMode() && cfg.getKitId() != null ? cfg.getKitId() : lang().getRaw("log.kit.own-items"));

        // Resolve random kit ONCE — all players in session get same kit
        final String _finalKitId;
        if (cfg.isKitMode() && cfg.isRandomKit()) {
            final java.util.List<String> ids = plugin.getKitManager().getAllKits()
                    .stream().map(com.customduels.objects.Kit::getId)
                    .collect(java.util.stream.Collectors.toList());
            _finalKitId = !ids.isEmpty()
                    ? ids.get(new java.util.Random().nextInt(ids.size()))
                    : cfg.getKitId();
        } else {
            _finalKitId = cfg.getKitId();
        }

        // Process team1 (senderTeam)
        for (int i = 0; i < session.getTeam1().size(); i++) {
            final UUID uuid   = session.getTeam1().get(i);
            final Player player = Bukkit.getPlayer(uuid);
            if (player == null) continue;

            // Save pre-duel location
            session.setPreLocation(uuid, player.getLocation());
            // Eject from any GSit seat / vehicle before teleporting
            if (player.isInsideVehicle()) player.leaveVehicle();
            player.getPassengers().forEach(player::removePassenger);
            plugin.getUltraCosmeticsHook().suspend(player);

            // Prepare inventory
            if (cfg.isKitMode()) {
                final Kit kit = plugin.getKitManager()
                        .getKit(_finalKitId).orElse(null);
                if (kit != null) inv.captureAndPrepareForKit(player, kit);
            } else {
                inv.captureSnapshot(player);
            }

            // Teleport to spawn slot (1-based slot = i+1)
            arena.getSpawn(Arena.TEAM1, i + 1).ifPresent(player::teleport);
        }

        // Process team2 (targetTeam)
        for (int i = 0; i < session.getTeam2().size(); i++) {
            final UUID uuid   = session.getTeam2().get(i);
            final Player player = Bukkit.getPlayer(uuid);
            if (player == null) continue;

            session.setPreLocation(uuid, player.getLocation());
            // Eject from any GSit seat / vehicle before teleporting
            if (player.isInsideVehicle()) player.leaveVehicle();
            player.getPassengers().forEach(player::removePassenger);
            plugin.getUltraCosmeticsHook().suspend(player);

            if (cfg.isKitMode()) {
                final Kit kit = plugin.getKitManager()
                        .getKit(_finalKitId).orElse(null);
                if (kit != null) inv.captureAndPrepareForKit(player, kit);
            } else {
                inv.captureSnapshot(player);
            }

            arena.getSpawn(Arena.TEAM2, i + 1).ifPresent(player::teleport);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    //  Freeze phase
    // ═══════════════════════════════════════════════════════════════

    private void startFreeze(final DuelSession session) {
        session.setPhase(DuelSession.Phase.FREEZE);

        for (final UUID uuid : session.getAllPlayers()) {
            final Player p = Bukkit.getPlayer(uuid);
            if (p != null) p.setWalkSpeed(0f);
        }

        final BukkitTask task = new BukkitRunnable() {
            int seconds = freezeTime;

            @Override
            public void run() {
                if (session.isEnded()) { cancel(); return; }

                if (seconds <= 0) {
                    beginCombat(session);
                    cancel();
                    return;
                }

                final String secs = String.valueOf(seconds);
                for (final UUID uuid : session.getAllPlayers()) {
                    final Player p = Bukkit.getPlayer(uuid);
                    if (p != null) p.sendActionBar(
                            lang().getf("duel.freeze.countdown", "seconds", secs));
                }
                seconds--;
            }
        }.runTaskTimer(plugin, 0L, 20L);

        session.setActiveTask(task);
    }

    // ═══════════════════════════════════════════════════════════════
    //  New: Duel timer + draw
    // ═══════════════════════════════════════════════════════════════

    private void startCombatTimer(final DuelSession session) {
        final int timeout = plugin.getConfig().getInt("duel.timeout", 600);
        if (timeout <= 0) return;

        final BossBar bar = Bukkit.createBossBar(
                "\u23F1  " + formatTime(timeout), BarColor.GREEN, BarStyle.SOLID);
        session.setTimerBar(bar);
        session.getAllPlayers().stream().map(Bukkit::getPlayer)
                .filter(Objects::nonNull).forEach(bar::addPlayer);

        final BukkitTask task = new BukkitRunnable() {
            int remaining = timeout;
            @Override public void run() {
                if (session.isEnded()) { cancel(); session.removeTimerBar(); return; }
                if (remaining <= 0)   { endSessionDraw(session); cancel(); return; }
                final double prog = (double) remaining / timeout;
                bar.setProgress(Math.max(0.0, Math.min(1.0, prog)));
                bar.setTitle("\u23F1  " + formatTime(remaining)); // plain String required by BossBar API
                if (remaining == 60) bar.setColor(BarColor.YELLOW);
                if (remaining == 30) bar.setColor(BarColor.RED);
                remaining--;
            }
        }.runTaskTimer(plugin, 0L, 20L);
        session.setActiveTask(task);
    }

    /**
     * Force-ends every currently active duel (all arenas).
     * Inventories are restored, arenas rolled back, no rating changes.
     *
     * @return number of sessions that were ended.
     */
    /** Returns the active DuelSession for the given arena, or null if none. */
    /** Returns the DuelSession with this exact session UUID, or null. */
    public DuelSession getSessionById(final java.util.UUID sessionId) {
        return sessions.get(sessionId);
    }

    public DuelSession getSessionForArena(final Arena arena) {
        return sessions.values().stream()
                .filter(s -> !s.isEnded() && s.getArena().getName().equals(arena.getName()))
                .findFirst().orElse(null);
    }

    public int forceEndAllSessions() {
        final java.util.List<DuelSession> active = new ArrayList<>(sessions.values());
        active.forEach(this::forceEndSession);
        return active.size();
    }

    /**
     * Called from {@code CustomDuels.onDisable()}.
     * Synchronously restores all active participants and rolls back arenas.
     * Does NOT perform async DB operations — the server is shutting down.
     */
    public void emergencyShutdown() {
        if (sessions.isEmpty()) return;
        plugin.getLogger().info("Emergency shutdown: restoring " + sessions.size() + " active duel(s)...");

        final InventoryCacheManager inv = plugin.getInventoryCacheManager();
        new ArrayList<>(sessions.values()).forEach(session -> {
            session.cancelActiveTask();

            for (final UUID uuid : session.getAllPlayers()) {
                final Player p = Bukkit.getPlayer(uuid);
                if (p == null) continue;
                p.setWalkSpeed(0.2f);
                final DuelSettings cfg = session.getSettings();
                // Restore snapshot for KIT / OWN_KEEP — guarded: an early-eliminated
                // party member already had their snapshot consumed via Path 1
                // (spectator mode). Without this check we'd wipe their correct
                // items and fail to restore anything.
                if (inv.hasSnapshot(uuid) && (cfg.isKitMode() || cfg.isOwnKeepMode())) {
                    inv.clearInventory(p);
                    inv.restoreInventory(p);
                }
                // Teleport back
                final Location pre = session.getPreLocation(uuid);
                if (pre != null) p.teleport(pre);
            }
            // Refund bets (OfflinePlayer-safe via Vault)
            plugin.getBettingManager().refundBets(session);
            // Restore any spectators watching this duel — without this, a player
            // who was spectating gets their GameMode.SPECTATOR saved to disk on
            // shutdown and comes back permanently stuck as a spectator on next
            // join, unable to interact with anything until an admin manually
            // fixes their gamemode.
            removeSpectators(session);
            // Rollback arena synchronously — safe in onDisable()
            plugin.getArenaManager().releaseArena(session.getArena());
        });

        sessions.clear();
        playerIndex.clear();
        plugin.getLogger().info("Emergency shutdown complete.");
    }

    public void endSessionDraw(final DuelSession session) {
        if (session.isEnded() || !session.tryStartCleanup()) return;
        plugin.getBettingManager().refundBets(session); // draw = full refund
        session.setPhase(DuelSession.Phase.ENDED);
        session.cancelActiveTask();
        session.removeTimerBar();
        final InventoryCacheManager inv = plugin.getInventoryCacheManager();
        final DuelSettings cfg = session.getSettings();

        // Refund wagers on a draw — neither player should lose their stake.
        if (cfg.hasWager() && plugin.hasEconomy()) {
            final double wager = cfg.getWager();
            for (final UUID uuid : session.getAllPlayers()) {
                // Use OfflinePlayer so offline players still receive their refund.
                plugin.getEconomy().depositPlayer(Bukkit.getOfflinePlayer(uuid), wager);
                final Player p = Bukkit.getPlayer(uuid);
                if (p != null) lang().send(p, "duel.wager.refunded", "amount", fmt(wager));
            }
        }

        for (final UUID uuid : session.getAllPlayers()) {
            final Player p = Bukkit.getPlayer(uuid);
            if (p == null) continue;
            p.setWalkSpeed(0.2f);
            p.setVelocity(new Vector(0, 0, 0));
            p.setFallDistance(0f);
            // Guard: same protection as endSession()/forceEndSession() — an early-
            // eliminated party member already had their snapshot consumed via
            // Path 1 (spectator mode). Without this check we'd wipe their correct
            // items and fail to restore anything on a draw.
            if (inv.hasSnapshot(uuid) && (cfg.isKitMode() || cfg.isOwnKeepMode())) {
                inv.clearInventory(p); inv.restoreInventory(p);
            }
            final Location pre = session.getPreLocation(uuid);
            if (pre != null) p.teleport(pre);
            lang().send(p, "duel.result.draw");
        }
        // Restore UC cosmetics before sending players home
        session.getAllPlayers().stream().map(Bukkit::getPlayer)
                .filter(java.util.Objects::nonNull)
                .forEach(p -> plugin.getUltraCosmeticsHook().restore(p));
        removeSpectators(session);
        // Tournament: draw — request replay from TournamentManager
        plugin.getTournamentManager().onDuelDraw(session);
        plugin.getArenaManager().releaseArena(session.getArena());
        cleanupArenaEntitiesAndItems(session.getArena());
        scheduleDelayedCleanup(session.getArena());
        sessions.remove(session.getSessionId());
        session.getAllPlayers().forEach(playerIndex::remove);
        session.getAllPlayers().stream().filter(u -> !pendingRespawnRestores.containsKey(u)).forEach(inv::removeSnapshot);
    }

    public void forceEndSession(final DuelSession session) {
        if (session.isEnded() || !session.tryStartCleanup()) return;
        session.setPhase(DuelSession.Phase.ENDED);
        session.cancelActiveTask();
        session.removeTimerBar();
        final InventoryCacheManager inv = plugin.getInventoryCacheManager();
        final DuelSettings cfg = session.getSettings();
        // Refund wagers when an admin force-ends a session.
        if (cfg.hasWager() && plugin.hasEconomy()) {
            final double wager = cfg.getWager();
            session.getAllPlayers().forEach(uuid -> {
                plugin.getEconomy().depositPlayer(Bukkit.getOfflinePlayer(uuid), wager);
            });
        }
        for (final UUID uuid : session.getAllPlayers()) {
            final Player p = Bukkit.getPlayer(uuid);
            if (p == null) continue;
            p.sendMessage(lang().get("duel.admin.force-ended-notify"));
            p.setWalkSpeed(0.2f);
            p.setVelocity(new Vector(0, 0, 0));
            p.setFallDistance(0f);
            // Guard: only clear/restore if a snapshot exists — an early-eliminated
            // party member already respawned into spectator mode has their snapshot
            // CONSUMED already. Without this check we'd wipe their correct items
            // and fail to restore anything (empty inventory after force-end).
            if (inv.hasSnapshot(uuid) && (cfg.isKitMode() || cfg.isOwnKeepMode())) {
                inv.clearInventory(p); inv.restoreInventory(p);
            }
            final Location pre = session.getPreLocation(uuid);
            if (pre != null) p.teleport(pre);
        }
        removeSpectators(session);
        // Tournament: cancel match, advance bracket — NOT a draw (admin action)
        plugin.getTournamentManager().onDuelForceEnd(session);
        plugin.getArenaManager().releaseArena(session.getArena());
        cleanupArenaEntitiesAndItems(session.getArena());
        scheduleDelayedCleanup(session.getArena());
        sessions.remove(session.getSessionId());
        session.getAllPlayers().forEach(playerIndex::remove);
        session.getAllPlayers().stream().filter(u -> !pendingRespawnRestores.containsKey(u)).forEach(inv::removeSnapshot);
    }

    /**
     * Shared final cleanup: releases the arena, removes session from maps,
     * cleans up arena items. Called AFTER rating+inventory have been processed.
     * Does NOT re-check tryStartCleanup() — callers do that.
     */
    private void finalizeCleanup(final DuelSession session) {
        session.setPhase(DuelSession.Phase.ENDED);
        session.cancelActiveTask();
        // Cancel the periodic item-below-floor cleanup task
        final org.bukkit.scheduler.BukkitTask ct = arenaCleanupTasks.remove(session.getSessionId());
        if (ct != null) ct.cancel();
        session.removeTimerBar();
        removeSpectators(session);
        // Restore UC cosmetics for all participants
        session.getAllPlayers().stream().map(Bukkit::getPlayer)
                .filter(java.util.Objects::nonNull)
                .forEach(p -> plugin.getUltraCosmeticsHook().restore(p));
        // Resolve bets: winners' side pays out, losers forfeit stake.
        // For draws, refundBets was already called before finalizeCleanup.
        final UUID winRepUuid = session.getWinners().isEmpty() ? null : session.getWinners().get(0);
        plugin.getBettingManager().resolveBets(session, winRepUuid);
        // Rollback first — restores all modified blocks (may spawn gravity items like sand).
        // Cleanup AFTER rollback so those newly-spawned entities are also removed.
        plugin.getArenaManager().releaseArena(session.getArena());
        // Entity/item cleanup must run AFTER the arena rollback completes.
        cleanupArenaEntitiesAndItems(session.getArena());
        scheduleDelayedCleanup(session.getArena());
        sessions.remove(session.getSessionId());
        session.getAllPlayers().forEach(playerIndex::remove);
        final InventoryCacheManager inv = plugin.getInventoryCacheManager();
        session.getAllPlayers().stream()
                .filter(u -> !pendingRespawnRestores.containsKey(u))
                .forEach(inv::removeSnapshot);
    }

    private void removeSpectators(final DuelSession session) {
        new ArrayList<>(session.getSpectators()).forEach(u -> {
            final Player sp = Bukkit.getPlayer(u);
            if (sp != null) plugin.getSpectatorManager().stopSpectating(sp);
        });
    }

    /**
     * Removes ALL non-player entities from the arena (items, minecarts, arrows,
     * end crystals, experience orbs, etc.).
     *
     * Uses {@code instanceof Player} as the exclusion filter so it works across
     * all Paper API versions without relying on EntityType enum constants that
     * may be renamed between minor versions.
     *
     * Called unconditionally from finalizeCleanup() — handles both OWN_DROP loot
     * and kit-session residue (TNT carts, arrows, crystals).
     */
    /**
     * Removes item entities that have fallen below the arena floor during combat.
     * Called every 3 seconds by arenaCleanupTasks to prevent debris accumulation.
     */
    /**
     * Schedules a follow-up arena cleanup 5 ticks after the duel ends.
     * Catches items/entities that spawned from block physics during rollback
     * (e.g., sand falling, items popping off destroyed surfaces).
     */
    private void scheduleDelayedCleanup(final Arena arena) {
        plugin.getServer().getScheduler().runTaskLater(plugin, () ->
                cleanupArenaEntitiesAndItems(arena), 5L);
    }

    private void cleanupItemsBelowArena(final Arena arena) {
        final Location min = arena.getMinPoint();
        final Location max = arena.getMaxPoint();
        if (min == null || max == null || min.getWorld() == null) return;
        final org.bukkit.World world = min.getWorld();
        final double floorY = min.getY() + 1;
        // Use getEntitiesByClass for targeted search — only Item type, avoids full entity scan
        world.getEntitiesByClass(org.bukkit.entity.Item.class).stream()
                .filter(item -> {
                    final Location loc = item.getLocation();
                    return world.equals(loc.getWorld())
                            && loc.getY() < floorY
                            && loc.getX() >= min.getX() - 5 && loc.getX() <= max.getX() + 5
                            && loc.getZ() >= min.getZ() - 5 && loc.getZ() <= max.getZ() + 5;
                })
                .forEach(org.bukkit.entity.Entity::remove);
    }

    private void cleanupArenaEntitiesAndItems(final Arena arena) {
        final Location min = arena.getMinPoint();
        final Location max = arena.getMaxPoint();
        if (min == null || min.getWorld() == null) return;
        final org.bukkit.World world = min.getWorld();

        // Issue 3 fix: items that fell through the floor may be in unloaded chunks.
        // Force-load the column of chunks around the arena so getEntities() finds them.
        if (max != null) {
            for (int cx = (min.getBlockX()-16)>>4; cx <= (max.getBlockX()+16)>>4; cx++)
                for (int cz = (min.getBlockZ()-16)>>4; cz <= (max.getBlockZ()+16)>>4; cz++)
                    world.getChunkAt(cx, cz);
        }

        world.getEntities().stream()
                .filter(e -> !(e instanceof org.bukkit.entity.Player))
                .filter(e -> {
                    final Location loc = e.getLocation();
                    if (!world.equals(loc.getWorld())) return false;
                    if (arena.contains(loc)) return true;
                    if (max == null) return false;
                    // Below-floor debris: same XZ column as arena, any Y below floor
                    return loc.getX() >= min.getX() - 16 && loc.getX() <= max.getX() + 16
                            && loc.getZ() >= min.getZ() - 16 && loc.getZ() <= max.getZ() + 16
                            && loc.getY() < min.getY() + 1;
                })
                .forEach(org.bukkit.entity.Entity::remove);
    }

    /**
     * Teleports any non-participant players found inside the arena
     * to the world spawn before the duel begins.
     */
    private void ejectStrangers(final DuelSession session) {
        final Arena arena = session.getArena();
        final java.util.Set<UUID> participants = new java.util.HashSet<>(session.getAllPlayers());
        for (final Player online : Bukkit.getOnlinePlayers()) {
            if (participants.contains(online.getUniqueId())) continue;
            if (plugin.getSpectatorManager().isSpectating(online)) continue;
            if (arena.contains(online.getLocation())) {
                final org.bukkit.Location safeSpot = online.getWorld().getSpawnLocation();
                online.teleport(safeSpot);
                lang().send(online, "duel.arena.ejected-stranger");
            }
        }
    }

    private static String formatTime(final int totalSeconds) {
        final int m = totalSeconds / 60, s = totalSeconds % 60;
        return m > 0 ? String.format("%d:%02d", m, s) : String.format("0:%02d", s);
    }

    private void beginCombat(final DuelSession session) {
        session.setPhase(DuelSession.Phase.COMBAT);
        startCombatTimer(session);

        final Component go = lang().get("duel.freeze.go");
        for (final UUID uuid : session.getAllPlayers()) {
            final Player p = Bukkit.getPlayer(uuid);
            if (p == null) continue;
            p.setWalkSpeed(0.2f);

            p.showTitle(Title.title(go, Component.empty(),
                    Title.Times.times(Duration.ZERO, Duration.ofSeconds(1),
                            Duration.ofMillis(500))));
        }
    }



    // ═══════════════════════════════════════════════════════════════
    //  Death handling  (called by DuelCombatListener)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Processes a player death inside a duel session. Returns {@code true}
     * when the duel has ended as a result of this death.
     */
    public boolean eliminatePlayer(final DuelSession session, final Player dead) {
        final DuelSettings cfg = session.getSettings();

        // Determine whether to restore snapshot on respawn
        final boolean restoreOnRespawn = !cfg.isOwnDropMode(); // KIT + OWN_KEEP → restore

        final List<UUID> newWinners = session.eliminate(dead.getUniqueId(), restoreOnRespawn);

        // Already-finalized mutual wipe: this is the SECOND near-simultaneous death
        // arriving after the deferred check below (further down) already ran and
        // finalized the session as a draw. Nothing left to do.
        if (session.isMutualWipe() && session.isEnded()) {
            return true;
        }

        if (newWinners == null) {
            // Duel continues — notify partial death in party
            for (final UUID uuid : session.getAllPlayers()) {
                final Player p = Bukkit.getPlayer(uuid);
                if (p != null) lang().send(p, "duel.result.partial-death", "player", dead.getName());
            }
            // Safety net: also register at the DuelManager level (mirrors endSession()'s
            // dead-loser handling). Without this, if the rest of the team finishes the
            // match before THIS player respawns, playerIndex.remove() during cleanup makes
            // getSession() return null on respawn/quit — the restore would never fire and
            // the kit items would remain permanently (dupe).
            final Location prePartial = session.getPreLocation(dead.getUniqueId());
            if (prePartial != null) pendingRespawnLocations.put(dead.getUniqueId(), prePartial);
            pendingRespawnRestores.put(dead.getUniqueId(), restoreOnRespawn);
            return false;
        }

        // A team was just wiped — but DON'T finalize immediately. A true mutual
        // kill (e.g. both players killed by the same End Crystal explosion) fires
        // TWO separate PlayerDeathEvents within the same tick: this death's
        // eliminate() call already returned non-null winners, but the OTHER
        // player's death event may still be queued to fire moments later in this
        // exact same tick. If we call endSession() right now, that second death
        // arrives AFTER the session is already marked ended — its mutual-wipe
        // flag gets set on a session nobody will ever look at again.
        //
        // Deferring by one tick lets any same-tick co-death register first and
        // flip isMutualWipe() BEFORE we decide how this match actually ends.
        Bukkit.getServer().getScheduler().runTask(plugin, () -> {
            if (session.isEnded()) return; // already finalized by another path
            if (session.isMutualWipe()) {
                log.info(lang().getRawf("log.mutual-kill-draw", "arena", session.getArena().getName()));
                endSessionDraw(session);
                return;
            }
            if (cfg.isOwnDropMode()) {
                startLootTimer(session);
            } else {
                endSession(session);
            }
        });
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Loot timer  (OWN_DROP only)
    // ═══════════════════════════════════════════════════════════════

    private void startLootTimer(final DuelSession session) {
        session.setPhase(DuelSession.Phase.LOOT);

        final BukkitTask task = new BukkitRunnable() {
            int seconds = lootTimer;

            @Override
            public void run() {
                if (session.isEnded()) { cancel(); return; }

                if (seconds <= 0) { endSession(session); cancel(); return; }

                final String secs = String.valueOf(seconds);
                for (final UUID uuid : session.getWinners()) {
                    final Player p = Bukkit.getPlayer(uuid);
                    if (p != null) p.sendActionBar(
                            lang().getf("duel.loot.timer-sub", "seconds", secs));
                }
                seconds--;
            }
        }.runTaskTimer(plugin, 0L, 20L);

        session.setActiveTask(task);
    }

    // ═══════════════════════════════════════════════════════════════
    //  End session
    // ═══════════════════════════════════════════════════════════════

    public void endSession(final DuelSession session) {
        if (session.isEnded() || !session.tryStartCleanup()) return;
        session.setPhase(DuelSession.Phase.ENDED);
        session.cancelActiveTask();

        final List<UUID> winners = session.getWinners();
        final List<UUID> losers  = session.getLosers();
        final DuelSettings cfg   = session.getSettings();

        // ── Rating (async) ────────────────────────────────────────
        // Every loser is rated — even if the winning side lost members early
        // and has fewer survivors than the losing team's full roster. Winners
        // are matched cyclically (wrap around) so each loser is still paired
        // with a real winner; a lone survivor who outlasted a whole team gets
        // credited for each opponent they (indirectly) helped defeat.
        if (!winners.isEmpty()) {
            for (int _li = 0; _li < losers.size(); _li++) {
                final UUID loseUUID = losers.get(_li);
                final UUID winUUID  = winners.get(_li % winners.size());
                plugin.getRatingManager().processMatch(
                        winUUID,  nameOf(winUUID),
                        loseUUID, nameOf(loseUUID),
                        result -> {
                            if (result == null) return;
                            final Player w = Bukkit.getPlayer(winUUID);
                            final Player l = Bukkit.getPlayer(loseUUID);
                            if (w != null) sendRatingMessage(w, result.winnerPointsGained(), result.winnerNewRating(), true);
                            if (l != null) sendRatingMessage(l, result.loserPointsLost(), result.loserNewRating(), false);
                        });
            }
        }

        // Tournament callback
        if (!winners.isEmpty() && !losers.isEmpty()) {
            final UUID _tw = winners.get(0);
            final UUID _tl = losers.get(0);
            plugin.getServer().getScheduler().runTaskLater(plugin,
                    () -> plugin.getTournamentManager().onDuelEnd(session, _tw, _tl), 3L);
        }

        // Log duel result
        duelLog.logEnd(
                new java.util.ArrayList<>(winners),
                new java.util.ArrayList<>(losers),
                cfg.hasWager()
                        ? cfg.getWager() * (winners.size() + losers.size()) * (1.0 - commissionPercent / 100.0)
                        : 0);

        // ── Wager payout (delayed 2 ticks — let Towny MONITOR run first) ──
        final Map<UUID, Double> _snap    = preDeathSnapshots.remove(session.getSessionId());
        final List<UUID>        _winners = new java.util.ArrayList<>(winners);
        final List<UUID>        _all     = new java.util.ArrayList<>(session.getAllPlayers());
        final boolean           _hasWager = cfg.hasWager() && plugin.hasEconomy();
        final double            _total    = _hasWager ? cfg.getWager() * (_winners.size() + losers.size()) : 0;
        final double            _prize    = _hasWager ? (_total - _total * commissionPercent / 100.0) / Math.max(1, _winners.size()) : 0;
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (!plugin.hasEconomy()) return;
            // 1. Restore snapshot → undo Towny / EssX death-economy transfer
            if (_snap != null) {
                _snap.forEach((uuid, expected) -> {
                    final org.bukkit.OfflinePlayer op = Bukkit.getOfflinePlayer(uuid);
                    final double actual = plugin.getEconomy().getBalance(op);
                    if      (actual < expected) plugin.getEconomy().depositPlayer(op, expected - actual);
                    else if (actual > expected) plugin.getEconomy().withdrawPlayer(op, actual - expected);
                });
            }
            // 2. Pay the legitimate wager prize to winners
            if (_hasWager && _prize > 0) {
                for (final UUID uuid : _winners) {
                    plugin.getEconomy().depositPlayer(Bukkit.getOfflinePlayer(uuid), _prize);
                    final Player pw = Bukkit.getPlayer(uuid);
                    if (pw != null) lang().send(pw, "duel.winnings", "amount", fmt(_prize));
                }
            }
        }, 2L);

        // ── Restore inventories + teleport back ───────────────────
        final InventoryCacheManager inv = plugin.getInventoryCacheManager();

        for (final UUID uuid : winners) {
            final Player p = Bukkit.getPlayer(uuid);
            if (p == null) continue;
            p.setWalkSpeed(0.2f); // unfreeze if still frozen

            // Guard: only clear/restore if a snapshot actually exists.
            // An early-eliminated party member who already respawned into spectator
            // mode has their snapshot CONSUMED already (single-use cache). Without this
            // check, clearInventory() would wipe their already-correct items and
            // restoreInventory() would fail silently — leaving them with an empty
            // inventory instead of their original items.
            if (inv.hasSnapshot(uuid) && (cfg.isKitMode() || cfg.isOwnKeepMode())) {
                inv.clearInventory(p);
                inv.restoreInventory(p);
            }
            // OWN_DROP winner keeps current inventory (collected loot)

            // Reset Wind Burst / Mace velocity before teleporting the player back.
            p.setVelocity(new Vector(0, 0, 0));
            p.setFallDistance(0f);
            final Location pre = session.getPreLocation(uuid);
            if (pre != null) p.teleport(pre);

            p.showTitle(Title.title(lang().get("duel.result.win"),
                    lang().getf("duel.result.win-details", "loser", nameOf(losers.isEmpty() ? uuid : losers.get(0))),
                    Title.Times.times(Duration.ZERO, Duration.ofSeconds(3), Duration.ofSeconds(1))));
        }

        for (final UUID uuid : losers) {
            final Player p   = Bukkit.getPlayer(uuid);
            if (p == null) continue;

            final Location pre = session.getPreLocation(uuid);

            if (!p.isDead()) {
                // ── Alive loser: process immediately ─────────────
                p.setWalkSpeed(0.2f);
                // Guard: only clear/restore if a snapshot still exists. An early-
                // eliminated party member who already respawned into spectator mode
                // (via DuelCombatListener Path 1) has their snapshot CONSUMED already.
                // Without this check we'd wipe their correct items and fail to
                // restore anything — leaving them with an empty inventory.
                if (inv.hasSnapshot(uuid) && (cfg.isKitMode() || cfg.isOwnKeepMode())) {
                    inv.clearInventory(p);
                    inv.restoreInventory(p);
                }
                // Reset velocity before teleporting.
                p.setVelocity(new Vector(0, 0, 0));
                p.setFallDistance(0f);
                if (pre != null) p.teleport(pre);
                p.showTitle(Title.title(lang().get("duel.result.lose"),
                        lang().getf("duel.result.lose-details", "winner", nameOf(winners.isEmpty() ? uuid : winners.get(0))),
                        Title.Times.times(Duration.ZERO, Duration.ofSeconds(3), Duration.ofSeconds(1))));
            } else {
                // ── Dead loser: store restore data for PlayerRespawnEvent ──
                if (pre != null) pendingRespawnLocations.put(uuid, pre);
                if (cfg.isKitMode() || cfg.isOwnKeepMode()) {
                    pendingRespawnRestores.put(uuid, Boolean.TRUE);
                } else {
                    pendingRespawnRestores.put(uuid, Boolean.FALSE);
                    inv.removeSnapshot(uuid);
                }
            }
        }

        // ── Spectators + timer cleanup ────────────────────────────
        session.removeTimerBar();
        removeSpectators(session);

        // ── Betting resolution ────────────────────────────────────
        // winners list was set by session.eliminate() earlier in eliminatePlayer().
        // Called here because endSession() does its own inline cleanup
        // and never goes through finalizeCleanup().
        plugin.getBettingManager().resolveBets(session,
                winners.isEmpty() ? null : winners.get(0));

        // ── Release arena ─────────────────────────────────────────
        plugin.getArenaManager().releaseArena(session.getArena());
        // Restore UC cosmetics for all participants
        session.getAllPlayers().stream().map(Bukkit::getPlayer)
                .filter(java.util.Objects::nonNull)
                .forEach(p -> plugin.getUltraCosmeticsHook().restore(p));
        cleanupArenaEntitiesAndItems(session.getArena());
        scheduleDelayedCleanup(session.getArena());

        // ── Remove from maps ─────────────────────────────────────
        sessions.remove(session.getSessionId());
        session.getAllPlayers().forEach(playerIndex::remove);

        // Only remove snapshots for players who are NOT awaiting a respawn restore.
        // Dead losers keep their snapshot in cache until PlayerRespawnEvent consumes it.
        session.getAllPlayers().stream()
                .filter(u -> !pendingRespawnRestores.containsKey(u))
                .forEach(inv::removeSnapshot);
    }

    // ═══════════════════════════════════════════════════════════════
    //  Forfeit / Disconnect  (called by PlayerConnectionListener)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Forfeits the duel for a player who disconnected or ran a forfeit command.
     * Their team loses; the opponent team wins. If in OWN_DROP mode, the
     * forfeiting player's cached inventory is dropped on the arena.
     */
    public void forfeitSession(final DuelSession session, final UUID forfeiterUuid) {
        if (session.isEnded() || !session.tryStartCleanup()) return;

        // ── Immediately stop the combat timer / BossBar ──
        session.cancelActiveTask();
        session.removeTimerBar();

        final DuelSettings cfg = session.getSettings();
        final InventoryCacheManager inv = plugin.getInventoryCacheManager();

        // ── Identify winner side ──────────────────────────────────
        final String team = session.getTeamOf(forfeiterUuid);
        final List<UUID> winners = "team1".equals(team)
                ? new ArrayList<>(session.getAliveTeam2())
                : new ArrayList<>(session.getAliveTeam1());

        // ── Rating: forfeit = win/loss only, NO kill credit ───────
        if (!winners.isEmpty()) {
            final UUID winnerUuid = winners.get(0);
            plugin.getRatingManager().processMatchForfeit(
                    winnerUuid,   nameOf(winnerUuid),
                    forfeiterUuid, nameOf(forfeiterUuid),
                    result -> {
                        if (result == null) return;
                        final Player w = Bukkit.getPlayer(winnerUuid);
                        if (w != null) sendRatingMessage(w, result.winnerPointsGained(), result.winnerNewRating(), true);
                    });
        }

        // ── Forfeiter's inventory ─────────────────────────────────
        // The player is still ONLINE during PlayerQuitEvent — we can act on their
        // live inventory directly and let Minecraft save it when they disconnect.
        final Player forfeiterPlayer = Bukkit.getPlayer(forfeiterUuid);

        if (cfg.isOwnDropMode()) {
            if (forfeiterPlayer != null) {
                // Drop at the player's EXACT position at quit time.
                // Using getMinPoint() (arena corner) was wrong — it may be
                // a wall, under the floor, or a bad-world Location that makes
                // dropItem() silently skip via the null-world guard.
                final Location dropAt = forfeiterPlayer.getLocation();
                inv.dropLiveInventory(forfeiterPlayer, dropAt);

                // Clear inventory directly WITHOUT closeInventory() —
                // calling closeInventory() during PlayerQuitEvent can interfere
                // with Bukkit's quit processing and suppress the item entities.
                final org.bukkit.inventory.PlayerInventory pi = forfeiterPlayer.getInventory();
                pi.clear();
                pi.setArmorContents(new org.bukkit.inventory.ItemStack[4]);
                pi.setItemInOffHand(null);
                // Minecraft will now save the empty inventory on disconnect
                inv.removeSnapshot(forfeiterUuid);
            } else {
                // Edge case: already fully offline — drop from snapshot as best-effort
                final Location dropLoc = session.getArena().getMinPoint();
                if (dropLoc != null && dropLoc.getWorld() != null) {
                    inv.dropCachedInventory(forfeiterUuid, dropLoc);
                }
            }
        } else {
            // KIT / OWN_KEEP
            if (forfeiterPlayer != null) {
                // Player is still online — restore their inventory immediately.
                // pendingRespawnRestore only fires on PlayerRespawnEvent (death),
                // NOT on reconnect, so the kit would persist through relog.
                // Restoring here causes Minecraft to save the correct inventory on quit.
                inv.clearInventory(forfeiterPlayer);
                inv.restoreInventory(forfeiterPlayer);
                // Teleport back if possible (they're about to disconnect but location saves too)
                final Location preLoc = session.getPreLocation(forfeiterUuid);
                if (preLoc != null) forfeiterPlayer.teleport(preLoc);
            } else {
                // Already offline — queue restoration for next respawn as best effort
                final Location preLoc = session.getPreLocation(forfeiterUuid);
                if (preLoc != null) pendingRespawnLocations.put(forfeiterUuid, preLoc);
                pendingRespawnRestores.put(forfeiterUuid, Boolean.TRUE);
            }
        }

        // ── Broadcast ─────────────────────────────────────────────
        winners.stream().map(Bukkit::getPlayer).filter(Objects::nonNull)
                .forEach(p -> p.sendMessage(
                        lang().getf("duel.disconnect.forfeit-broadcast", "player", nameOf(forfeiterUuid))));

        // ── Wager payout ──────────────────────────────────────────
        // FIX: forfeitSession bypasses endSession(), so wager was never paid out.
        if (cfg.hasWager() && plugin.hasEconomy()) {
            final double wager    = cfg.getWager();
            final double commPct  = plugin.getConfig().getDouble("economy.commission-percent", 10.0);
            final double payout   = wager * 2.0 * (1.0 - commPct / 100.0); // both stakes minus commission
            for (final UUID wUUID : winners) {
                plugin.getEconomy().depositPlayer(Bukkit.getOfflinePlayer(wUUID), payout / Math.max(1, winners.size()));
            }
            // Notify online winners
            winners.stream().map(Bukkit::getPlayer).filter(java.util.Objects::nonNull)
                    .forEach(pw -> lang().send(pw, "duel.wager.won", "amount", fmt(payout / Math.max(1, winners.size()))));
        }

        // Tournament callback
        plugin.getTournamentManager().onDuelForfeit(session, forfeiterUuid);

        // Log forfeit
        duelLog.logForfeit(nameOf(forfeiterUuid), winners);

        // ── Handle winners ────────────────────────────────────────
        if (!cfg.isOwnDropMode()) {
            // Call session.eliminate() so session.getWinners() is populated correctly.
            // finalizeCleanup() uses getWinners() to resolve bets — without this call,
            // getWinners() returns an empty list and all bets are incorrectly treated as losses.
            session.eliminate(forfeiterUuid, false);

            // KIT / OWN_KEEP: restore inventories and teleport winners NOW
            for (final UUID winUUID : winners) {
                final Player winner = Bukkit.getPlayer(winUUID);
                if (winner == null) continue;
                winner.setWalkSpeed(0.2f);
                winner.setVelocity(new Vector(0, 0, 0));
                winner.setFallDistance(0f);
                inv.clearInventory(winner);
                inv.restoreInventory(winner);
                final Location pre = session.getPreLocation(winUUID);
                if (pre != null) winner.teleport(pre);
                winner.showTitle(Title.title(
                        lang().get("duel.result.win"),
                        lang().getf("duel.result.win-details", "loser", nameOf(forfeiterUuid)),
                        Title.Times.times(Duration.ZERO, Duration.ofSeconds(3), Duration.ofSeconds(1))));
            }
            finalizeCleanup(session);

        } else {
            // OWN_DROP: give winners time to collect loot, then finalize.
            // IMPORTANT: do NOT call endSession() here — CAS guard already fired.
            // startForfeitLootTimer() calls finalizeCleanup() directly when done.
            session.eliminate(forfeiterUuid, false);
            startForfeitLootTimer(session, winners);
        }
    }

    /**
     * OWN_DROP forfeit loot timer — separated from the normal startLootTimer()
     * because that one calls endSession() which is blocked by the CAS guard after
     * forfeitSession() already consumed it. This version calls finalizeCleanup()
     * directly once the timer expires.
     */
    private void startForfeitLootTimer(final DuelSession session, final List<UUID> winnerList) {
        session.setPhase(DuelSession.Phase.LOOT);
        final BukkitTask task = new BukkitRunnable() {
            int seconds = lootTimer;
            @Override public void run() {
                if (seconds <= 0) {
                    // Teleport winners and finalize
                    for (final UUID wUUID : winnerList) {
                        final Player w = Bukkit.getPlayer(wUUID);
                        if (w == null) continue;
                        w.setWalkSpeed(0.2f);
                        w.setVelocity(new Vector(0, 0, 0));
                        w.setFallDistance(0f);
                        final Location pre = session.getPreLocation(wUUID);
                        if (pre != null) w.teleport(pre);
                    }
                    finalizeCleanup(session);
                    cancel();
                    return;
                }
                final String secs = String.valueOf(seconds);
                winnerList.stream().map(Bukkit::getPlayer).filter(Objects::nonNull)
                        .forEach(p -> p.sendActionBar(lang().getf("duel.loot.timer-sub", "seconds", secs)));
                seconds--;
            }
        }.runTaskTimer(plugin, 0L, 20L);
        session.setActiveTask(task);
    }

    // ═══════════════════════════════════════════════════════════════
    //  Queries
    // ═══════════════════════════════════════════════════════════════

    public DuelSession getSession(final Player p)  { return getSession(p.getUniqueId()); }
    public DuelSession getSession(final UUID uuid) {
        final UUID sid = playerIndex.get(uuid);
        return sid == null ? null : sessions.get(sid);
    }
    public boolean isInDuel(final Player p)  { return isInDuel(p.getUniqueId()); }
    public boolean isInDuel(final UUID uuid) { return playerIndex.containsKey(uuid); }

    public DuelRequest getPendingRequest(final UUID targetUuid) {
        return getFirstIncoming(targetUuid);
    }
    public boolean hasPendingRequest(final UUID targetUuid) {
        return getFirstIncoming(targetUuid) != null;
    }

    /** Returns true if this player already has an outgoing request to any target. */
    /** Count of non-expired incoming requests for the target. */
    public int pendingRequestCount(final UUID targetUuid) {
        final var list = incomingSenders.get(targetUuid);
        if (list == null) return 0;
        return (int) list.stream()
                .filter(s -> { DuelRequest r = outgoingRequests.get(s); return r != null && !r.isExpired(); })
                .count();
    }

    /** Returns all non-expired incoming requests for the target, oldest first. */
    public java.util.List<DuelRequest> getAllPendingRequests(final UUID targetUuid) {
        final var list = incomingSenders.get(targetUuid);
        if (list == null) return java.util.Collections.emptyList();
        return list.stream()
                .map(outgoingRequests::get)
                .filter(r -> r != null && !r.isExpired())
                .collect(java.util.stream.Collectors.toList());
    }

    /** Returns incoming request from a specific sender, or null. */
    public DuelRequest getPendingRequestFrom(final UUID targetUuid, final UUID senderUuid) {
        final DuelRequest req = outgoingRequests.get(senderUuid);
        if (req == null || !req.getTargetUuid().equals(targetUuid) || req.isExpired()) return null;
        return req;
    }

    // ── Internal helpers for dual-map request system ──────────────
    private DuelRequest getFirstIncoming(final UUID targetUuid) {
        final var list = incomingSenders.get(targetUuid);
        if (list == null) return null;
        for (final UUID sid : new java.util.ArrayList<>(list)) {
            final DuelRequest r = outgoingRequests.get(sid);
            if (r == null || r.isExpired()) {
                // Lazy cleanup of expired/missing entries
                list.remove(sid);
                if (r != null) outgoingRequests.remove(sid);
                continue;
            }
            return r;
        }
        return null;
    }
    private DuelRequest consumeIncomingRequest(final UUID targetUuid, final UUID specificSender) {
        final DuelRequest req = specificSender != null
                ? outgoingRequests.get(specificSender)
                : getFirstIncoming(targetUuid);
        if (req == null || req.isExpired()) return null;
        removeSenderRequest(req.getSenderUuid());
        return req;
    }
    private void removeSenderRequest(final UUID senderUuid) {
        final DuelRequest req = outgoingRequests.remove(senderUuid);
        if (req != null) {
            final var list = incomingSenders.get(req.getTargetUuid());
            if (list != null) list.remove(senderUuid);
        }
    }
    private void removeSenderByTarget(final UUID targetUuid) {
        final DuelRequest req = getFirstIncoming(targetUuid);
        if (req != null) removeSenderRequest(req.getSenderUuid());
    }

    public boolean hasOutgoingRequest(final UUID senderUuid) {
        final DuelRequest req = outgoingRequests.get(senderUuid);
        if (req == null) return false;
        if (req.isExpired()) {
            // Lazy cleanup — timer may have been lost; clear stale entry
            removeSenderRequest(senderUuid);
            cancelRequestTask(senderUuid);
            return false;
        }
        return true;
    }

    // ═══════════════════════════════════════════════════════════════
    //  Cleanup
    // ═══════════════════════════════════════════════════════════════

    // ═══════════════════════════════════════════════════════════════
    //  Pending respawn accessors
    // ═══════════════════════════════════════════════════════════════

    /**
     * Consumes and returns the pre-duel respawn location for a player whose
     * session already ended before they respawned. Returns {@code null} if none.
     * Called by {@link com.customduels.listeners.DuelCombatListener#onPlayerRespawn}.
     */
    public Location consumePendingRespawnLocation(final UUID uuid) {
        return pendingRespawnLocations.remove(uuid);
    }

    /** Discards any DuelManager-level pending restore entries without applying them.
     *  Used after Path 1 (party, session still active) already handled the restore
     *  via the session-level map, to avoid a stale duplicate entry lingering. */
    public void discardPendingRespawnData(final UUID uuid) {
        pendingRespawnLocations.remove(uuid);
        pendingRespawnRestores.remove(uuid);
    }

    /**
     * Called when a player disconnects WHILE DEAD (death screen, never clicked
     * Respawn). PlayerRespawnEvent timing on reconnect isn't guaranteed across all
     * server/client versions, so we apply the restore directly here — the player
     * object is still valid during PlayerQuitEvent and Minecraft saves whatever
     * state we leave it in right before the connection closes.
     *
     * Covers: 1v1 loser who died and quit without respawning, AND party players
     * eliminated early who quit before the rest of the match concludes.
     */
    public boolean handleQuitWhileDead(final Player player) {
        return applyPendingRespawnRestore(player);
    }

    /**
     * Consumes and APPLIES any pending respawn restore for this player —
     * inventory restore (or clear, for OWN_DROP) plus teleport. Safe to call
     * even when nothing is pending (returns {@code false}, no-op).
     *
     * Shared by {@link #handleQuitWhileDead} (applied at disconnect, while the
     * player object is still valid) and {@code PlayerConnectionListener.onPlayerJoin}
     * (safety net — in case the quit-time path was somehow missed).
     */
    public boolean applyPendingRespawnRestore(final Player player) {
        final UUID uuid = player.getUniqueId();
        final Boolean restore = pendingRespawnRestores.remove(uuid);
        final Location loc    = pendingRespawnLocations.remove(uuid);
        if (restore == null && loc == null) return false;

        final InventoryCacheManager inv = plugin.getInventoryCacheManager();
        if (restore != null) {
            if (restore) { inv.clearInventory(player); inv.restoreInventory(player); }
            else         { inv.clearInventory(player); inv.removeSnapshot(uuid); }
        }
        if (loc != null) {
            try { player.teleport(loc); } catch (final Exception ignored) { /* best effort */ }
        }
        return true;
    }

    /**
     * Consumes and returns the inventory-restore flag for a player whose
     * session already ended before they respawned.
     * {@code true} = restore snapshot; {@code false} = clear only (OWN_DROP).
     * Returns {@code null} if no pending data exists for this player.
     */
    public Boolean consumePendingRespawnRestore(final UUID uuid) {
        return pendingRespawnRestores.remove(uuid);
    }

    public void cleanup() {
        requestTasks.values().forEach(BukkitTask::cancel);
        new ArrayList<>(sessions.values()).forEach(this::endSession);
        sessions.clear();
        playerIndex.clear();
        outgoingRequests.clear();
        incomingSenders.clear();
        pendingGuiStates.clear();
        pendingRespawnLocations.clear();
        pendingRespawnRestores.clear();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Private helpers
    // ═══════════════════════════════════════════════════════════════

    private void expireRequest(final UUID senderUuid) {
        requestTasks.remove(senderUuid);
        final DuelRequest req = outgoingRequests.get(senderUuid);
        if (req == null || !req.isExpired()) return;
        removeSenderRequest(senderUuid);

        final UUID tgtUuid = req.getTargetUuid();
        final Player target = Bukkit.getPlayer(tgtUuid);
        if (target != null) lang().send(target, "duel.request.expired-receiver", "sender", req.getSenderName());
        final Player sender = Bukkit.getPlayer(senderUuid);
        if (sender != null) lang().send(sender, "duel.request.expired-sender", "target", req.getTargetName());
    }

    private void cancelRequest(final UUID senderUuid) {
        removeSenderRequest(senderUuid);
        cancelRequestTask(senderUuid);
    }

    private void cancelRequestTask(final UUID senderUuid) {
        final BukkitTask t = requestTasks.remove(senderUuid);
        if (t != null) t.cancel();
    }

    private boolean deductWager(final Player p, final double amount) {
        if (!plugin.hasEconomy()) return false;
        if (plugin.getEconomy().getBalance(p) < amount) return false;
        plugin.getEconomy().withdrawPlayer(p, amount);
        lang().send(p, "duel.wager.taken", "amount", fmt(amount));
        return true;
    }

    private void refundWager(final Player p, final double amount) {
        if (plugin.hasEconomy()) plugin.getEconomy().depositPlayer(p, amount);
    }

    private double balance(final Player p) {
        return plugin.hasEconomy() ? plugin.getEconomy().getBalance(p) : 0.0;
    }

    private void sendRatingMessage(final Player p, final int delta, final int total,
                                   final boolean won) {
        if (won) {
            if (delta > 0) {
                lang().send(p, "duel.rating-change.gained",
                        "amount", String.valueOf(delta), "total", String.valueOf(total));
            } else {
                lang().send(p, "duel.rating-change.no-gain-zero");
            }
        } else {
            if (delta > 0) {
                lang().send(p, "duel.rating-change.lost",
                        "amount", String.valueOf(delta), "total", String.valueOf(total));
            }
        }
    }

    private LanguageManager lang() { return plugin.getLanguageManager(); }

    private static String nameOf(final UUID uuid) {
        final Player p = Bukkit.getPlayer(uuid);
        if (p != null) return p.getName();
        final String cached = Bukkit.getOfflinePlayer(uuid).getName();
        return cached != null ? cached : uuid.toString().substring(0, 8);
    }

    private static String fmt(final double v) {
        return v == Math.floor(v) ? String.format("%.0f", v) : String.format("%.2f", v);
    }
}
