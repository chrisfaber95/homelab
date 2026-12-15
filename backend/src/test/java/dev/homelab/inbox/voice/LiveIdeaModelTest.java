package dev.homelab.inbox.voice;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.CommandRunner.Command;
import dev.homelab.inbox.core.CommandRunner.Finished;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** H-038: the real idea run's command and its reading of Claude's stream-json, with a fake command runner. */
class LiveIdeaModelTest {

    private final List<Command> commands = new ArrayList<>();

    private LiveIdeaModel model(List<String> lines, int code, String stderr) {
        return new LiveIdeaModel(c -> {
            commands.add(c);
            lines.forEach(c.onLine());
            return new Finished(code, String.join("\n", lines), stderr, false);
        }, JsonMapper.builder().build(), List.of("sudo", "-n", "-u", "claude", "/bin/homelab-kitt-idea"));
    }

    private static IdeaModel.Request req() {
        return new IdeaModel.Request(7, "the prompt", IdeaRun.MODEL, IdeaRun.permissions(), Duration.ofMinutes(5));
    }

    private static final String TEXT1 = "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"Direction one.\"}]}}";
    private static final String TEXT2 = "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"tool_use\"},{\"type\":\"text\",\"text\":\"Direction two.\"}]}}";

    @Test
    void runsTheScriptWithIdModelAndPromptOnStdin() throws Exception {
        List<String> seen = new ArrayList<>();
        var out = model(List.of(TEXT1, "{\"type\":\"result\",\"is_error\":false,\"result\":\"Final ideas.\"}"), 0, "")
                .run(req(), seen::add);
        assertThat(out.error()).isFalse();
        assertThat(out.text()).isEqualTo("Final ideas.");
        assertThat(commands.get(0).args()).containsExactly("sudo", "-n", "-u", "claude", "/bin/homelab-kitt-idea", "7", "claude-opus-5-5");
        assertThat(commands.get(0).stdin()).isEqualTo("the prompt");
        assertThat(seen).containsExactly("Direction one.");
    }

    @Test
    void theTextSoFarGrowsWithEveryMessage() throws Exception {
        List<String> seen = new ArrayList<>();
        model(List.of(TEXT1, TEXT2), 0, "").run(req(), seen::add);
        assertThat(seen).containsExactly("Direction one.", "Direction one.\n\nDirection two.");
    }

    @Test
    void aUsageLimitIsToldApartFromOtherFailures() throws Exception {
        var limit = model(List.of("{\"type\":\"result\",\"is_error\":true,\"result\":\"Claude usage limit reached\"}"), 1, "")
                .run(req(), t -> { });
        assertThat(limit.error()).isTrue();
        assertThat(limit.usageLimit()).isTrue();
        var other = model(List.of(), 1, "boom").run(req(), t -> { });
        assertThat(other.error()).isTrue();
        assertThat(other.usageLimit()).isFalse();
        assertThat(other.why()).isEqualTo("boom");
    }

    @Test
    void theRunRecordNamesTheConversationOfTheRun(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var runs = new dev.homelab.inbox.core.RunRecords(dir, java.time.Clock.systemUTC(), s -> false);
        var m = new LiveIdeaModel(c -> new Finished(0, "{\"type\":\"result\",\"is_error\":false,\"result\":\"x\"}", "", false),
                JsonMapper.builder().build(), List.of("/bin/homelab-kitt-idea"), runs);
        m.run(new IdeaModel.Request(1, "p", IdeaRun.MODEL, IdeaRun.permissions(), Duration.ofMinutes(5), "12"), t -> { });
        m.run(new IdeaModel.Request(2, "p", IdeaRun.MODEL, IdeaRun.permissions(), Duration.ofMinutes(5), "13"), t -> { });
        assertThat(runs.list()).extracting(dev.homelab.inbox.core.RunRecords.Run::conversation)
                .containsExactlyInAnyOrder("12", "13");
    }
}
