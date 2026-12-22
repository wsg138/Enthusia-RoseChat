package dev.rosewood.rosechat.chat.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.rosewood.rosechat.chat.channel.Channel;
import dev.rosewood.rosechat.chat.channel.ChannelMessageOptions;
import dev.rosewood.rosechat.chat.channel.LocalCentralPublication;
import dev.rosewood.rosechat.message.RosePlayer;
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
