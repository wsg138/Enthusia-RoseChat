package dev.rosewood.rosechat.moderation.ai.central;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.rosewood.rosechat.moderation.ai.AiModerationMetrics;
import dev.rosewood.rosechat.moderation.ai.central.CentralModerationEngine.Actions;
import dev.rosewood.rosechat.moderation.ai.central.CentralModerationEngine.AuditRecord;
import dev.rosewood.rosechat.moderation.ai.central.CentralModerationEngine.EngineParams;
import dev.rosewood.rosechat.moderation.ai.central.CentralModerationEngine.PendingMessage;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Tests the hold boundary independent of the scheduler's turn. No Paper, network or wall time. */
class CentralModerationDeadlineTest {
    private static final EngineParams PARAMS = new EngineParams(
            Duration.ofMillis(200), Duration.ofSeconds(2), 2, Duration.ofMillis(400),
            64, 450, 8, 25, 32, 20L, 3);

    @Test
    void blockJustBeforeDeadlineSuppressesPublication() {
        try (var f = new Fixture(ChannelProfile.MINECRAFT_PUBLIC)) {
            f.submit();
            f.completeAt(199, block());
            f.flushQueuedTasks();
            assertEquals(List.of("blocked", "CENTRAL_BLOCK_PRE_BROADCAST", "staff"), f.events);
            assertEquals(1, f.metrics.snapshot().withheldBeforeBroadcast());
            assertEquals(0, f.metrics.snapshot().lateRetractionRequests());
        }
    }

    @Test
    void blockAtDeadlinePublishesBeforeExactLateRemovalEvenWhenTimerHasNotRun() {
        try (var f = new Fixture(ChannelProfile.MINECRAFT_PUBLIC)) {
            f.submit();
            f.completeAt(200, block());
            f.flushQueuedTasks();
            assertEquals(List.of("publish", "late-notice", "CENTRAL_BLOCK_LATE", "staff", "delete"), f.events);
            assertEquals(List.of(f.exactId), f.deleted);
        }
    }

    @Test
    void latePrivateBlockPublishesOnceWithoutGuessingRetractionOrHoldingForReview() {
        try (var f = new Fixture(ChannelProfile.MINECRAFT_PRIVATE)) {
            f.submit();
            f.completeAt(250, block());
            f.flushQueuedTasks();
            assertEquals(List.of("publish", "CENTRAL_BLOCK_LATE_UNRETRACTABLE", "staff"), f.events);
            assertEquals(List.of(), f.deleted);
        }
    }

    @Test
    void alreadyPublishedPublicBlockStillRetractsAtMostOnce() {
        try (var f = new Fixture(ChannelProfile.MINECRAFT_PUBLIC)) {
            f.submit();
            f.nanos.set(TimeUnit.MILLISECONDS.toNanos(200));
            f.flushQueuedTasks();
            f.completeAt(250, block());
            assertEquals(List.of("publish", "late-notice", "CENTRAL_BLOCK_LATE", "staff", "delete"), f.events);
            assertEquals(List.of(f.exactId), f.deleted);
        }
    }

    @Test
    void publicLateBlockCanWaitForExactUuidWithoutGuessing() {
        try (var f = new Fixture(ChannelProfile.MINECRAFT_PUBLIC)) {
            f.resolveOnPublish = false;
            f.submit();
            f.completeAt(250, block());
            assertEquals(List.of("publish", "late-notice", "CENTRAL_BLOCK_LATE", "staff"), f.events);
            assertEquals(List.of(), f.deleted);
            assertEquals(0, f.metrics.snapshot().lateRetractionRequests());
            assertEquals(0, f.metrics.snapshot().withheldBeforeBroadcast());
            f.engine.notePublished("different-event", UUID.randomUUID());
            assertEquals(List.of(), f.deleted);
            assertEquals(0, f.metrics.snapshot().lateRetractionRequests());
            f.engine.notePublished(f.pending.externalMessageId, f.exactId);
            f.nanos.set(TimeUnit.MILLISECONDS.toNanos(270));
            f.flushQueuedTasks();
            assertEquals(List.of(f.exactId), f.deleted);
            assertEquals(1, f.metrics.snapshot().lateRetractionRequests());
            assertEquals(0, f.metrics.snapshot().withheldBeforeBroadcast());
        }
    }

    @Test
    void unsupportedPublicProviderDoesNotGuessFromPriorOrRelatedReceipts() {
        try (var f = new Fixture(ChannelProfile.MINECRAFT_PUBLIC, false)) {
            f.engine.notePublished("different-event", UUID.randomUUID());
            f.submit();
            f.completeAt(250, block());
            f.flushQueuedTasks();
            assertEquals(List.of("publish", "CENTRAL_BLOCK_LATE_UNRETRACTABLE", "staff"), f.events);
            assertEquals(List.of(), f.deleted);
        }
    }

