package dev.homelab.inbox.voice;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.door.ChatActions;
import dev.homelab.inbox.door.KittDoor;
import dev.homelab.inbox.door.KittStreams;
import dev.homelab.inbox.door.Ports.Health;
import dev.homelab.inbox.door.Ports.Search;
import dev.homelab.inbox.door.VoiceDoor;
import dev.homelab.inbox.read.Settings;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wires kitt's voice turns (H-033). {@code VOICE_URL} (config/inbox.conf, default the voice service's loopback address)
 * must be a loopback address; {@code VOICE_TIMEOUT_SECONDS} bounds each call to the service. The three voice settings
 * are read from the store on every turn ({@link VoiceSettings}), not here.
 */
@Configuration
class VoiceConfig {

    @Bean
    VoiceSettings voiceSettings(ConversationStore conversation, Settings conf) {
        return new VoiceSettings(conversation, conf.conf("VOICE_DEFAULT_EN", VoiceSettings.DEFAULT_EN));
    }

    @Bean
    VoiceClient voiceClient(Settings conf, JsonMapper json) {
        return new HttpVoiceClient(conf.conf("VOICE_URL", "http://127.0.0.1:8132"), json,
                Duration.ofSeconds(conf.confInt("VOICE_TIMEOUT_SECONDS", 60)));
    }

    @Bean
    VoiceAnswerer voiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search,
                                dev.homelab.inbox.announce.AnnounceSettings announce,
                                dev.homelab.inbox.conversation.ConversationStore conversation,
                                dev.homelab.inbox.conversation.ConversationSessions sessions,
                                dev.homelab.inbox.conversation.ConversationSummaries summaries) {
        return new ClaudeVoiceAnswerer(claude, health, chat, search, () -> announce.effectiveLanguage(null),
                () -> conversation.switchOn(dev.homelab.inbox.conversation.ConversationStore.KITT_ASSIST_ACTS),
                new ConversationMemory(sessions, summaries::promptBlock));
    }

    /** The real idea run only with {@code core.effects=live}; in shadow (tests, staging) a run fails saying there is none. */
    @Bean
    IdeaModel ideaModel(dev.homelab.inbox.core.CommandRunner commands, Settings conf, JsonMapper json, dev.homelab.inbox.core.RunRecords runs,
                        @org.springframework.beans.factory.annotation.Value("${core.effects:shadow}") String effects) {
        if (!"live".equals(effects)) {
            return (request, partial) -> IdeaModel.Outcome.failed("idea runs are not switched on here (core.effects is shadow)");
        }
        String cmd = conf.env("IDEA_CMD");
        String bin = java.nio.file.Path.of(conf.env("RUNNER_DIR") == null || conf.env("RUNNER_DIR").isBlank()
                ? "/usr/local/lib/homelab/runner" : conf.env("RUNNER_DIR")).resolveSibling("bin").resolve("homelab-kitt-idea").toString();
        return new LiveIdeaModel(commands, json, cmd == null || cmd.isBlank()
                ? java.util.List.of("sudo", "-n", "-u", "claude", bin) : java.util.List.of(cmd.strip().split("\\s+")), runs);
    }

    @Bean
    IdeaRuns ideaRuns(Clock clock, ExecutorService coreExecutor, IdeaModel model, dev.homelab.inbox.limit.ClaudeLimit limit,
                      Settings conf, JsonMapper json, ConversationNotes notes) {
        ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "idea-timers");
            t.setDaemon(true);
            return t;
        });
        IdeaRuns.Timer timer = (delay, task) -> {
            java.util.concurrent.ScheduledFuture<?> f = timers.schedule(task, delay.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            return () -> f.cancel(false);
        };
        return new IdeaRuns(clock, coreExecutor, timer, model, limit, IdeaContext.fromJson(conf::ideaContextJson, json),
                text -> notes.note("box", "kitt", "notification", text, null, null));
    }

    /**
     * Delivers what an idea run ends with (H-038) to the conversation, kitt's voice and so Discord. Without this hook a
     * finished run was kept in memory and never shown (2026-12-15).
     */
    @Bean
    IdeaDelivery ideaDelivery(IdeaRuns runs, ConversationStore conversation, dev.homelab.inbox.announce.Announcer announcer,
                              VoiceAnswerer answerer, dev.homelab.inbox.announce.AnnounceSettings announce) {
        IdeaDelivery delivery = new IdeaDelivery(conversation, announcer, answerer::shorten,
                () -> announce.effectiveLanguage(null));
        runs.onEnd(delivery::deliver);
        return delivery;
    }

    @Bean
    SpokenAudio spokenAudio(Clock clock) {
        return new SpokenAudio(clock);
    }

    @Bean(destroyMethod = "close")
    VoiceTurns voiceTurns(VoiceClient client, VoiceSettings settings, VoiceAnswerer answerer, ChatActions chat,
                          ConversationStore conversation, ConversationNotes notes, ExecutorService coreExecutor,
                          Clock clock, KittStreams streams, SpokenAudio audio,
                          dev.homelab.inbox.announce.AnnounceSettings announceSettings) {
        ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "voice-timers");
            t.setDaemon(true);
            return t;
        });
        VoiceTurns turns = new VoiceTurns(client, settings, answerer, new TurnTalk(chat, conversation, notes),
                new TurnTiming(coreExecutor, timers, clock), streams::progress, audio);
        turns.attachTyped(streams::progressTo, () -> !announceSettings.speaksUp() || announceSettings.quiet());
        return turns;
    }

    @Bean
    VoiceDoor voiceDoor(KittDoor door, VoiceTurns turns, VoiceSettings settings, JsonMapper json,
                        dev.homelab.inbox.proxy.VoiceController catalogue, VoiceAnswerer answerer, Settings conf,
                        ChatActions chat, dev.homelab.inbox.conversation.ConversationSessions sessions, IdeaRuns ideaRuns) {
        dev.homelab.inbox.door.IdeaControl control = ideaRuns.control();
        door.attachIdeaControl(control);
        chat.attachIdeaControl(control);
        if (answerer instanceof ClaudeVoiceAnswerer c) {
            c.attachIdeaRuns(ideaRuns);
        }
        door.attachSessions(sessions);
        chat.attachSessions(sessions);
        if (answerer instanceof ClaudeVoiceAnswerer c) {
            chat.attachAnswerer(c::answerDiscord);  // Discord's questions, same conversation; lookups go through the working session, queued behind a busy run
        }
        // Typed questions go to Claude while "Kitt uses Claude" is on (docs/kitt.md, "Which model answers"); KittDoor checks.
        door.attachTypedSpeech(turns::speakTyped);
        door.answerWith(answerer instanceof ClaudeVoiceAnswerer c ? (q, lookingUp) -> c.answer(q, lookingUp, false)
                : answerer::answer);
        return new VoiceDoor(door, turns, settings, json, catalogue);
    }
}
