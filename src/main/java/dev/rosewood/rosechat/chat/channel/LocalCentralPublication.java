package dev.rosewood.rosechat.chat.channel;

import dev.rosewood.rosechat.moderation.ai.central.CentralModerationIds;
import dev.rosewood.rosechat.moderation.ai.central.QueuedPublicationVerdict;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** One local moderation event carried through native dispatch, not a remote message identity. */
public final class LocalCentralPublication {

    /** Immutable moderation identity. The transport still owns its separate native message UUID. */
    public record Source(UUID eventId, UUID senderId, String channelId) {
        public Source {
            Objects.requireNonNull(eventId, "eventId");
            Objects.requireNonNull(senderId, "senderId");
            Objects.requireNonNull(channelId, "channelId");
            if (channelId.isBlank()) throw new IllegalArgumentException("channelId is blank");
        }

        public boolean matches(UUID sender, String channel) {
            return senderId.equals(sender) && channelId.equals(channel);
        }

        public String externalMessageId() {
            return CentralModerationIds.externalMessageId(eventId);
        }

        public String canonicalMessageId() {
            return CentralModerationIds.canonicalMessageId(eventId);
        }
    }

    private final Source source;
    private final BooleanSupplier validLease;
    private final Consumer<UUID> acknowledgement;
    private final QueuedPublicationVerdict queuedVerdict;
    private final Runnable recordQueueWithheld;
    private final AtomicBoolean acknowledged = new AtomicBoolean();

    public LocalCentralPublication(Source source, BooleanSupplier validLease, Consumer<UUID> acknowledgement) {
        this(source, validLease, acknowledgement, null, () -> {});
    }

    public LocalCentralPublication(Source source, BooleanSupplier validLease, Consumer<UUID> acknowledgement,
                                   QueuedPublicationVerdict queuedVerdict, Runnable recordQueueWithheld) {
        this.source = Objects.requireNonNull(source, "source");
        this.validLease = Objects.requireNonNull(validLease, "validLease");
        this.acknowledgement = Objects.requireNonNull(acknowledgement, "acknowledgement");
        this.queuedVerdict = queuedVerdict;
        this.recordQueueWithheld = Objects.requireNonNull(recordQueueWithheld, "recordQueueWithheld");
    }

    /** Evaluate only a real slowmode dequeue, before native logging, sends or providers. */
    public boolean withholdAtSlowmodeDrain(UUID sender, String channel) {
        if (queuedVerdict == null || !source.matches(sender, channel)) {
            return false;
        }
        var result = queuedVerdict.atDrain(source.eventId(), sender, channel, () -> {
            try {
                return validLease.getAsBoolean();
            } catch (RuntimeException ignored) {
                return false; // Missing current policy/epoch remains fail-open for delivery.
            }
        });
        if (result == QueuedPublicationVerdict.Drain.WITHHOLD_NEW) {
            recordQueueWithheld.run();
        }
        return result != QueuedPublicationVerdict.Drain.PUBLISH;
    }

    /** A local queue may outlive its moderation engine. Never refresh this deadline on dequeuing. */
    public static BooleanSupplier boundedLease(BooleanSupplier generation, LongSupplier nanoTime, Duration ttl) {
        Objects.requireNonNull(generation, "generation");
        Objects.requireNonNull(nanoTime, "nanoTime");
        long lifetime = Objects.requireNonNull(ttl, "ttl").toNanos();
        if (lifetime <= 0 || lifetime > Duration.ofSeconds(30).toNanos()) {
            throw new IllegalArgumentException("publication lease must be between zero and 30 seconds");
        }
        long started = nanoTime.getAsLong();
        return () -> {
            long elapsed = nanoTime.getAsLong() - started;
            return elapsed >= 0 && elapsed < lifetime && generation.getAsBoolean();
        };
    }

    public boolean isUsable(UUID sender, String channel) {
        return source.matches(sender, channel) && validLease.getAsBoolean();
    }

    public Source source() {
        return source;
    }

    /** Only the local sender's successful dispatch may acknowledge the exact native log UUID. */
    public void acknowledgeSenderLog(UUID sender, String channel, UUID messageId) {
        if (messageId == null || !isUsable(sender, channel)
                || !acknowledged.compareAndSet(false, true)) {
            return;
        }
        acknowledgement.accept(messageId);
    }
}