    @Test
    void overdueBlockCannotEnforceAcrossReloadDuringPublication() {
        try (var f = new Fixture(ChannelProfile.MINECRAFT_PUBLIC)) {
            f.whilePublishing = () -> {
                f.engine.advanceGeneration();
                // Simulate the timer having started just before cancellation.
                f.scheduler.tasks.getFirst().callback.run();
            };
            f.submit();
            f.completeAt(250, block());
            f.flushQueuedTasks();
            assertEquals(List.of("publish"), f.events);
            assertEquals(List.of(), f.deleted);
        }
    }

    @Test
    void elapsedComparisonSurvivesNanoTimeWraparound() {
        try (var f = new Fixture(ChannelProfile.MINECRAFT_PRIVATE)) {
            f.tickOrigin = Long.MAX_VALUE - TimeUnit.MILLISECONDS.toNanos(100);
            f.nanos.set(f.tickOrigin);
            f.submit();
            f.completeAt(250, block());
            f.flushQueuedTasks();
            assertEquals(List.of("publish", "CENTRAL_BLOCK_LATE_UNRETRACTABLE", "staff"), f.events);
        }
    }

    @Test
    void allowWithUrgentReviewDoesNotHoldPublicChat() {
        try (var f = new Fixture(ChannelProfile.MINECRAFT_PUBLIC)) {
            f.submit();
            f.completeAt(50, decision(CentralModerationDecision.MessageAction.ALLOW));
            assertEquals(List.of("CENTRAL_ALLOW", "publish"), f.events);
            f.flushQueuedTasks();
            assertEquals(List.of("CENTRAL_ALLOW", "publish"), f.events);
        }
    }

    @Test
    void validatedLateBlockIsKnownBeforeInlinePublishCanDrain() {
        try (var f = new Fixture(ChannelProfile.MINECRAFT_PUBLIC)) {
            f.resolveOnPublish = false;
            f.whilePublishing = () -> assertEquals(QueuedPublicationVerdict.Drain.WITHHOLD_NEW, drain(f));
            f.submit();
            f.completeAt(200, block());
            assertEquals(List.of("publish", "late-notice", "CENTRAL_BLOCK_LATE", "staff"), f.events);
            assertEquals(List.of(), f.deleted);
            assertEquals(0, f.metrics.snapshot().lateRetractionRequests());
        }
    }

    @Test
    void verifiedExactQueueBlockSurvivesShortReceiptRetryWithoutExtendingChatHold() {
        try (var f = new Fixture(ChannelProfile.MINECRAFT_PUBLIC)) {
            f.resolveOnPublish = false;
            f.submit();
            f.completeAt(250, block());
            for (int attempt = 0; attempt < 5; attempt++) {
                var copy = List.copyOf(f.scheduler.tasks);
                f.scheduler.tasks.clear();
                copy.forEach(Runnable::run);
            }
            assertEquals(List.of("publish", "late-notice", "CENTRAL_BLOCK_LATE", "staff",
                    "staff", "CENTRAL_LATE_DELETE_UNRESOLVED"), f.events);
            assertEquals(QueuedPublicationVerdict.Drain.WITHHOLD_NEW, drain(f));
            assertEquals(List.of(), f.deleted);
            assertEquals(0, f.metrics.snapshot().lateRetractionRequests());
        }
    }

    @Test
    void drainBeforeLateBlockCanOnlyUseExistingExactRetraction() {
        try (var f = new Fixture(ChannelProfile.MINECRAFT_PUBLIC)) {
            f.resolveOnPublish = false;
            f.whilePublishing = () -> assertEquals(QueuedPublicationVerdict.Drain.PUBLISH, drain(f));
            f.submit();
            f.nanos.set(TimeUnit.MILLISECONDS.toNanos(200));
            f.flushQueuedTasks();
            f.completeAt(250, block());
            assertEquals(QueuedPublicationVerdict.Drain.PUBLISH, drain(f));
            f.engine.notePublished("unrelated-event", UUID.randomUUID());
            assertEquals(List.of(), f.deleted);
            f.engine.notePublished(f.pending.externalMessageId, f.exactId);
            f.flushQueuedTasks();
            assertEquals(List.of(f.exactId), f.deleted);
        }
    }

    @Test
    void malformedTimeoutAndAllowDoNotGiveQueueBlockingAuthority() {
        for (int scenario = 0; scenario < 3; scenario++) {
            try (var f = new Fixture(ChannelProfile.MINECRAFT_PUBLIC)) {
                f.resolveOnPublish = false;
                f.submit();
                f.nanos.set(TimeUnit.MILLISECONDS.toNanos(250));
                if (scenario == 0) f.response.completeExceptionally(new CentralModerationException.MalformedResponse("fixture"));
                else if (scenario == 1) f.response.completeExceptionally(new CentralModerationException.TimedOut("fixture", null));
                else f.response.complete(decision(CentralModerationDecision.MessageAction.ALLOW));
                assertEquals(QueuedPublicationVerdict.Drain.PUBLISH, drain(f));
                assertEquals(List.of(), f.deleted);
            }
        }
    }

