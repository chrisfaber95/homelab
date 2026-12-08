package dev.homelab.inbox.announce;

import dev.homelab.inbox.conversation.ConversationDb;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.door.KittDoor;
import dev.homelab.inbox.door.KittStreams;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.read.Settings;
import dev.homelab.inbox.voice.VoiceSettings;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the announcer (H-035): the store, the settings, the announcer on the change bus, a timer that closes the grouping
 * window, and the hooks into kitt's door (routes) and kitt's streams (the announcement stream). The announcer does nothing
 * until an event is stored, so in shadow nothing is announced.
 */
@Configuration
public class AnnounceConfig {

    private static final Logger log = LoggerFactory.getLogger(AnnounceConfig.class);
    private ScheduledExecutorService timer;

    @Bean
    AnnounceStore announceStore(ConversationDb db) {
        return new AnnounceStore(db::open);
    }

    @Bean
    AnnounceSettings announceSettings(ConversationStore conversation, AnnounceStore store, Clock clock, Settings conf) {
        return new AnnounceSettings(conversation, store, clock, conf.tz());
    }

    @Bean
    Announcer announcer(BoxEvents events, AnnounceStore store, AnnounceSettings settings, VoiceSettings voice,
                        ConversationStore conversation, Clock clock, ChangeBus bus, KittDoor door, KittStreams streams,
                        Settings conf, @Value("${announce.window-seconds:120}") long windowSeconds,
                        @Value("${announce.tick-seconds:5}") long tickSeconds) {
        Announcer a = new Announcer(events, store, settings, voice, conversation, clock,
                conf.conf("KITT_PUBLIC_URL", "https://homelab.tail4eb878.ts.net:8121"), windowSeconds);
        bus.listen(a::onChange);
        streams.attachAnnouncer(a);
        door.attachAnnouncer(a);
        try {
            a.recover();
        } catch (RuntimeException e) {
            log.warn("announcer: could not pick up events from before the start: {}", e.toString());
        }
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "announcer");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(() -> {
            try {
                a.tick();
            } catch (RuntimeException e) {
                log.error("announcer: tick failed: {}", e.toString());
            }
        }, tickSeconds, tickSeconds, TimeUnit.SECONDS);
        return a;
    }

    @PreDestroy
    void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }
}
