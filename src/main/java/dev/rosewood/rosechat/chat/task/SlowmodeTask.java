package dev.rosewood.rosechat.chat.task;

import dev.rosewood.rosechat.RoseChat;
import dev.rosewood.rosechat.chat.channel.Channel;
import dev.rosewood.rosechat.chat.channel.ChannelMessageOptions;
import java.util.UUID;
import java.util.function.Function;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

public class SlowmodeTask extends BukkitRunnable {

    private final Channel channel;
    private final BukkitTask task;

    public SlowmodeTask(Channel channel, int time) {
        // Allow channels to have an infinite slow mode where messages can't be sent.
        // This allows messages to still be logged for use later.
        if (time > 9999) {
            this.channel = channel;
            this.task = null;
            return;
        }

        this.channel = channel;
        this.task = this.runTaskTimerAsynchronously(RoseChat.getInstance(), 0L, time * 20L);
    }

    @Override
    public void run() {
        releaseNext(options -> options.sender() == null ? null : options.sender().getUUID());
    }

    void releaseNext(Function<ChannelMessageOptions, UUID> senderId) {
        ChannelMessageOptions options = this.channel.getMessageLog().getAndRemoveNextMessage();
        if (options == null)
            return;

        var publication = options.centralPublication();
        if (publication != null && options.messageId() == null && options.wrapper() == null
                && publication.withholdAtSlowmodeDrain(senderId.apply(options), this.channel.getId())) {
            return;
        }
        this.channel.send(options.forSlowmodeRelease());
    }

    public void stop() {
        if (this.task != null)
            this.task.cancel();
    }

}