    @Test
    void privateUnsupportedOrRetiredSubmissionNeverProvidesQueueAuthority() {
        for (int scenario = 0; scenario < 3; scenario++) {
            try (var f = new Fixture(scenario == 0 ? ChannelProfile.MINECRAFT_PRIVATE : ChannelProfile.MINECRAFT_PUBLIC, scenario == 2)) {
                f.resolveOnPublish = false;
                f.submit();
                if (scenario == 2) f.engine.retire();
                f.completeAt(250, block());
                assertEquals(QueuedPublicationVerdict.Drain.PUBLISH, drain(f));
                assertEquals(List.of(), f.deleted);
            }
        }
    }

    private static QueuedPublicationVerdict.Drain drain(Fixture fixture) {
        var event = fixture.pending;
        return event.queuedPublicationVerdict().atDrain(event.eventId, event.senderId, event.channelId,
                () -> fixture.engine.isActivePublicationGeneration(event.publicationGeneration()));
    }

    private static CentralModerationDecision block() {
        return decision(CentralModerationDecision.MessageAction.BLOCK);
    }

    private static CentralModerationDecision decision(CentralModerationDecision.MessageAction action) {
        return new CentralModerationDecision(action, "INGESTED", false, "SYNTHETIC",
                0.99, "URGENT", "NONE", "NONE", List.of(), List.of(), "p", "m", "", false);
    }

    private static final class Fixture implements Actions, AutoCloseable {
        final AtomicLong nanos = new AtomicLong();
        final ManualScheduler scheduler = new ManualScheduler();
        final List<String> events = new ArrayList<>();
        final AiModerationMetrics metrics = new AiModerationMetrics();
        final List<UUID> deleted = new ArrayList<>();
        final UUID exactId = UUID.randomUUID();
        final CompletableFuture<CentralModerationDecision> response = new CompletableFuture<>();
        final CentralModerationEngine engine;
        final PendingMessage pending;
        boolean resolveOnPublish = true;
        long tickOrigin;
        Runnable whilePublishing = () -> { };

        Fixture(ChannelProfile profile) {
            this(profile, profile == ChannelProfile.MINECRAFT_PUBLIC);
        }

        Fixture(ChannelProfile profile, boolean exactPublicReceiptSupported) {
            var wallClock = Clock.systemUTC();
            engine = new CentralModerationEngine(r -> response, this, PARAMS,
                    metrics, wallClock, scheduler, Runnable::run, nanos::get);
            pending = new PendingMessage(UUID.randomUUID(), profile, "fixture", "test", "",
                    List.of(), UUID.randomUUID(), "Test player", "synthetic", exactPublicReceiptSupported);
        }

        void submit() {
            engine.submit(pending);
            assertEquals(1, scheduler.tasks.size());
            assertEquals(List.of(), events);
        }

        void completeAt(long ms, CentralModerationDecision decision) {
            nanos.set(tickOrigin + TimeUnit.MILLISECONDS.toNanos(ms));
            response.complete(decision);
        }

        void flushQueuedTasks() {
            for (var task : List.copyOf(scheduler.tasks)) {
                task.run();
            }
            scheduler.tasks.clear();
        }

        @Override
        public void publish(PendingMessage message) {
            events.add("publish");
            whilePublishing.run();
            if (resolveOnPublish && message.lateDeletionSupported) {
                engine.notePublished(message.externalMessageId, exactId);
            }
        }

        @Override
        public void notifyBlocked(UUID who, String detail) {
            events.add("blocked");
        }

        @Override
        public void notifyRemoved(UUID who, String detail) {
            assertEquals("AI moderation flagged your public message after the moderation deadline (SYNTHETIC).", detail);
            events.add("late-notice");
        }

        @Override
        public void deleteExactMessage(UUID what) {
            events.add("delete");
            deleted.add(what);
        }

        @Override
        public void alertStaff(String detail) {
            org.junit.jupiter.api.Assertions.assertFalse(detail.startsWith("REMOVED"));
            events.add("staff");
        }

        @Override
        public void audit(AuditRecord record) {
            events.add(record.outcome());
        }

        @Override
        public void close() {
            engine.retire();
            scheduler.shutdownNow();
        }
    }

    private static final class ManualScheduler extends ScheduledThreadPoolExecutor {
        final List<Task> tasks = new ArrayList<>();

        ManualScheduler() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
            var planned = new Task(task, unit.toNanos(delay));
            tasks.add(planned);
            return planned;
        }

        private static final class Task extends FutureTask<Void> implements ScheduledFuture<Void> {
            final long nanos;
            final Runnable callback;

            Task(Runnable task, long nanos) {
                super(task, null);
                this.nanos = nanos;
                this.callback = task;
            }

            @Override
            public long getDelay(TimeUnit unit) {
                return unit.convert(nanos, TimeUnit.NANOSECONDS);
            }

            @Override
            public int compareTo(Delayed other) {
                return Long.compare(nanos, other.getDelay(TimeUnit.NANOSECONDS));
            }
        }
    }
}
