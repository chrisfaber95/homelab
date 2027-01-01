package dev.homelab.inbox.sessions;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.CommandRunner;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.core.RunRecords;
import dev.homelab.inbox.door.ChatActions;
import dev.homelab.inbox.door.KittDoor;
import dev.homelab.inbox.read.Settings;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the sessions reader (H-040) into kitt's door ({@code /api/sessions/stream}, {@code /api/sessions/<id>/transcript})
 * and session control into both doors: {@code POST /api/sessions/<id>/stop|resume} for Chris and the chat actions
 * {@code stop_session} and {@code resume_session} for kitt's lookup run.
 */
@Configuration
class SessionsConfig {

    private static final Logger LOG = LoggerFactory.getLogger(SessionsConfig.class);

    @Bean
    Sessions sessions(Settings conf, Clock clock, RunRecords runs, KittDoor kitt) {
        Sessions sessions = new Sessions(Path.of(conf.conf("KITT_ASSIST_HOME", "/home/claude")),
                Path.of(conf.conf("INBOX_SESSIONS_DIR", "/var/lib/inbox-sessions/sessions")), runs, clock, Sessions.PROC);
        kitt.attachSessions(sessions);
        return sessions;
    }

    @Bean
    SessionControl sessionControl(Settings conf, Clock clock, Sessions sessions, RunRecords runs, CommandRunner commands,
                                  ConversationStore conversation, ConversationNotes notes, KittDoor kitt, ChatActions chat,
                                  ObjectProvider<RouteClaude> claude, ObjectProvider<dev.homelab.inbox.voice.IdeaRuns> ideas,
                                  ExecutorService coreExecutor) {
        String cmd = conf.env("SESSION_CMD");
        String runner = conf.env("RUNNER_DIR") == null || conf.env("RUNNER_DIR").isBlank()
                ? "/usr/local/lib/homelab/runner" : conf.env("RUNNER_DIR");
        List<String> script = cmd == null || cmd.isBlank()
                ? List.of("sudo", "-n", "-u", "claude", Path.of(runner).resolveSibling("bin").resolve("homelab-kitt-session").toString())
                : List.of(cmd.strip().split("\\s+"));
        KittRuns.ContinueRun continuer = (session, prompt, act, conversationId) -> coreExecutor.execute(() -> {
            RouteClaude c = claude.getIfAvailable();
            String said;
            try {
                RouteAnswer a = c == null ? null : c.assist(0, prompt, act, session, true, conversationId);
                said = a == null ? "The continued run could not start: no lookup run is wired."
                        : a.error() || a.text() == null || a.text().isBlank()
                        ? "The continued run did not finish: " + (a.stderr() == null || a.stderr().isBlank() ? "no answer" : a.stderr())
                        : a.text();
            } catch (RuntimeException e) {
                LOG.warn("continuing run {} failed: {}", session, e.toString());
                said = "The continued run failed: " + e.getMessage();
            }
            notes.note("box", "kitt", "notification", said, null, null);
        });
        SessionControl control = new SessionControl(sessions,
                new KittRuns(runs, continuer, () -> {
                    dev.homelab.inbox.voice.IdeaRuns i = ideas.getIfAvailable();
                    return i == null ? Map.of() : i.control().stop();
                }),
                new SessionScript(commands, script),
                new SessionUser(conf.conf("KITT_ASSIST_USER", "claude"), SessionUser::procOwner),
                () -> conversation.switchOn(ConversationStore.KITT_ASSIST_ACTS),
                text -> notes.note("box", "sessions", "notification", text, null, "session-stop"),
                new SessionAudit(conf.runnerHome().resolve("session-control-audit.jsonl"), clock));
        kitt.attachControl(control);
        chat.attachControl(control);
        return control;
    }
}
