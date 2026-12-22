package dev.rosewood.rosechat.chat.channel;

import dev.rosewood.rosechat.message.RosePlayer;
import dev.rosewood.rosechat.message.RoseMessage;
import java.util.Objects;
import java.util.UUID;

public record ChannelMessageOptions(RosePlayer sender, String message, String format,
                                    boolean sendToDiscord, String discordId, UUID messageId,
                                    boolean isJson, RoseMessage wrapper, boolean bypassSlowmode,
                                    boolean bypassStaffBridge, boolean bypassMessageRules,
                                    LocalCentralPublication centralPublication) {

    /** Compatibility constructor for existing providers; no local central event is asserted. */
    public ChannelMessageOptions(RosePlayer sender, String message, String format,
                                 boolean sendToDiscord, String discordId, UUID messageId,
                                 boolean isJson, RoseMessage wrapper, boolean bypassSlowmode,
                                 boolean bypassStaffBridge, boolean bypassMessageRules) {
        this(sender, message, format, sendToDiscord, discordId, messageId, isJson, wrapper,
                bypassSlowmode, bypassStaffBridge, bypassMessageRules, null);
    }

    /** True only for a fresh local message, not an incoming/previously bound dispatch. */
    public boolean isUnboundLocalPublication() {
        return messageId == null && wrapper == null && sender != null && centralPublication == null;
    }

    /** Local dispatch only. The existing messageId is reserved for server-to-server input. */
    public ChannelMessageOptions withLocalCentralPublication(LocalCentralPublication publication) {
        if (!isUnboundLocalPublication()) {
            throw new IllegalStateException("not an unbound local channel message");
        }
        return new ChannelMessageOptions(sender, message, format, sendToDiscord, discordId, messageId,
                isJson, wrapper, bypassSlowmode, bypassStaffBridge, bypassMessageRules,
                Objects.requireNonNull(publication, "publication"));
    }

    /** The slowmode queue changes only pacing, not the identity of the original dispatch. */
    public ChannelMessageOptions forSlowmodeRelease() {
        return new ChannelMessageOptions(sender, message, format, sendToDiscord, discordId, messageId,
                isJson, wrapper, true, bypassStaffBridge, bypassMessageRules, centralPublication);
    }

    public static class Builder {

        private RosePlayer sender;
        private String message;
        private String format;
        private boolean sendToDiscord;
        private String discordId;
        private UUID messageId;
        private boolean isJson;
        private RoseMessage wrapper;
        private boolean bypassSlowmode;
        private boolean bypassStaffBridge;
        private boolean bypassMessageRules;

        public Builder sender(RosePlayer sender) {
            this.sender = sender;
            return this;
        }

        public Builder message(String message) {
            this.message = message;
            return this;
        }

        public Builder format(String format) {
            this.format = format;
            return this;
        }

        public Builder sendToDiscord(boolean sendToDiscord) {
            this.sendToDiscord = sendToDiscord;
            return this;
        }

        public Builder discordId(String discordId) {
            this.discordId = discordId;
            return this;
        }

        public Builder messageId(UUID messageId) {
            this.messageId = messageId;
            return this;
        }

        public Builder isJson(boolean isJson) {
            this.isJson = isJson;
            return this;
        }

        public Builder wrapper(RoseMessage wrapper) {
            this.wrapper = wrapper;
            return this;
        }

        public Builder bypassSlowmode(boolean bypassSlowmode) {
            this.bypassSlowmode = bypassSlowmode;
            return this;
        }

        public Builder bypassStaffBridge(boolean bypassStaffBridge) {
            this.bypassStaffBridge = bypassStaffBridge;
            return this;
        }

        public Builder bypassMessageRules(boolean bypassMessageRules) {
            this.bypassMessageRules = bypassMessageRules;
            return this;
        }

        public ChannelMessageOptions build() {
            return new ChannelMessageOptions(this.sender, this.message, this.format, this.sendToDiscord, this.discordId,
                    this.messageId, this.isJson, this.wrapper, this.bypassSlowmode, this.bypassStaffBridge,
                    this.bypassMessageRules);
        }

    }

}
