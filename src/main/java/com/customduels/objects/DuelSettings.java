package com.customduels.objects;

/**
 * Immutable configuration for one duel match.
 *
 * <p>Built via {@link Builder} by DuelSetupState when the sender confirms the GUI.
 * Includes the preferred arena name (null = auto-pick any free arena).
 */
public final class DuelSettings {

    public enum DuelMode { KIT, OWN_KEEP, OWN_DROP }

    private final DuelMode mode;
    private final String   kitId;
    private final double   wager;
    private final String   preferredArenaName; // null = auto-select
    private final boolean  randomKit;           // pick a random kit at session start

    private DuelSettings(final Builder b) {
        this.randomKit          = b.randomKit;
        this.mode               = b.mode;
        this.kitId              = b.kitId;
        this.wager              = b.wager;
        this.preferredArenaName = b.preferredArenaName;
    }

    // ── Factories ────────────────────────────────────────────────

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private DuelMode mode  = DuelMode.KIT;
        private String   kitId = null;
        private double   wager = 0.0;
        private String   preferredArenaName = null;
        private boolean  randomKit          = false;

        public Builder mode(DuelMode m)              { this.mode = m;               return this; }
        public Builder kitId(String id)              { this.kitId = id;             return this; }
        public Builder wager(double w)               { this.wager = w;              return this; }
        public Builder preferredArena(String name)   { this.preferredArenaName = name; return this; }
        public Builder randomKit(boolean r)          { this.randomKit = r;             return this; }
        public DuelSettings build()                  { return new DuelSettings(this); }
    }

    // ── Accessors ─────────────────────────────────────────────────

    public DuelMode getMode()               { return mode;               }
    public String   getKitId()              { return kitId;              }
    public double   getWager()              { return wager;              }
    public String   getPreferredArenaName() { return preferredArenaName; }

    public boolean isKitMode()           { return mode == DuelMode.KIT;      }
    public boolean isOwnKeepMode()       { return mode == DuelMode.OWN_KEEP; }
    public boolean isOwnDropMode()       { return mode == DuelMode.OWN_DROP; }
    public boolean hasWager()            { return wager > 0;                 }
    public boolean hasPreferredArena()   { return preferredArenaName != null; }
    public boolean isRandomKit()         { return randomKit; }
}