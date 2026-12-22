package dev.rosewood.rosechat.moderation.ai.central;

import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * One exact current event's bounded slowmode drain decision. Holds neither a
 * pending request nor a message/receipt. The caller supplies the source-bound
 * active lease at drain; ordinary delivery never waits on this object.
 */
public final class QueuedPublicationVerdict {

    public enum Drain {
        PUBLISH, WITHHOLD_NEW, WITHHOLD_ALREADY
    }

    private enum State {
        OPEN, VALID_BLOCK, RELEASED, WITHHELD
    }

    private final UUID eventId;
    private final UUID senderId;
    private final String channelId;
    private State state = State.OPEN;

    QueuedPublicationVerdict(UUID eventId, UUID senderId, String channelId) {
        this.eventId = Objects.requireNonNull(eventId, "eventId");
        this.senderId = Objects.requireNonNull(senderId, "senderId");
        this.channelId = Objects.requireNonNull(channelId, "channelId");
    }

    // Only the engine's validated, current, late public BLOCK path records this.
    synchronized void recordValidLateBlock() {
        if (state == State.OPEN) {
            state = State.VALID_BLOCK;
        }
    }

    public synchronized Drain atDrain(UUID eventId, UUID senderId, String channelId, BooleanSupplier currentExactLease) {
        if (!this.eventId.equals(eventId) || !this.senderId.equals(senderId) || !this.channelId.equals(channelId)) {
            return Drain.PUBLISH; // Do not consume another event's verdict.
        }
        if (state == State.RELEASED) {
            return Drain.PUBLISH;
        }
        // The original exact dequeue already made and recorded this decision.
        // A replay cannot resurrect it, even if the original lease is now stale.
        if (state == State.WITHHELD) {
            return Drain.WITHHOLD_ALREADY;
        }
        // Unknown/stale authority on the first drain still fails open.
        if (state == State.VALID_BLOCK && currentExactLease.getAsBoolean()) {
            state = State.WITHHELD;
            return Drain.WITHHOLD_NEW;
        }
        state = State.RELEASED;
        return Drain.PUBLISH;
    }

    synchronized boolean wasWithheldAtDrain() {
        return state == State.WITHHELD;
    }
}
