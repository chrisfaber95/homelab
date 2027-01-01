package dev.homelab.inbox.announce;

import dev.homelab.inbox.conversation.ConversationDb;
import dev.homelab.inbox.core.Briefs;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.read.Forge;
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
        Announcer a = new Announcer(events, store, new SpeakSettings(settings, voice), conversation, clock,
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

    /** The morning briefing: a daily job of the box's own, checked every {@code announce.tick-seconds} like the announcer. */
    @Bean
    MorningBriefing morningBriefing(Announcer announcer, AnnounceSettings settings, AnnounceStore store, BoxEvents events,
                                    RouteClaude claude, Briefs briefs, Forge forge, Clock clock,
                                    @Value("${announce.tick-seconds:5}") long tickSeconds) {
        MorningBriefing b = new MorningBriefing(announcer, settings, store, new BriefingSources(events, () -> briefs.load().stream()
                .filter(x -> "draft".equals(x.status())).map(x -> x.id() + " " + x.title()).toList(), () -> {
                    var s = forge.status();
                    return s.map(m -> new MorningBriefing.ForgeStatus(true, Boolean.TRUE.equals(m.get("running")),
                            Boolean.TRUE.equals(m.get("paused")), m.get("step") == null ? null : String.valueOf(m.get("step")),
                            m.get("project") == null ? null : String.valueOf(m.get("project"))))
                            .orElse(new MorningBriefing.ForgeStatus(false, false, false, null, null));
                }), claude, clock);
        announcer.briefings(b);
        timer.scheduleWithFixedDelay(() -> {
            try {
                b.tick();
            } catch (RuntimeException e) {
                log.error("briefing: tick failed: {}", e.toString());
            }
        }, tickSeconds, tickSeconds, TimeUnit.SECONDS);
        return b;
    }

    @PreDestroy
    void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }
}
