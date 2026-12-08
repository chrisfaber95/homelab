package dev.homelab.inbox.events;

import dev.homelab.inbox.conversation.ConversationDb;
import dev.homelab.inbox.core.Briefs;
import dev.homelab.inbox.core.Effects;
import dev.homelab.inbox.core.JobRuns;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.read.Settings;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires box events (H-035). The store, the fake feed and the bus listener for tasks and job runs are always there (they
 * only act when a signal arrives). The watcher of deploys, health, merged PRs and draft briefs runs only with
 * {@code core.effects=live}: in shadow it would have no GitHub to read.
 */
@Configuration
public class EventsConfig {

    private static final Logger log = LoggerFactory.getLogger(EventsConfig.class);
    private ScheduledExecutorService timer;

    @Bean
    BoxEvents boxEvents(ConversationDb db, Clock clock, ChangeBus bus) {
        return new BoxEvents(db::open, clock, bus);
    }

    @Bean
    FakeEventFeed fakeEventFeed(BoxEvents events) {
        return new FakeEventFeed(events);
    }

    @Bean
    EventDeriver eventDeriver(BoxEvents events, TaskStore tasks, JobRuns runs, Clock clock, ChangeBus bus) {
        EventDeriver d = new EventDeriver(events, id -> tasks.get(id), runs::run, clock);
        bus.listen(d::onChange);
        return d;
    }

    @Bean
    @ConditionalOnProperty(name = "core.effects", havingValue = "live")
    EventWatcher eventWatcher(BoxEvents events, Settings settings, Effects.GitHubReads github, Briefs briefs, Clock clock,
                              @Value("${events.watch-seconds:30}") long seconds) {
        EventWatcher w = new EventWatcher(events, settings.deployState(), settings.monitorDir(), settings.reposConf(), github,
                () -> briefs.load(Duration.ofSeconds(25)), clock);
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "box-events");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(() -> {
            try {
                w.pass();
            } catch (RuntimeException e) {
                log.error("events: pass failed: {}", e.toString());
            }
        }, 10, seconds, TimeUnit.SECONDS);
        return w;
    }

    @PreDestroy
    void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }
}
