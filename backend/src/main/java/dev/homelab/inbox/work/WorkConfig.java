package dev.homelab.inbox.work;

import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.RunRecords;
import dev.homelab.inbox.door.KittDoor;
import dev.homelab.inbox.limit.LimitReports;
import dev.homelab.inbox.read.Settings;
import dev.homelab.inbox.voice.ClaudeVoiceAnswerer;
import dev.homelab.inbox.voice.VoiceAnswerer;
import dev.homelab.inbox.voice.VoiceTurns;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the working sessions (H-041) into kitt's door and the answerer. Only with {@code core.effects=live}: in shadow
 * (tests, staging) the lookup stays a one-off run through the fake effects, and nothing is started.
 */
@Configuration
@ConditionalOnProperty(name = "core.effects", havingValue = "live")
class WorkConfig {

    @Bean
    WorkLauncher workLauncher(Settings conf) {
        String cmd = conf.env("WORK_CMD");
        String runner = conf.env("RUNNER_DIR") == null || conf.env("RUNNER_DIR").isBlank()
                ? "/usr/local/lib/homelab/runner" : conf.env("RUNNER_DIR");
        return new ProcessLauncher(cmd == null || cmd.isBlank()
                ? List.of("sudo", "-n", "-u", "claude", Path.of(runner).resolveSibling("bin").resolve("homelab-kitt-work").toString())
                : List.of(cmd.strip().split("\\s+")));
    }

    @Bean(destroyMethod = "close")
    WorkingSessions workingSessions(WorkLauncher launcher, ConversationSessions sessions, RunRecords runs,
                                    ConversationNotes notes, VoiceAnswerer answerer, KittDoor door,
                                    VoiceTurns turns, ConversationStore conversation, LimitReports limits) {
        WorkingSessions work = new WorkingSessions(launcher, sessions, runs, notes,
                task -> Thread.ofPlatform().daemon().name("work-end").start(task), limits);
        if (answerer instanceof ClaudeVoiceAnswerer c) {
            c.attachWork(work);
            c.runWorkSwitch(() -> conversation.switchOn(ConversationStore.KITT_RUN_WORK));
        }
        door.attachWork(work);
        work.runWorkSwitch(() -> conversation.switchOn(ConversationStore.KITT_RUN_WORK));
        work.onAnswer(turns::speakTyped);
        return work;
    }

    /** Once a minute: a session whose conversation has been quiet for the idle period (45 minutes) is ended. */
    @Bean(destroyMethod = "close")
    WorkSweeper workSweeper(WorkingSessions work) {
        return new WorkSweeper(work);
    }

    /** The timer behind {@link WorkingSessions#sweep()}; a class of its own so no second executor bean is in the context. */
    static final class WorkSweeper {
        private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "work-sweep");
            t.setDaemon(true);
            return t;
        });

        WorkSweeper(WorkingSessions work) {
            timer.scheduleWithFixedDelay(() -> {
                try {
                    work.sweep();
                } catch (RuntimeException e) {
                    org.slf4j.LoggerFactory.getLogger(WorkConfig.class).error("kitt work: the sweep failed", e);
                }
            }, 60, 60, TimeUnit.SECONDS);
        }

        void close() {
            timer.shutdownNow();
        }
    }
}
