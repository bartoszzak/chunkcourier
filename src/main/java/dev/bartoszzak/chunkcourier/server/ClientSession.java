package dev.bartoszzak.chunkcourier.server;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One hash-matched client. Created only after a successful handshake; a
 * vanilla client (or one whose hash was rejected) never gets a session and is
 * therefore invisible to the delegation manager.
 */
public final class ClientSession {
    public final UUID uuid;
    public final String playerName;
    public final String matchedPresetId;

    /** Assignments currently in flight (assigned or uploading). Server thread only. */
    public final AtomicInteger inflight = new AtomicInteger();

    public final AtomicLong assigned = new AtomicLong();
    public final AtomicLong committed = new AtomicLong();
    public final AtomicLong rejected = new AtomicLong();
    public final AtomicLong declined = new AtomicLong();
    public final AtomicLong expired = new AtomicLong();

    public ClientSession(UUID uuid, String playerName, String matchedPresetId) {
        this.uuid = uuid;
        this.playerName = playerName;
        this.matchedPresetId = matchedPresetId;
    }

    @Override
    public String toString() {
        return playerName + "[" + matchedPresetId + " inflight=" + inflight.get()
                + " committed=" + committed.get() + " rejected=" + rejected.get()
                + " declined=" + declined.get() + " expired=" + expired.get() + "]";
    }
}
