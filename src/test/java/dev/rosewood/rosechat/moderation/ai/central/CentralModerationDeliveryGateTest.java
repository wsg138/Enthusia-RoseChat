package dev.rosewood.rosechat.moderation.ai.central;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import dev.rosewood.rosechat.moderation.ai.AiModerationMetrics;
import dev.rosewood.rosechat.moderation.ai.central.CentralModerationDecision.MessageAction;
import dev.rosewood.rosechat.moderation.ai.central.CentralModerationEngine.Actions;
import dev.rosewood.rosechat.moderation.ai.central.CentralModerationEngine.AuditRecord;
import dev.rosewood.rosechat.moderation.ai.central.CentralModerationEngine.PendingMessage;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Delayed;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Executes the real delivery gate with only in-memory verdicts and publication receipts. */
final class CentralModerationDeliveryGateTest {
    private static final class ManualTask extends FutureTask<Void> implements ScheduledFuture<Void> {
        ManualTask(Runnable run) {
            super(run, null);
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return 0;
        }

        @Override
        public int compareTo(Delayed other) {
            return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
        }
    }

    private static final class ManualTimer extends ScheduledThreadPoolExecutor {
        private final List<ManualTask> tasks = new ArrayList<>();

        ManualTimer() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable run, long delay, TimeUnit unit) {
            ManualTask task = new ManualTask(run);
            tasks.add(task);
            return task;
        }

