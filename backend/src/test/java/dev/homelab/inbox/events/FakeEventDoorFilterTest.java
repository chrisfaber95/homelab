package dev.homelab.inbox.events;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.frontdoor.FrontDoorFilter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** The voice check's fake event door: loopback, POST and the facade secret, for that one path only. */
class FakeEventDoorFilterTest {

    private record Out(int status, boolean passed, boolean doorPassed) {}

    private static Out run(FakeEventDoorFilter f, String method, String uri, String ip, String secret) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.setRemoteAddr(ip);
        if (secret != null) {
            req.addHeader("X-Inbox-Facade", secret);
        }
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        f.doFilter(req, res, chain);
        return new Out(res.getStatus(), chain.getRequest() != null, req.getAttribute(FrontDoorFilter.DOOR_PASSED) != null);
    }

    private final FakeEventDoorFilter door = new FakeEventDoorFilter("s3cret", "");

    @Test
    void letsTheVoiceCheckThroughFromLoopbackWithTheSecret() throws Exception {
        assertThat(run(door, "POST", "/internal/events/fake", "127.0.0.1", "s3cret")).isEqualTo(new Out(200, true, true));
        assertThat(run(door, "POST", "/internal/events/fake", "::ffff:127.0.0.1", "s3cret\n")).isEqualTo(new Out(200, true, true));
        assertThat(run(door, "POST", "/internal//events/fake/", "::1", "s3cret")).isEqualTo(new Out(200, true, true));
    }

    @Test
    void refusesAMissingOrWrongSecret() throws Exception {
        assertThat(run(door, "POST", "/internal/events/fake", "127.0.0.1", null)).isEqualTo(new Out(403, false, false));
        assertThat(run(door, "POST", "/internal/events/fake", "127.0.0.1", "wrong")).isEqualTo(new Out(403, false, false));
        assertThat(run(door, "POST", "/internal/events/fake", "127.0.0.1", "")).isEqualTo(new Out(403, false, false));
    }

    @Test
    void refusesAnyAddressButLoopbackEvenWithTheSecret() throws Exception {
        assertThat(run(door, "POST", "/internal/events/fake", "100.85.70.34", "s3cret")).isEqualTo(new Out(403, false, false));
        assertThat(run(door, "POST", "/internal/events/fake", "192.168.1.10", "s3cret")).isEqualTo(new Out(403, false, false));
    }

    @Test
    void refusesOtherMethodsOnThePath() throws Exception {
        assertThat(run(door, "GET", "/internal/events/fake", "127.0.0.1", "s3cret")).isEqualTo(new Out(405, false, false));
    }

    @Test
    void leavesEveryOtherPathToTheFrontDoor() throws Exception {
        // passed on untouched: no door attribute, so the front door still applies its own checks
        assertThat(run(door, "GET", "/internal/events", "127.0.0.1", "s3cret")).isEqualTo(new Out(200, true, false));
        assertThat(run(door, "POST", "/internal/conversation/append", "127.0.0.1", "s3cret")).isEqualTo(new Out(200, true, false));
        assertThat(run(door, "POST", "/internal/events/fake2", "127.0.0.1", "s3cret")).isEqualTo(new Out(200, true, false));
    }

    @Test
    void failsClosedWithoutASecret() throws Exception {
        FakeEventDoorFilter none = new FakeEventDoorFilter("", "");
        assertThat(run(none, "POST", "/internal/events/fake", "127.0.0.1", "")).isEqualTo(new Out(403, false, false));
        FakeEventDoorFilter missingFile = new FakeEventDoorFilter("", "/nonexistent/secret");
        assertThat(run(missingFile, "POST", "/internal/events/fake", "127.0.0.1", "x")).isEqualTo(new Out(403, false, false));
    }

    @Test
    void readsTheSecretFileOnEachRequest() throws Exception {
        Path file = Files.createTempFile("facade", ".secret");
        Files.writeString(file, "first\n");
        FakeEventDoorFilter fromFile = new FakeEventDoorFilter("", file.toString());
        assertThat(run(fromFile, "POST", "/internal/events/fake", "127.0.0.1", "first").passed()).isTrue();
        Files.writeString(file, "second\n");
        assertThat(run(fromFile, "POST", "/internal/events/fake", "127.0.0.1", "first").status()).isEqualTo(403);
        assertThat(run(fromFile, "POST", "/internal/events/fake", "127.0.0.1", "second").passed()).isTrue();
    }
}
