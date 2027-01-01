package dev.homelab.inbox.results;

import dev.homelab.inbox.announce.AnnounceSettings;
import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.conversation.ConversationDb;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.core.Effects.GitHubReads;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.door.WorkGate;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.read.Settings;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the results of work kitt started (H-041): the poster on the change bus, the hook that stops the announcer from
 * writing a second entry for a posted result, and, with live effects, the CI poll. Nothing here listens on a port.
 */
@Configuration
public class ResultsConfig {

    private static final Logger log = LoggerFactory.getLogger(ResultsConfig.class);
    private ScheduledExecutorService timer;

    @Bean
    ResultFollowups resultFollowups(ConversationDb db, BoxEvents events, ConversationStore conversation, TaskStore tasks,
                                    WorkGate gate, AnnounceSettings announce, Settings conf, Announcer announcer,
                                    ObjectProvider<GitHubReads> github, Clock clock, ChangeBus bus,
                                    @Value("${core.effects:shadow}") String effects,
                                    @Value("${results.watch-seconds:30}") long seconds) {
        ResultFollowups r = new ResultFollowups((ConnectionSource) db::open, events, conversation,
                new ResultFollowups.KittWork(tasks::get, gate::conversationOfTask), () -> announce.effectiveLanguage(null),
                new ResultFollowups.GitHub(conf.reposConf(), effects.equals("live") ? github.getIfAvailable() : null), clock);
        bus.listen(r::onChange);
        announcer.results(r::posted);
        try {
            r.recover();
        } catch (RuntimeException e) {
            log.warn("results: could not pick up events from before the start: {}", e.toString());
        }
        if (effects.equals("live")) {
            timer = Executors.newSingleThreadScheduledExecutor(t -> {
                Thread th = new Thread(t, "results-ci");
                th.setDaemon(true);
                return th;
            });
            timer.scheduleWithFixedDelay(() -> {
                try {
                    r.pass();
                } catch (RuntimeException e) {
                    log.error("results: CI pass failed", e);
                }
            }, 20, seconds, TimeUnit.SECONDS);
        }
        return r;
    }

    @PreDestroy
    void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }
}
