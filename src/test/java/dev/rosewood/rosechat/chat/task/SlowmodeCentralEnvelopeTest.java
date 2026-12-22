package dev.rosewood.rosechat.chat.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.rosewood.rosechat.chat.channel.Channel;
import dev.rosewood.rosechat.chat.channel.ChannelMessageOptions;
import dev.rosewood.rosechat.chat.channel.LocalCentralPublication;
import dev.rosewood.rosechat.message.RosePlayer;
import dev.rosewood.rosechat.moderation.ai.AiModerationMetrics;
import dev.rosewood.rosechat.moderation.ai.central.CentralModerationDecision;
import dev.rosewood.rosechat.moderation.ai.central.CentralModerationEngine;
import dev.rosewood.rosechat.moderation.ai.central.ChannelProfile;
import java.time.Clock;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class SlowmodeCentralEnvelopeTest {
    @Test
    void realQueueReleasePreservesExactEnvelopeAndOnlyChangesPacing() {
        var now = new AtomicLong(100L);
        var envelope = envelope(UUID.randomUUID(), now, new AtomicBoolean(true), new ArrayList<>());
        var options = options(envelope);
        var channel = new TestChannel();
        channel.getMessageLog().addMessage(options);
        now.addAndGet(Duration.ofSeconds(10).toNanos());
        new SlowmodeTask(channel, 10_000).run(); // Real dequeue; fixture intentionally has no Bukkit timer.
        assertTrue(channel.getMessageLog().getMessages().isEmpty());
        var released = channel.deliveries.getFirst();
        assertSame(envelope, released.centralPublication());
        assertEquals(options.forSlowmodeRelease(), released);
        assertTrue(released.bypassSlowmode());
        assertFalse(options.bypassSlowmode());
        assertTrue(released.centralPublication().isUsable(envelope.source().senderId(), "test"));
    }

    @Test
    void oldGenerationOrExpiryCannotReuseQueuedReceiptButLocalDeliveryStillRuns() {
        for (boolean retire : new boolean[] {false, true}) {
            var now = new AtomicLong(500L);
            var current = new AtomicBoolean(true);
            var receipts = new ArrayList<UUID>();
            var envelope = envelope(UUID.randomUUID(), now, current, receipts);
            var channel = new TestChannel();
            channel.getMessageLog().addMessage(options(envelope));
            if (retire) current.set(false);
            else now.addAndGet(Duration.ofSeconds(30).toNanos());
            new SlowmodeTask(channel, 10_000).run();
            assertEquals(1, channel.deliveries.size());
            var released = channel.deliveries.getFirst();
            assertEquals("fictitious queued chat", released.message());
            assertSame(envelope, released.centralPublication());
            assertFalse(released.centralPublication().isUsable(envelope.source().senderId(), "test"));
            released.centralPublication().acknowledgeSenderLog(envelope.source().senderId(), "test", UUID.randomUUID());
            assertTrue(receipts.isEmpty());
        }
    }

    @Test
    void actualDequeueWithholdsOnlyTheExactCurrentEventEvenForEqualText() {
        try (var owner = new BlockFixture()) {
            var now = new AtomicLong(100L);
            var audit = new AtomicInteger();
            var original = new ArrayList<UUID>();
            var blockedEnvelope = owner.envelope(owner.event.eventId, now, new AtomicBoolean(true), audit, original);
            var differentEvent = owner.envelope(UUID.randomUUID(), now, new AtomicBoolean(true), audit, original);
            var channel = new TestChannel();
            channel.getMessageLog().addMessage(options(differentEvent));
            channel.getMessageLog().addMessage(options(blockedEnvelope));
            var task = new SlowmodeTask(channel, 10_000);
            task.releaseNext(p -> owner.event.senderId); // Only the fixture supplies the offline test UUID.
            task.releaseNext(p -> owner.event.senderId);
            assertEquals(1, channel.deliveries.size());
            assertSame(differentEvent, channel.deliveries.getFirst().centralPublication());
            assertEquals(1, audit.get());
            assertEquals(List.of(), original);
            assertTrue(channel.getMessageLog().getMessages().isEmpty());
        }
    }

    @Test
    void exactAlreadyWithheldQueueReplayRemainsWithheldAfterItsLeaseButAnotherEventDoesNot() {
        try (var owner = new BlockFixture()) {
            var now = new AtomicLong(500L);
            var audit = new AtomicInteger();
            var receipts = new ArrayList<UUID>();
            var expiredEnvelope = owner.envelope(owner.event.eventId, now, new AtomicBoolean(true), audit, receipts);
            var channel = new TestChannel();
            var task = new SlowmodeTask(channel, 10_000);
            channel.getMessageLog().addMessage(options(expiredEnvelope));
            task.releaseNext(p -> owner.event.senderId);
            assertEquals(1, audit.get());
            now.addAndGet(Duration.ofSeconds(30).toNanos());
            assertFalse(expiredEnvelope.isUsable(owner.event.senderId, "test"));
            channel.getMessageLog().addMessage(options(expiredEnvelope));
            var unrelated = owner.envelope(UUID.randomUUID(), now, new AtomicBoolean(true), audit, receipts);
            channel.getMessageLog().addMessage(options(unrelated));
            task.releaseNext(p -> owner.event.senderId);
            task.releaseNext(p -> owner.event.senderId);
            assertEquals(1, channel.deliveries.size());
            assertSame(unrelated, channel.deliveries.getFirst().centralPublication());
            assertEquals(1, audit.get());
            assertEquals(List.of(), receipts);
        }
    }

    @Test
    void expiredRetiredReclassifiedAndWrongSenderQueuesFailOpen() {
        for (int kind = 0; kind < 4; kind++) {
            try (var owner = new BlockFixture()) {
                var now = new AtomicLong(50L);
                var publicNow = new AtomicBoolean(true);
                var audit = new AtomicInteger();
                var receipt = new ArrayList<UUID>();
                var envelope = owner.envelope(owner.event.eventId, now, publicNow, audit, receipt);
                var channel = new TestChannel();
                channel.getMessageLog().addMessage(options(envelope));
                if (kind == 0) now.addAndGet(Duration.ofSeconds(30).toNanos());
                if (kind == 1) owner.engine.advanceGeneration();
                if (kind == 2) publicNow.set(false);
                UUID identity = kind == 3 ? UUID.randomUUID() : owner.event.senderId;
                new SlowmodeTask(channel, 10_000).releaseNext(p -> identity);
                assertEquals(1, channel.deliveries.size(), "kind=" + kind);
                assertEquals(0, audit.get(), "kind=" + kind);
                envelope.acknowledgeSenderLog(identity, "test", UUID.randomUUID());
                assertEquals(List.of(), receipt, "kind=" + kind);
            }
        }
    }

    @Test
    void accidentallyDecoratedRemoteAndUnboundQueueCannotConsumeLocalVerdict() {
        try (var owner = new BlockFixture()) {
            var audit = new AtomicInteger();
            var envelope = owner.envelope(owner.event.eventId, new AtomicLong(50L), new AtomicBoolean(true), audit, new ArrayList<>());
            var channel = new TestChannel();
            channel.getMessageLog().addMessage(new ChannelMessageOptions(null, "forwarded", null, true,
                    null, UUID.randomUUID(), false, null, false, false, false, envelope));
            channel.getMessageLog().addMessage(options(null));
            channel.getMessageLog().addMessage(options(envelope));
            var task = new SlowmodeTask(channel, 10_000);
            task.releaseNext(p -> owner.event.senderId);
            task.releaseNext(p -> owner.event.senderId);
            assertEquals(2, channel.deliveries.size());
            assertEquals(0, audit.get());
            task.releaseNext(p -> owner.event.senderId);
            assertEquals(2, channel.deliveries.size());
            assertEquals(1, audit.get());
        }
    }

    private static final class BlockFixture implements CentralModerationEngine.Actions, AutoCloseable {
        final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        final CentralModerationEngine.PendingMessage event = new CentralModerationEngine.PendingMessage(
                UUID.randomUUID(), ChannelProfile.MINECRAFT_PUBLIC, "fixture", "test", "", List.of(),
                UUID.randomUUID(), "fixture player", "fictitious queued chat", true);
        final CentralModerationEngine engine;

        BlockFixture() {
            var response = new CentralModerationDecision(CentralModerationDecision.MessageAction.BLOCK,
                    "INGESTED", false, "SYNTHETIC", 0.99, "URGENT", "NONE", "NONE", List.of(), List.of(),
                    "p", "m", "", false);
            var params = new CentralModerationEngine.EngineParams(Duration.ZERO, Duration.ofSeconds(2),
                    2, Duration.ofSeconds(1), 64, 450, 8, 25, 32, 1000, 3);
            engine = new CentralModerationEngine(r -> CompletableFuture.completedFuture(response), this, params,
                    new AiModerationMetrics(), Clock.systemUTC(), scheduler, Runnable::run);
            engine.submit(event);
        }

        LocalCentralPublication envelope(UUID eventId, AtomicLong now, AtomicBoolean publicNow,
                                         AtomicInteger audit, List<UUID> nativeReceipts) {
            var source = new LocalCentralPublication.Source(eventId, event.senderId, "test");
            return new LocalCentralPublication(source, LocalCentralPublication.boundedLease(
                    () -> publicNow.get() && engine.isActivePublicationGeneration(event.publicationGeneration()),
                    now::get, Duration.ofSeconds(30)), nativeReceipts::add,
                    event.queuedPublicationVerdict(), audit::incrementAndGet);
        }

        @Override public void publish(CentralModerationEngine.PendingMessage pending) { }
        @Override public void notifyBlocked(UUID sender, String notice) { }
        @Override public void notifyRemoved(UUID sender, String notice) { }
        @Override public void deleteExactMessage(UUID messageId) { throw new AssertionError("no native receipt"); }
        @Override public void alertStaff(String detail) { }
        @Override public void audit(CentralModerationEngine.AuditRecord record) { }
        @Override public void close() { engine.retire(); scheduler.shutdownNow(); }
    }

    private static LocalCentralPublication envelope(UUID sender, AtomicLong now, AtomicBoolean current,
                                                     List<UUID> receipts) {
        return new LocalCentralPublication(new LocalCentralPublication.Source(UUID.randomUUID(), sender, "test"),
                LocalCentralPublication.boundedLease(current::get, now::get, Duration.ofSeconds(30)), receipts::add);
    }

    private static ChannelMessageOptions options(LocalCentralPublication envelope) {
        return new ChannelMessageOptions(null, "fictitious queued chat", "chosen format",
                true, "fictional-discord-id", null, false, null, false, false, true, envelope);
    }

    private static final class TestChannel extends Channel {
        final List<ChannelMessageOptions> deliveries = new ArrayList<>();

        TestChannel() { super(null); }
        @Override public void send(ChannelMessageOptions options) { deliveries.add(options); }
        @Override public boolean canJoinByCommand(RosePlayer player) { return true; }
        @Override public List<UUID> getMembers() { return List.of(); }
        @Override public String getId() { return "test"; }
        @Override public List<String> getServers() { return List.of(); }
    }
}
