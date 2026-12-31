package dev.homelab.inbox.limit;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

/** HL-7: the endpoint for the box's own services: who gets in, and what a report does. */
class LocalLimitFilterTest {

    final LimitBox box = new LimitBox(new LimitBox.At("2026-12-09T10:00:00Z"));

    private MockHttpServletResponse post(String body, String type, long uid) throws Exception {
        MockHttpServletRequest in = new MockHttpServletRequest("POST", LocalLimitFilter.PATH);
        in.setContentType(type);
        in.setContent(body.getBytes(StandardCharsets.UTF_8));
        return box.call(in, uid);
    }

    private JsonNode report(String body) throws Exception {
        MockHttpServletResponse out = post(body, "application/json", 7);
        assertThat(out.getStatus()).as(out.getContentAsString()).isEqualTo(200);
        return LimitBox.JSON.readTree(out.getContentAsString());
    }

    @Test
    void aFailedRunOfAnotherServiceIsRecordedAndNamed() throws Exception {
        JsonNode r = report("{\"source\":\"router\",\"stdout\":\"Claude AI usage limit reached|4102444800\",\"stderr\":\"\",\"exit\":1}");
        assertThat(r.path("limit").asBoolean(false)).isTrue();
        JsonNode now = box.endpoint();
        assertThat(now.path("state").asString()).isEqualTo("reached");
        assertThat(now.path("reached").asBoolean(false)).isTrue();
        assertThat(now.path("resets_at").asString()).isEqualTo("2100-01-01T00:00:00Z");
        assertThat(now.path("source").asString()).isEqualTo("router");
    }

    @Test
    void anAnswerLiftsItAndAnotherFailureChangesNothing() throws Exception {
        box.memory.reached("inbox task", null);
        assertThat(report("{\"source\":\"router\",\"stdout\":\"\",\"stderr\":\"boom\",\"exit\":3}").path("limit").asBoolean(true)).isFalse();
        assertThat(box.endpoint().path("state").asString()).isEqualTo("reached");
        report("{\"source\":\"router\",\"answered\":true}");
        assertThat(box.endpoint().path("state").asString()).isEqualTo("not_reached");
    }

    @Test
    void anotherAccountOnTheBoxIsRefusedAndChangesNothing() throws Exception {
        assertThat(post("{\"source\":\"x\",\"answered\":true}", "application/json", 8).getStatus()).isEqualTo(403);
        assertThat(box.call(new MockHttpServletRequest("GET", LocalLimitFilter.PATH), 8).getStatus()).isEqualTo(403);
        assertThat(box.endpoint().path("state").asString()).isEqualTo("unknown");
    }

    @Test
    void badReportsAreRefused() throws Exception {
        assertThat(post("{\"source\":\"x\",\"answered\":true}", "text/plain", 7).getStatus()).isEqualTo(415);
        assertThat(post("nope", "application/json", 7).getStatus()).isEqualTo(400);
        assertThat(post("{\"answered\":true}", "application/json", 7).getStatus()).isEqualTo(400);
        assertThat(post("\"" + "x".repeat(256 * 1024) + "\"", "application/json", 7).getStatus()).isEqualTo(413);
        assertThat(box.call(new MockHttpServletRequest("DELETE", LocalLimitFilter.PATH), 7).getStatus()).isEqualTo(405);
        assertThat(box.endpoint().path("state").asString()).isEqualTo("unknown");
    }
}
