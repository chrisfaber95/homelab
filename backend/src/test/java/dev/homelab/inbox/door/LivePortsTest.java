package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.InboxBackendApplication;
import dev.homelab.inbox.door.Ports.Briefs;
import dev.homelab.inbox.door.Ports.JobsPort;
import dev.homelab.inbox.door.Ports.RunInfo;
import dev.homelab.inbox.door.Ports.Search;
import dev.homelab.inbox.proxy.Upstream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The real ports of the doors: kitt's questions reach the private search, and live wiring replaces the shadow ports. */
class LivePortsTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    final List<ObjectNode> sent = new ArrayList<>();
    Upstream.Reply reply;
    LivePorts ports;

    @BeforeEach
    void setUp() {
        ports = new LivePorts(null, null, null, null, null, body -> {
            sent.add(body);
            return reply;
        }, JSON);
    }

    @Test
    void aFoundAnswerComesBackWithItsCitations() {
        reply = new Upstream.Reply(200, JSON.readTree("""
                {"question": "q", "found": true, "answer": "Port 8105 [1].",
                 "citations": [{"n": 1, "path": "docs/inbox.md", "location": "Ports", "link": "https://x/y"}]}"""));
        Result r = ports.ask("  which port?  ");
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).get("question").asString()).isEqualTo("which port?");
        assertThat(sent.get(0).has("hard")).isFalse(); // kitt's questions stay on the local tier
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.get("found")).isEqualTo(true);
        assertThat(r.get("answer")).isEqualTo("Port 8105 [1].");
        assertThat((List<?>) r.get("citations")).hasSize(1);
        assertThat(((Map<?, ?>) ((List<?>) r.get("citations")).get(0)).get("path")).isEqualTo("docs/inbox.md");
    }

    @Test
    void theQuickSearchAsksTheRankedResultsAndPassesThemOn() {
        List<String> queries = new ArrayList<>();
        LivePorts withFind = new LivePorts(null, null, null, null, null, body -> reply, q -> {
            queries.add(q);
            return new Upstream.Reply(200, JSON.readTree("{\"results\": [{\"path\": \"docs/kitt.md\", \"snippet\": \"s\"}]}"));
        }, JSON);
        Result r = withFind.find("  which model?  ");
        assertThat(queries).containsExactly("which model?");
        assertThat(r.status()).isEqualTo(200);
        assertThat((List<?>) r.get("results")).hasSize(1);
        assertThat(ports.find("x").status()).isEqualTo(501);  // no quick search wired: the answerer falls back to ask
    }

    @Test
    void nothingFoundIsAnAnswerNotAnError() {
        reply = new Upstream.Reply(200, JSON.readTree("{\"found\": false, \"answer\": \"Nothing.\", \"citations\": []}"));
        Result r = ports.ask("anything");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.get("found")).isEqualTo(false);
    }

    @Test
    void theServiceErrorIsPassedOnAsTheMessage() {
        reply = new Upstream.Reply(502, Upstream.error("The search service is unreachable: refused"));
        Result r = ports.ask("anything");
        assertThat(r.status()).isEqualTo(502);
        assertThat(r.error()).isEqualTo("The search service is unreachable: refused");

        reply = new Upstream.Reply(400, JSON.readTree("{\"error\": \"The question is empty.\"}"));
        assertThat(ports.ask("x").error()).isEqualTo("The question is empty.");

        reply = new Upstream.Reply(503, null);
        assertThat(ports.ask("x").error()).isEqualTo("the search service answered HTTP 503");
    }

    @Test
    void anEmptyQuestionIsNotSentAndALongOneIsCut() {
        assertThat(ports.ask("   ").status()).isEqualTo(400);
        assertThat(sent).isEmpty();
        reply = new Upstream.Reply(200, JSON.readTree("{\"found\": false}"));
        ports.ask("a".repeat(5000));
        assertThat(sent.get(0).get("question").asString()).hasSize(LivePorts.QUESTION_MAX);
    }

    @Test
    void aJobRunRowBecomesARunInfo() {
        Map<String, Object> row = new HashMap<>();
        row.put("id", 7);
        row.put("job", "digest");
        row.put("status", "done");
        row.put("created", "2026-12-08T09:00:00");
        row.put("task_id", 42L);
        RunInfo run = LivePorts.run(row);
        assertThat(run.id()).isEqualTo(7);
        assertThat(run.job()).isEqualTo("digest");
        assertThat(run.taskId()).isEqualTo(42L);
        assertThat(run.started()).isNull();
        row.put("task_id", null);
        assertThat(LivePorts.run(row).taskId()).isNull();
    }

    @Test
    void theLiveApplicationWiresTheRealPortsIntoTheDoor() throws Exception {
        DoorFixture f = new DoorFixture();
        f.reset(ChatActionsTest.CLIENTS);
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(InboxBackendApplication.class)
                .web(WebApplicationType.NONE).properties("backend.secret=x").run("--core.effects=live")) {
            assertThat(ctx.getBean(Briefs.class)).isInstanceOf(LivePorts.class);
            assertThat(ctx.getBean(JobsPort.class)).isInstanceOf(LivePorts.class);
            assertThat(ctx.getBean(Search.class)).isInstanceOf(LivePorts.class);
            assertThat(ctx.getBeanNamesForType(ShadowPorts.class)).isEmpty();
        }
    }
}
