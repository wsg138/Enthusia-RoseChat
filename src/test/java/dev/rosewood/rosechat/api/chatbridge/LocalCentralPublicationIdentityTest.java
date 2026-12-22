package dev.rosewood.rosechat.api.chatbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.rosewood.rosechat.api.staff.ChannelClassification;
import dev.rosewood.rosechat.chat.channel.ChannelMessageOptions;
import dev.rosewood.rosechat.chat.channel.LocalCentralPublication;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LocalCentralPublicationIdentityTest {

    @Test
    void senderLogAcknowledgementCannotGuessOrAcceptASecondUuid() {
        var receipts = new ArrayList<UUID>();
        UUID player = UUID.randomUUID();
        UUID original = UUID.randomUUID();
        UUID unrelated = UUID.randomUUID();
        var envelope = new LocalCentralPublication(new LocalCentralPublication.Source(
                UUID.randomUUID(), player, "global"), () -> true, receipts::add);

        envelope.acknowledgeSenderLog(UUID.randomUUID(), "global", unrelated);
        envelope.acknowledgeSenderLog(player, "other-channel", unrelated);
        envelope.acknowledgeSenderLog(player, "global", null);
        assertEquals(List.of(), receipts);

        envelope.acknowledgeSenderLog(player, "global", original);
        envelope.acknowledgeSenderLog(player, "global", unrelated);
        assertEquals(List.of(original), receipts);
    }

    @Test
    void remoteDispatchCannotBeReinterpretedAsLocalCentralPublication() {
        UUID remote = UUID.randomUUID();
        var options = new ChannelMessageOptions(null, "fixture", null, false, null, remote,
                false, null, false, false, false);
        var envelope = new LocalCentralPublication(new LocalCentralPublication.Source(
                UUID.randomUUID(), UUID.randomUUID(), "global"), () -> true, ignored -> { });
        assertEquals(remote, options.messageId());
        assertNull(options.centralPublication());
        assertFalse(options.isUnboundLocalPublication());
        assertFalse(new ChannelMessageOptions.Builder().build().isUnboundLocalPublication());
        assertThrows(IllegalStateException.class, () -> options.withLocalCentralPublication(envelope));
        assertNull(new ChannelMessageOptions.Builder().build().centralPublication());
    }

    @Test
    void bothOutboundFormatsKeepNativeDeliveryIdAndReuseTheCentralIdentity() {
        UUID nativeId = UUID.randomUUID();
        UUID sender = UUID.randomUUID();
        var source = new LocalCentralPublication.Source(UUID.randomUUID(), sender, "global");
        assertNotEquals(nativeId, source.eventId());

        var plain = new OutboundChatBridgeCoordinator();
        var plainRecords = new ArrayList<OutboundChatMessage>();
        plain.install(plainRecords::add);
        var plainRuntime = new OutboundChatBridgeRuntime(plain);

        var styled = new OutboundChatRenderBridgeCoordinator();
        var styledRecords = new ArrayList<RenderedOutboundChatMessage>();
        styled.install(styledRecords::add);
        var styledRuntime = new OutboundChatRenderBridgeRuntime(styled);

        for (int i = 0; i < 2; i++) {
            plainRuntime.publish(nativeId, sender, "Fixture", "body", "global",
                    ChannelClassification.PUBLIC, source);
            styledRuntime.publish(nativeId, sender, "Fixture", "body", "global",
                    ChannelClassification.PUBLIC, "body", "body", "{}", "line", "line", "{}", source);
        }

        assertEquals(1, plainRecords.size());
        assertEquals(1, styledRecords.size());
        for (var message : List.of(plainRecords.getFirst(), styledRecords.getFirst().message())) {
            assertEquals(nativeId, message.eventId());
            assertEquals(source.externalMessageId(), message.externalMessageId());
            assertEquals(source.canonicalMessageId(), message.canonicalMessageId());
        }
    }

    @Test
    void privateExportsStayBlockedAndMismatchedScopesDoNotReuseCanonicalIdentity() {
        UUID sender = UUID.randomUUID();
        UUID nativeId = UUID.randomUUID();
        var source = new LocalCentralPublication.Source(UUID.randomUUID(), sender, "wrong-channel");
        var plain = new OutboundChatBridgeCoordinator();
        var exports = new ArrayList<OutboundChatMessage>();
        plain.install(exports::add);
        var runtime = new OutboundChatBridgeRuntime(plain);
        assertEquals(OutboundChatBridgeCoordinator.DispatchResult.NOT_PUBLIC,
                runtime.publish(UUID.randomUUID(), sender, "Fixture", "body", "wrong-channel",
                        ChannelClassification.PRIVATE, source));
        runtime.publish(nativeId, sender, "Fixture", "body", "global", ChannelClassification.PUBLIC, source);
        assertEquals(1, exports.size());
        assertEquals("rosechat-canonical-" + nativeId, exports.getFirst().canonicalMessageId());
    }
}
