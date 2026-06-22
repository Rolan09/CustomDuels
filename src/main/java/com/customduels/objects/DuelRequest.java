package com.customduels.objects;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Immutable pending duel request sent from one player/party leader to another.
 *
 * <p>Created by {@link com.customduels.managers.DuelManager} after the sender
 * confirms settings in the GUI. A Bukkit scheduler task runs alongside each
 * request to expire it after the configured timeout.
 *
 * <h3>Party duels</h3>
 * For Party vs Party challenges, {@link #senderTeam} and {@link #targetTeam}
 * carry all member UUIDs in spawn-slot order (index 0 = slot 1, …). In a
 * plain 1v1 these lists each contain exactly one element.
 */
public final class DuelRequest {

    private final UUID requestId   = UUID.randomUUID();
    private final UUID senderUuid;
    private final String senderName;
    private final UUID targetUuid;
    private final String targetName;
    private final DuelSettings settings;
    private final long expiresAtMs;

    /** Ordered team members — index = spawn slot - 1. */
    private final List<UUID> senderTeam;
    private final List<UUID> targetTeam;

    // ── Constructor ───────────────────────────────────────────────

    /** Creates a plain 1v1 request. */
    public DuelRequest(final UUID senderUuid, final String senderName,
                       final UUID targetUuid, final String targetName,
                       final DuelSettings settings, final int timeoutSeconds) {
        this(senderUuid, senderName, targetUuid, targetName, settings, timeoutSeconds,
             List.of(senderUuid), List.of(targetUuid));
    }

    /** Creates a Party vs Party request. */
    public DuelRequest(final UUID senderUuid, final String senderName,
                       final UUID targetUuid, final String targetName,
                       final DuelSettings settings, final int timeoutSeconds,
                       final List<UUID> senderTeam, final List<UUID> targetTeam) {
        this.senderUuid  = senderUuid;
        this.senderName  = senderName;
        this.targetUuid  = targetUuid;
        this.targetName  = targetName;
        this.settings    = settings;
        this.expiresAtMs = System.currentTimeMillis() + timeoutSeconds * 1_000L;
        this.senderTeam  = Collections.unmodifiableList(senderTeam);
        this.targetTeam  = Collections.unmodifiableList(targetTeam);
    }

    // ── Helpers ───────────────────────────────────────────────────

    public boolean isExpired()   { return System.currentTimeMillis() > expiresAtMs; }
    public boolean isPartyDuel() { return senderTeam.size() > 1; }
    public int     teamSize()    { return senderTeam.size(); }

    // ── Accessors ─────────────────────────────────────────────────

    public UUID         getRequestId()  { return requestId;  }
    public UUID         getSenderUuid() { return senderUuid; }
    public String       getSenderName() { return senderName; }
    public UUID         getTargetUuid() { return targetUuid; }
    public String       getTargetName() { return targetName; }
    public DuelSettings getSettings()   { return settings;   }
    public List<UUID>   getSenderTeam() { return senderTeam; }
    public List<UUID>   getTargetTeam() { return targetTeam; }
}
