package com.customduels.objects;

import org.bukkit.Location;
import org.bukkit.boss.BossBar;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Live state of one active duel match, including team rosters, elimination
 * tracking, spectators, and the combat timer.
 */
public final class DuelSession {

    public enum Phase { FREEZE, COMBAT, LOOT, ENDED }

    private final UUID       sessionId = UUID.randomUUID();
    private final Arena      arena;
    private final DuelSettings settings;
    private final List<UUID> team1;
    private final List<UUID> team2;
    private final Map<UUID, Location> preLocations           = new HashMap<>();
    private final Set<UUID>           aliveTeam1             = new LinkedHashSet<>();
    private final Set<UUID>           aliveTeam2             = new LinkedHashSet<>();
    private final Map<UUID, Boolean>  pendingRespawnRestore  = new ConcurrentHashMap<>();
    private final Set<UUID>           spectators             = ConcurrentHashMap.newKeySet();
    private volatile Phase            phase                  = Phase.FREEZE;
    private final AtomicBoolean       cleanupStarted         = new AtomicBoolean(false);
    private BukkitTask                activeTask;
    private String                    resolvedKitId = null; // set when randomKit is used

    public void   setResolvedKitId(final String id) { this.resolvedKitId = id; }
    public String getResolvedKitId()                { return resolvedKitId;    }

    private BossBar                   timerBar;
    private List<UUID>                winners                = Collections.emptyList();
    private List<UUID>                losers                 = Collections.emptyList();

    public DuelSession(Arena arena, DuelSettings settings, List<UUID> team1, List<UUID> team2) {
        this.arena    = arena;
        this.settings = settings;
        this.team1    = Collections.unmodifiableList(new ArrayList<>(team1));
        this.team2    = Collections.unmodifiableList(new ArrayList<>(team2));
        aliveTeam1.addAll(team1);
        aliveTeam2.addAll(team2);
    }

    // ── Pre-locations ──────────────────────────────────────────
    public void     setPreLocation(UUID uuid, Location loc) { preLocations.put(uuid, loc.clone()); }
    public Location getPreLocation(UUID uuid)               { Location l = preLocations.get(uuid); return l == null ? null : l.clone(); }

    // ── Elimination ─────────────────────────────────────────────
    private boolean resultFinalized = false;
    private boolean mutualWipe      = false;

    /**
     * Eliminates a player. Returns the winners list once a team is fully
     * wiped, or {@code null} if the duel continues (partial death in a party).
     *
     * <p><strong>Mutual-wipe handling:</strong> if BOTH teams end up wiped
     * (e.g. a Crystal-kit double-kill where both players die in the same
     * tick), the second {@code eliminate()} call would otherwise silently
     * OVERWRITE the first team's win — producing an empty winners list and
     * an incorrect single loser. Once a result has already been finalized,
     * a second team-wipe instead sets {@link #isMutualWipe()} and returns an
     * empty list; the caller should treat this as a draw, not a normal win.
     */
    public List<UUID> eliminate(UUID uuid, boolean restoreOnRespawn) {
        pendingRespawnRestore.put(uuid, restoreOnRespawn);
        boolean t1 = aliveTeam1.remove(uuid);
        boolean t2 = !t1 && aliveTeam2.remove(uuid);

        final boolean team1Wiped = t1 && aliveTeam1.isEmpty();
        final boolean team2Wiped = t2 && aliveTeam2.isEmpty();

        if (team1Wiped || team2Wiped) {
            if (resultFinalized) {
                // The OTHER team was already wiped by an earlier call in this
                // same death sequence — both teams died together. Don't
                // overwrite the first result with a wrong one-sided outcome.
                mutualWipe = true;
                return Collections.emptyList();
            }
            resultFinalized = true;
            if (team1Wiped) setResult(new ArrayList<>(aliveTeam2), team1);
            else             setResult(new ArrayList<>(aliveTeam1), team2);
            return winners;
        }
        return null;
    }

    /** True if both teams were wiped within the same death sequence (mutual kill). */
    public boolean isMutualWipe() { return mutualWipe; }

    private void setResult(List<UUID> w, List<UUID> l) { winners = Collections.unmodifiableList(w); losers = Collections.unmodifiableList(l); }

    // ── Player queries ──────────────────────────────────────────
    public boolean   containsPlayer(UUID u) { return team1.contains(u) || team2.contains(u); }
    public boolean   isAlive(UUID u)        { return aliveTeam1.contains(u) || aliveTeam2.contains(u); }
    public String    getTeamOf(UUID u)      { return team1.contains(u) ? "team1" : team2.contains(u) ? "team2" : null; }
    public List<UUID> getAllPlayers()       { List<UUID> a = new ArrayList<>(team1); a.addAll(team2); return a; }
    public Set<UUID> getAliveTeam1()        { return Collections.unmodifiableSet(aliveTeam1); }
    public Set<UUID> getAliveTeam2()        { return Collections.unmodifiableSet(aliveTeam2); }
    public Boolean   getPendingRespawnRestore(UUID u) { return pendingRespawnRestore.remove(u); }

    // ── Spectators ──────────────────────────────────────────────
    public void addSpectator(UUID uuid)    { spectators.add(uuid); }
    public void removeSpectator(UUID uuid) { spectators.remove(uuid); }
    public Set<UUID> getSpectators()       { return Collections.unmodifiableSet(spectators); }
    public boolean isSpectator(UUID uuid)  { return spectators.contains(uuid); }

    // ── Tasks / BossBar ─────────────────────────────────────────
    public void setActiveTask(BukkitTask task) { if (activeTask != null && !activeTask.isCancelled()) activeTask.cancel(); this.activeTask = task; }
    public void cancelActiveTask()             { if (activeTask != null) { activeTask.cancel(); activeTask = null; } }
    public void setTimerBar(BossBar bar)       { this.timerBar = bar; }
    public BossBar getTimerBar()               { return timerBar; }
    public void removeTimerBar()               { if (timerBar != null) { timerBar.removeAll(); timerBar = null; } }

    // ── Accessors ───────────────────────────────────────────────
    public UUID         getSessionId() { return sessionId; }
    public Arena        getArena()     { return arena;     }
    public DuelSettings getSettings()  { return settings;  }
    public List<UUID>   getTeam1()     { return team1;     }
    public List<UUID>   getTeam2()     { return team2;     }
    public Phase        getPhase()     { return phase;     }
    public List<UUID>   getWinners()   { return winners;   }
    public List<UUID>   getLosers()    { return losers;    }
    public boolean      isEnded()      { return phase == Phase.ENDED; }
    /** CAS guard — only the first caller proceeds; prevents double rating/stat processing. */
    public boolean      tryStartCleanup()        { return cleanupStarted.compareAndSet(false, true); }
    public void         setPhase(Phase p) { this.phase = p; }
}