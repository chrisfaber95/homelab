package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.homelab.inbox.core.CommandRunner.Finished;
import dev.homelab.inbox.limit.LimitBox;
import dev.homelab.inbox.limit.LimitWatch;
import dev.homelab.inbox.read.Settings;
import dev.homelab.inbox.voice.IdeaModel;
import dev.homelab.inbox.voice.LiveIdeaModel;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * HL-7: a usage limit that one part of the box runs into is visible to all others. The commands are fake, the way from the
 * run to the endpoint is the real one. Kitt's working session has the same check in {@code WorkingSessionsTest}.
 */
class LimitReachesTheEndpointTest {

    private static final String REFUSED =
            "{\"type\":\"result\",\"is_error\":true,\"result\":\"You've hit your 5-hour limit · resets 1:10pm (UTC)\"}";

    @TempDir
    Path tmp;
    final LimitBox box = new LimitBox(new LimitBox.At("2026-12-09T10:00:00Z"));
    final LiveEffectsTest.FakeRunner claude = new LiveEffectsTest.FakeRunner();
    final CommandRunner commands = new LimitWatch(claude, box.memory);

    @BeforeEach
    void nothingIsKnownYet() throws Exception {
        assertThat(box.endpoint().path("state").asString()).isEqualTo("unknown");
    }

    private void seenFrom(String source) throws Exception {
        JsonNode now = box.endpoint();
        assertThat(now.path("state").asString()).isEqualTo("reached");
        assertThat(now.path("resets_at").asString()).isEqualTo("2026-12-09T13:10:00Z");
        assertThat(now.path("source").asString()).isEqualTo(source);
    }

    @Test
    void aLimitHitInAnInboxTask() throws Exception {
        ConnectionSource db = CoreFixture.db();
        CoreFixture.clear(db);
        CoreFixture.insert(db, 11, "homelab", "running");
        LiveEffects effects = new LiveEffects(commands, new Settings(tmp.resolve("config"), Map.of("RUNNER_DIR", "/r",
                "TASK_CMD", "fake", "INBOX_RUNNER_HOME", tmp.toString())),
                new TaskStore(db, new CoreFixture.MutableClock("2026-12-09T10:00:00Z")), (a, c, k, t, l, r) -> { },
                new LiveEffectsTest.FakeLate(), new Cancellations(), new CoreSettings(false, 4, 3, 80, 30, 7, 2),
                new LiveEffectsTest.FakeStore(), Map::of);
        String event = "{\"event\":\"result\",\"raw\":" + REFUSED + "}";
        claude.lines.add(event);
        claude.answer = c -> new Finished(1, event, "", false);
        assertThatThrownBy(() -> effects.stream(11, "new")).hasMessageContaining("5-hour limit");
        seenFrom("inbox task");
    }

    @Test
    void aLimitHitInAnIdeaRun() throws Exception {
        claude.lines.add(REFUSED);
        claude.answer = c -> new Finished(1, REFUSED, "", false);
        IdeaModel model = new LiveIdeaModel(commands, LimitBox.JSON, List.of("sudo", "-n", "-u", "claude", "/bin/homelab-kitt-idea"));
        IdeaModel.Outcome o = model.run(new IdeaModel.Request(7, "p", "opus", dev.homelab.inbox.voice.IdeaRun.permissions(), Duration.ofMinutes(5)), t -> { });
        assertThat(o.usageLimit()).isTrue();
        seenFrom("idea run");
    }
}
