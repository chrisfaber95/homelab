package dev.homelab.inbox.door;

import dev.homelab.inbox.frontdoor.SecurityHeaders;
import dev.homelab.inbox.door.KittStreams.Handle;
import dev.homelab.inbox.door.KittStreams.Out;
import dev.homelab.inbox.door.KittStreams.Prepared;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

/**
 * The kitt door over HTTP (H-028 W4b): {@code kitt_door} in {@code server.py}, which runs before the owner check on every
 * GET and POST. A request with an {@code X-Homelab-Client} header is the door's whole: {@link KittDoor} refuses it with
 * 403 unless the connection is on loopback, owned by kitt's service account ({@link ProcPeers}, from the kernel's socket
 * table, never from a header) and carries Chris's login from the gate; otherwise it answers the route, or 404. It sits in
 * front of the front door's filter and of the routes of the pages (the paths {@code /api/jobs*} and {@code /api/log*}
 * are also the page's), so it is a filter and not a controller. A request without the header, or with another method,
 * goes on to the normal checks, which refuse the box itself. Only with the front door on, as the chat door.
 */
@Component
@ConditionalOnProperty(name = "inbox.front-door.enabled", havingValue = "true")
@Order(Ordered.HIGHEST_PRECEDENCE + 4)
public class KittDoorFilter extends OncePerRequestFilter {

    private static final int MAX_BODY = 64 * 1024;

    private final KittDoor door;
    private final KittStreams streams;
    private final JsonMapper json;
    private final VoiceDoor voice;

    public KittDoorFilter(KittDoor door, KittStreams streams, JsonMapper json, VoiceDoor voice) {
        this.door = door;
        this.streams = streams;
        this.json = json;
        this.voice = voice;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest in, HttpServletResponse out, FilterChain chain)
            throws ServletException, IOException {
        String method = in.getMethod();
        String client = in.getHeader("X-Homelab-Client");
        if (client == null || client.isEmpty() || !(method.equals("GET") || method.equals("POST"))) {
            chain.doFilter(in, out);
            return;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : Collections.list(in.getHeaderNames())) {
            headers.put(name, in.getHeader(name));
        }
        if (in.getRequestURI().startsWith("/api/voice/") || in.getRequestURI().equals("/api/voice")) {
            voiceCall(in, out, method, headers);
            return;
        }
        // the peer is the connection's own address, never a forwarded header; the body is not parsed before KittDoor
        // has identified the caller
        byte[] body = method.equals("POST") ? in.getInputStream().readNBytes(MAX_BODY) : new byte[0];
        Req req = new Req(method, in.getRequestURI(), DoorHttp.query(in.getQueryString()), headers, body,
                in.getRemoteAddr(), in.getRemotePort(), in.getLocalPort());
        Result result = method.equals("GET") && KittStreams.PATHS.containsKey(req.path()) && door.identify(req) == null
                ? stream(in, out, req) : door.handle(req).orElseGet(() -> Result.error(403, "not a call this door answers"));
        if (result == null) {
            return;  // the stream is open; it writes the rest
        }
        byte[] data = json.writeValueAsBytes(result.body());
        SecurityHeaders.apply(out);
        out.setStatus(result.status());
        out.setHeader("Content-Type", "application/json; charset=utf-8");
        out.setContentLength(data.length);
        out.getOutputStream().write(data);
    }

    /**
     * Kitt's voice routes (H-033). The recording is up to {@link VoiceDoor#MAX_AUDIO} bytes, so it is read only after the
     * peer check has passed, and the answer may be audio, not JSON.
     */
    private void voiceCall(HttpServletRequest in, HttpServletResponse out, String method, Map<String, String> headers)
            throws IOException {
        Req probe = new Req(method, in.getRequestURI(), DoorHttp.query(in.getQueryString()), headers, new byte[0],
                in.getRemoteAddr(), in.getRemotePort(), in.getLocalPort());
        String why = door.identify(probe);
        VoiceDoor.Reply reply;
        if (why != null) {
            byte[] data = json.writeValueAsBytes(Result.error(403, "refused: " + why).body());
            reply = new VoiceDoor.Reply(403, "application/json; charset=utf-8", data);
        } else {
            byte[] body = method.equals("POST") ? in.getInputStream().readNBytes(VoiceDoor.MAX_AUDIO + 1) : new byte[0];
            reply = voice.handle(method, in.getRequestURI(), body, in.getContentType());
        }
        SecurityHeaders.apply(out);
        out.setStatus(reply.status());
        out.setHeader("Content-Type", reply.contentType());
        out.setHeader("Cache-Control", "no-store");
        out.setContentLength(reply.body().length);
        out.getOutputStream().write(reply.body());
    }

    /** Opens a stream for a caller that passed the peer check; null when it is open, else the refusal to answer. */
    private Result stream(HttpServletRequest in, HttpServletResponse out, Req req) throws IOException {
        AtomicReference<Handle> handle = new AtomicReference<>();
        AtomicReference<AsyncContext> async = new AtomicReference<>();
        Out sink = new Out() {
            @Override
            public void write(String frame) throws IOException {
                out.getOutputStream().write(frame.getBytes(StandardCharsets.UTF_8));
                out.getOutputStream().flush();
            }

            @Override
            public void end() {
                try {
                    async.get().complete();
                } catch (IllegalStateException e) {
                    // completed already
                }
            }
        };
        Prepared p = streams.prepare(req.path(), req.query(), sink);
        if (p.refusal() != null) {
            return p.refusal();
        }
        AsyncContext ac = in.startAsync(in, out);
        ac.setTimeout(0);
        async.set(ac);
        handle.set(p.handle());
        AsyncListener closer = new AsyncListener() {
            @Override
            public void onComplete(AsyncEvent e) {
                handle.get().close();
            }

            @Override
            public void onTimeout(AsyncEvent e) {
                handle.get().close();
            }

            @Override
            public void onError(AsyncEvent e) {
                handle.get().close();
            }

            @Override
            public void onStartAsync(AsyncEvent e) {
            }
        };
        ac.addListener(closer);
        SecurityHeaders.apply(out);
        out.setStatus(200);
        out.setHeader("Content-Type", "text/event-stream; charset=utf-8");
        out.setHeader("Cache-Control", "no-store");
        out.setHeader("X-Accel-Buffering", "no");
        out.flushBuffer();
        p.start().run();
        return null;
    }
}
