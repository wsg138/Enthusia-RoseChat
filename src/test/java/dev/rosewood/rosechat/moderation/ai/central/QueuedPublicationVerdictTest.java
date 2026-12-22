package dev.rosewood.rosechat.moderation.ai.central;

import static dev.rosewood.rosechat.moderation.ai.central.QueuedPublicationVerdict.Drain.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class QueuedPublicationVerdictTest {

    @Test
    void conditionalQueueAuthorityDoesNotReviveAfterAFailOpenDrain() {
        var event = UUID.randomUUID();
        var sender = UUID.randomUUID();
        var verdict = new QueuedPublicationVerdict(event, sender, "test");
        verdict.recordValidLateBlock();
        assertEquals(PUBLISH, verdict.atDrain(event, sender, "test", () -> false));
        assertEquals(PUBLISH, verdict.atDrain(event, sender, "test", () -> true));
    }

    @Test
    void differentEventSenderOrChannelCannotConsumeTheExactToken() {
        var event = UUID.randomUUID();
        var sender = UUID.randomUUID();
        var verdict = new QueuedPublicationVerdict(event, sender, "test");
        verdict.recordValidLateBlock();
        assertEquals(PUBLISH, verdict.atDrain(UUID.randomUUID(), sender, "test", () -> true));
        assertEquals(PUBLISH, verdict.atDrain(event, UUID.randomUUID(), "test", () -> true));
        assertEquals(PUBLISH, verdict.atDrain(event, sender, "unrelated", () -> true));
        assertEquals(WITHHOLD_NEW, verdict.atDrain(event, sender, "test", () -> true));
        assertEquals(WITHHOLD_ALREADY, verdict.atDrain(event, sender, "test", () -> true));
    }

    @Test
    void withheldExactReplayCannotResurrectAfterExpiryAndWrongIdentityDoesNotReuseIt() {
        var event = UUID.randomUUID();
        var sender = UUID.randomUUID();
        var verdict = new QueuedPublicationVerdict(event, sender, "test");
        verdict.recordValidLateBlock();
        assertEquals(WITHHOLD_NEW, verdict.atDrain(event, sender, "test", () -> true));
        assertEquals(PUBLISH, verdict.atDrain(UUID.randomUUID(), sender, "test", () -> false));
        assertEquals(PUBLISH, verdict.atDrain(event, UUID.randomUUID(), "test", () -> false));
        assertEquals(PUBLISH, verdict.atDrain(event, sender, "unrelated", () -> false));
        assertEquals(WITHHOLD_ALREADY, verdict.atDrain(event, sender, "test", () -> {
            throw new AssertionError("terminal identity must not consult stale authority");
        }));
        assertTrue(verdict.wasWithheldAtDrain());
    }

    @Test
    void concurrentFirstDrainCannotBeBothPublishedAndWithheld() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 64; i++) {
                var barrier = new CyclicBarrier(2);
                var event = UUID.randomUUID();
                var sender = UUID.randomUUID();
                var verdict = new QueuedPublicationVerdict(event, sender, "test");
                var blocker = pool.submit(() -> {
                    barrier.await(3, TimeUnit.SECONDS);
                    verdict.recordValidLateBlock();
                    return true;
                });
                var release = pool.submit(() -> {
                    barrier.await(3, TimeUnit.SECONDS);
                    return verdict.atDrain(event, sender, "test", () -> true);
                });
                var first = release.get(3, TimeUnit.SECONDS);
                assertTrue(blocker.get(3, TimeUnit.SECONDS));
                assertEquals(first == WITHHOLD_NEW ? WITHHOLD_ALREADY : PUBLISH,
                        verdict.atDrain(event, sender, "test", () -> true));
                assertEquals(first == WITHHOLD_NEW, verdict.wasWithheldAtDrain());
            }
        }
    }
}
