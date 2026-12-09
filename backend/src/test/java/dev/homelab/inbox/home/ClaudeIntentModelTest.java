package dev.homelab.inbox.home;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Claude reading a message for a home command ("Kitt uses Claude" on): the quick model, and only a JSON object back. */
class ClaudeIntentModelTest {

    final List<String> how = new ArrayList<>();
    RouteAnswer reply = new RouteAnswer("{\"result\":\"none\"}", false, "");

    final RouteClaude claude = new RouteClaude() {
        @Override
        public RouteAnswer route(long id, String system, String prompt) {
            how.add("route");
            return reply;
        }

        @Override
        public RouteAnswer answer(long id, String system, String prompt) {
            how.add("answer " + id + " " + system.endsWith(ClaudeIntentModel.JSON_ONLY) + " " + prompt);
            return reply;
        }
    };

    @Test
    void usesTheAnswerModelWithItsOwnIdsAndTheSamePrompt() throws IOException {
        String out = new ClaudeIntentModel(claude).completeJson("SYSTEM", "Items:\nMessage: lights red");
        assertThat(out).isEqualTo("{\"result\":\"none\"}");
        assertThat(how).containsExactly("answer 800000 true Items:\nMessage: lights red");
    }

    @Test
    void aCodeFenceAroundTheJsonDoesNotMatter() throws IOException {
        reply = new RouteAnswer("```json\n{\"result\":\"command\",\"item\":\"light.desk\"}\n```", false, "");
        assertThat(new ClaudeIntentModel(claude).completeJson("S", "U"))
                .isEqualTo("{\"result\":\"command\",\"item\":\"light.desk\"}");
    }

    @Test
    void noAnswerIsTheModelBeingDown() {
        reply = new RouteAnswer("", true, "overloaded");
        assertThatThrownBy(() -> new ClaudeIntentModel(claude).completeJson("S", "U")).isInstanceOf(IOException.class)
                .hasMessageContaining("overloaded");
    }
}