        void advance() {
            List.copyOf(tasks).forEach(ManualTask::run);
        }
    }

    private static final class Fixture implements Actions, AutoCloseable {
        final UUID publishedId = UUID.randomUUID();
        final UUID earlierId = UUID.randomUUID();
        final String earlierExternal = CentralModerationIds.externalMessageId(UUID.randomUUID());
        final PendingMessage pending = new PendingMessage(
                UUID.randomUUID(), ChannelProfile.MINECRAFT_PUBLIC, "fixture", "chat", "",
                List.of(), UUID.randomUUID(), "fixture", "invented message"
        );
        final List<UUID> deletes = new ArrayList<>();
        final List<String> auditOutcomes = new ArrayList<>();
        final List<String> blockNotices = new ArrayList<>();
        final ManualTimer timer = new ManualTimer();
        final AiModerationMetrics metrics = new AiModerationMetrics();
        final CentralModerationEngine engine;
        final CompletableFuture<CentralModerationDecision> reply;
        int publicationCount;
        int requestCount;

        Fixture() {
            reply = new CompletableFuture<>();
            engine = new CentralModerationEngine(request -> {
                requestCount++;
                return reply;
            }, this, CentralModerationEngine.EngineParams.defaults(), metrics, Clock.systemUTC(),
                    timer, Runnable::run);
        }

        Fixture(int httpStatus, String json) {
            reply = null;
            var http = new CentralModerationClientTest.StubHttpClient();
            http.behavior = request -> CompletableFuture.completedFuture(
                    new CentralModerationClientTest.StubResponse(httpStatus, json)
            );
            var client = new CentralModerationClient(
                    http, new Gson(), URI.create("http://127.0.0.1:8080"),
                    "fixture-client", () -> "fixture-token", Duration.ofSeconds(2)
            );
            engine = new CentralModerationEngine(request -> {
                requestCount++;
                return client.moderate(request);
            }, this, CentralModerationEngine.EngineParams.defaults(), metrics, Clock.systemUTC(),
                    timer, Runnable::run);
        }

        void start() {
            engine.notePublished(earlierExternal, earlierId);
            engine.submit(pending);
        }

        List<RelatedMessageRef> refs() {
            return List.of(new RelatedMessageRef("minecraft", "fixture", "chat", pending.externalMessageId),
                    new RelatedMessageRef("minecraft", "fixture", "chat", earlierExternal));
        }

        CentralModerationDecision decision(MessageAction action, String status, boolean degraded) {
            return new CentralModerationDecision(action, status, degraded, "AMBIGUOUS_REVIEW",
                    null, "URGENT", "NONE", "NONE", List.of(), refs(), "v1", "fake", "", false);
        }

        void assertPublishedWithoutRemoval() {
            timer.advance();
            assertEquals(1, requestCount, "one moderation call, no retry");
            assertEquals(1, publicationCount, "one publication even when completion races timer");
            assertTrue(deletes.isEmpty(), "evidence refs do not authorize removal");
            assertTrue(blockNotices.isEmpty());
        }

        @Override
        public void publish(PendingMessage message) {
            publicationCount++;
            engine.notePublished(message.externalMessageId, publishedId);
        }

        @Override
        public void notifyBlocked(UUID senderId, String notice) {
            blockNotices.add(notice);
        }

        @Override
        public void notifyRemoved(UUID senderId, String notice) {
        }

        @Override
        public void deleteExactMessage(UUID messageId) {
            deletes.add(messageId);
        }

        @Override
        public void alertStaff(String detail) {
        }

        @Override
        public void audit(AuditRecord record) {
            auditOutcomes.add(record.outcome());
        }

        @Override
        public void close() {
            engine.retire();
            timer.shutdownNow();
        }
    }

    @Test
    void timerFirstAllowWithStaffFlagAndExactPublishedIdsNeverRemovesAnything() {
        try (Fixture f = new Fixture()) {
            f.start();
            f.timer.advance();
            assertEquals(1, f.publicationCount, "hold elapsed while authority was still pending");
            f.reply.complete(f.decision(MessageAction.ALLOW, "INGESTED", false));
            f.assertPublishedWithoutRemoval();
            assertTrue(f.auditOutcomes.contains("CENTRAL_ALLOW"));
        }
    }

    @Test
    void immediateAllowStillKeepsCurrentMessageAndOtherEvidence() {
        try (Fixture f = new Fixture()) {
            f.start();
            f.reply.complete(f.decision(MessageAction.ALLOW, "INGESTED", false));
            f.assertPublishedWithoutRemoval();
        }
    }

    @Test
    void degradedBlockCannotRemoveARecentlyPublishedMessageOrPriorEvidence() {
        try (Fixture f = new Fixture()) {
            f.start();
            f.timer.advance();
            f.reply.complete(f.decision(MessageAction.BLOCK, "FAIL_OPEN", true));
            f.assertPublishedWithoutRemoval();
            assertTrue(f.auditOutcomes.contains("CENTRAL_DEGRADED_ALLOW"));
        }
    }

    @Test
    void skippedMissingAndUnknownIngestionNeverEnforce() {
        for (String status : new String[]{"", null, "SKIPPED_EXEMPT", "NOT_A_STATUS"}) {
            try (Fixture f = new Fixture()) {
                f.start();
                f.reply.complete(f.decision(MessageAction.BLOCK, status, false));
                f.assertPublishedWithoutRemoval();
            }
        }
    }

    @Test
    void invalidIngestionBlockDoesNotWithholdChatOrRetry() {
        for (String status : new String[]{"", ",\"ingestion_status\":\"SKIPPED_EXEMPT\"",
                ",\"ingestion_status\":\"UNKNOWN\""}) {
            try (Fixture f = new Fixture(200, "{\"message_action\":\"BLOCK\"" + status + "}")) {
                f.start();
                f.assertPublishedWithoutRemoval();
            }
        }
    }

    @Test
    void malformedActionStatusAndDegradationTypesFailOpenWithoutCoercion() {
        for (String body : new String[]{
                "{\"message_action\":[\"BLOCK\"],\"ingestion_status\":\"INGESTED\"}",
                "{\"message_action\":\"BLOCK\",\"ingestion_status\":[\"INGESTED\"]}",
        }) {
            try (Fixture f = new Fixture(200, body)) {
                f.start();
                f.assertPublishedWithoutRemoval();
                assertTrue(f.auditOutcomes.contains("CENTRAL_MALFORMED_FAIL_OPEN"));
            }
        }
        for (String degraded : new String[]{"null", "\"false\"", "0", "{}"}) {
            try (Fixture f = new Fixture(200, "{\"message_action\":\"BLOCK\","
                    + "\"ingestion_status\":\"INGESTED\",\"degraded\":" + degraded + "}")) {
                f.start();
                f.assertPublishedWithoutRemoval();
                assertTrue(f.auditOutcomes.contains("CENTRAL_MALFORMED_FAIL_OPEN"));
            }
        }
    }

    @Test
    void reviewAnd503NeverHoldForStaffOrRetryAndValidWireBlockRemainsCompatible() {
        try (Fixture f = new Fixture(200, "{\"message_action\":\"REVIEW\",\"ingestion_status\":\"INGESTED\"}")) {
            f.start();
            f.assertPublishedWithoutRemoval();
        }
        try (Fixture f = new Fixture(503, "{\"detail\":\"unavailable\"}")) {
            f.start();
            f.assertPublishedWithoutRemoval();
        }
        for (String marker : new String[]{"", ",\"degraded\":false"}) {
            try (Fixture f = new Fixture(200, "{\"message_action\":\"BLOCK\","
                    + "\"ingestion_status\":\"INGESTED\"" + marker + "}")) {
                f.start();
                f.timer.advance();
                assertEquals(0, f.publicationCount);
                assertEquals(1, f.blockNotices.size());
                assertEquals(1, f.requestCount);
            }
        }
    }

    @Test
    void validEarlyBlockWithholdsOnlyCurrentAndDoesNotRetractPriorCandidate() {
        try (Fixture f = new Fixture()) {
            f.start();
            f.reply.complete(f.decision(MessageAction.BLOCK, "INGESTED", false));
            f.timer.advance();
            assertEquals(0, f.publicationCount);
            assertEquals(1, f.blockNotices.size());
            assertTrue(f.deletes.isEmpty(), "prior candidate must not be retracted inline");
        }
    }

    @Test
    void validLateBlockStillUsesExactPublishedReceiptOnlyOnce() {
        try (Fixture f = new Fixture()) {
            f.start();
            f.timer.advance();
            f.reply.complete(f.decision(MessageAction.BLOCK, "INGESTED", false));
            f.timer.advance();
            assertEquals(1, f.publicationCount);
            assertTrue(f.blockNotices.isEmpty(), "late handling must not claim it withheld chat");
            assertEquals(List.of(f.publishedId), f.deletes,
                    "inline removal is limited to the exact current publication");
            assertFalse(f.auditOutcomes.isEmpty());
        }
    }

    @Test
    void separatelyAuthorizedExactRetractionHelperRemainsCallableAndIdempotent() {
        try (Fixture f = new Fixture()) {
            f.start();
            f.reply.complete(f.decision(MessageAction.BLOCK, "INGESTED", false));
            assertTrue(f.deletes.isEmpty(), "the inline candidate itself has no effect");

            // Synthetic trusted caller: authorization and exact receipt are
            // preconditions of this direct call, not obtained from the verdict.
            List<RelatedMessageRef> authorized = List.of(
                    new RelatedMessageRef("minecraft", "fixture", "chat", f.earlierExternal)
            );
            f.engine.applyRelatedMessages(authorized);
            f.engine.applyRelatedMessages(authorized);
            assertEquals(List.of(f.earlierId), f.deletes);
            assertEquals(0, f.publicationCount);
        }
    }
}
