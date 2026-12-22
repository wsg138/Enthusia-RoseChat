package dev.rosewood.rosechat.hook.channel.rosechat;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.rosewood.rosechat.api.staff.ChannelClassification;
import dev.rosewood.rosechat.chat.channel.LocalCentralPublication;
import dev.rosewood.rosechat.message.MessageDirection;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class RoseChatChannelOutboundBridgeTest {
    @Test
    void providerOfferRequiresStillPublicClassification() {
        var publicChat = ChannelClassification.PUBLIC;
        assertTrue(RoseChatChannel.canOfferPublicExport(publicChat, publicChat));
        assertFalse(RoseChatChannel.canOfferPublicExport(publicChat, ChannelClassification.PRIVATE));
        assertFalse(RoseChatChannel.canOfferPublicExport(publicChat, ChannelClassification.STAFF));
        assertFalse(RoseChatChannel.canOfferPublicExport(publicChat, null));
        assertFalse(RoseChatChannel.canOfferPublicExport(ChannelClassification.PRIVATE, publicChat));
    }


    @Test
    void revokedCentralEnvelopeCannotFallBackToAnInventedMirrorIdentity() {
        var current = new AtomicBoolean(true);
        UUID sender = UUID.randomUUID();
        var local = new LocalCentralPublication(
                new LocalCentralPublication.Source(UUID.randomUUID(), sender, "global"), current::get, id -> { });
        assertTrue(RoseChatChannel.canOfferCentralEnvelope(null, sender, "global"));
        assertTrue(RoseChatChannel.canOfferCentralEnvelope(local, sender, "global"));
        assertFalse(RoseChatChannel.canOfferCentralEnvelope(local, sender, "other"));
        current.set(false);
        assertFalse(RoseChatChannel.canOfferCentralEnvelope(local, sender, "global"));
    }

    @Test
    void authoritativeSuppressionBlocksOnlyLegacyDiscordSendPath() {
        assertFalse(RoseChatChannel.shouldSendLegacyDiscord(
                true, MessageDirection.PLAYER_TO_SERVER, true));
        assertFalse(RoseChatChannel.shouldSendLegacyDiscord(
                true, MessageDirection.SERVER_TO_SERVER, true));

        assertTrue(RoseChatChannel.shouldSendLegacyDiscord(
                false, MessageDirection.PLAYER_TO_SERVER, false));
        assertTrue(RoseChatChannel.shouldSendLegacyDiscord(
                false, MessageDirection.MINECRAFT_TO_DISCORD, false));
        assertTrue(RoseChatChannel.shouldSendLegacyDiscord(
                false, MessageDirection.SERVER_TO_SERVER, true));

        assertFalse(RoseChatChannel.shouldSendLegacyDiscord(
                false, MessageDirection.SERVER_TO_SERVER, false));
        assertFalse(RoseChatChannel.shouldSendLegacyDiscord(
                false, MessageDirection.DISCORD_TO_MINECRAFT, true));
        assertFalse(RoseChatChannel.shouldSendLegacyDiscord(
                false, MessageDirection.SERVER_TO_SERVER_RAW, true));
        assertFalse(RoseChatChannel.shouldSendLegacyDiscord(false, null, true));
    }

    @Test
    void exportsOnlyCanonicalMinecraftDirections() {
        assertTrue(RoseChatChannel.shouldPublishOutboundBridge(
                MessageDirection.PLAYER_TO_SERVER, false));
        assertTrue(RoseChatChannel.shouldPublishOutboundBridge(
                MessageDirection.SERVER_TO_SERVER, true));

        assertFalse(RoseChatChannel.shouldPublishOutboundBridge(
                MessageDirection.SERVER_TO_SERVER, false));
        assertFalse(RoseChatChannel.shouldPublishOutboundBridge(
                MessageDirection.SERVER_TO_SERVER_RAW, true));
        assertFalse(RoseChatChannel.shouldPublishOutboundBridge(
                MessageDirection.MINECRAFT_TO_DISCORD, true));
        assertFalse(RoseChatChannel.shouldPublishOutboundBridge(
                MessageDirection.DISCORD_TO_MINECRAFT, true));
    }
}
