package dev.homelab.inbox.events;

import dev.homelab.inbox.frontdoor.FrontDoorFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The door for the post-deploy voice check's fake event (H-035, {@code bin/homelab-voice-check} call 4) with the front door
 * on. Before the cut-over the check posted to the shadow backend on 8130 with the facade secret; since then the backend is
 * the inbox on 8105, where the front door refuses every loopback call, so {@code POST /internal/events/fake} could no longer
 * be reached at all. This filter lets exactly that route through, and only from loopback (the peer address, never a header)
 * with the facade secret in {@code X-Inbox-Facade} ({@code backend.secret} or the file {@code backend.secret-file}, read on
 * each request, root only). Anything else on that path is refused here; every other path goes on to the front door
 * unchanged. A fake event is a test event: it is never spoken, counted or sent to Discord ({@code Announcer}).
 */
@Component
@ConditionalOnProperty(name = "inbox.front-door.enabled", havingValue = "true")
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class FakeEventDoorFilter extends OncePerRequestFilter {

    static final String PATH = "/internal/events/fake";
    static final String HEADER = "X-Inbox-Facade";

    private final String secret;
    private final String secretFile;

    public FakeEventDoorFilter(@Value("${backend.secret:}") String secret, @Value("${backend.secret-file:}") String secretFile) {
        this.secret = secret.strip();
        this.secretFile = secretFile.strip();
    }

    /** The path as the router sees it: without {@code ;params}, doubled or trailing slashes. */
    static boolean fakePath(String uri) {
        String path = uri.replaceAll(";[^/]*", "").replaceAll("/{2,}", "/").replaceAll("(?<=.)/$", "");
        return path.equals(PATH);
    }

    private static boolean loopback(String ip) {
        String plain = ip.startsWith("::ffff:") ? ip.substring(7) : ip;
        return plain.equals("127.0.0.1") || plain.equals("::1") || plain.equals("0:0:0:0:0:0:0:1");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!fakePath(request.getRequestURI())) {
            chain.doFilter(request, response);
            return;
        }
        if (!"POST".equals(request.getMethod())) {
            refuse(response, 405, "POST only");
            return;
        }
        if (!loopback(request.getRemoteAddr())) {
            refuse(response, 403, "loopback only");
            return;
        }
        String expected = expectedSecret();
        String sent = request.getHeader(HEADER);
        if (expected.isEmpty() || sent == null
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), sent.strip().getBytes(StandardCharsets.UTF_8))) {
            refuse(response, 403, "missing or wrong " + HEADER);
            return;
        }
        request.setAttribute(FrontDoorFilter.DOOR_PASSED, Boolean.TRUE);
        chain.doFilter(request, response);
    }

    private String expectedSecret() {
        if (!secret.isEmpty()) {
            return secret;
        }
        if (secretFile.isEmpty()) {
            return "";
        }
        try {
            return Files.readString(Path.of(secretFile)).strip();
        } catch (IOException e) {
            logger.warn("cannot read the facade secret file; refusing the fake event door");
            return "";
        }
    }

    private static void refuse(HttpServletResponse response, int status, String error) throws IOException {
        byte[] data = ("{\"error\":\"" + error + "\"}").getBytes(StandardCharsets.UTF_8);
        response.setStatus(status);
        response.setHeader("Content-Type", "application/json; charset=utf-8");
        response.setContentLength(data.length);
        response.getOutputStream().write(data);
    }
}
