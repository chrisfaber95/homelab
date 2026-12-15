package dev.homelab.inbox.sessions;

import dev.homelab.inbox.core.RunRecords;
import dev.homelab.inbox.door.KittDoor;
import dev.homelab.inbox.read.Settings;
import java.nio.file.Path;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the sessions reader (H-040) into kitt's door: {@code /api/sessions/stream}, {@code /api/sessions/<id>/transcript}. */
@Configuration
class SessionsConfig {

    @Bean
    Sessions sessions(Settings conf, Clock clock, RunRecords runs, KittDoor kitt) {
        Sessions sessions = new Sessions(Path.of(conf.conf("KITT_ASSIST_HOME", "/home/claude")),
                Path.of(conf.conf("INBOX_SESSIONS_DIR", "/var/lib/inbox-sessions/sessions")), runs, clock, Sessions.PROC);
        kitt.attachSessions(sessions);
        return sessions;
    }
}
