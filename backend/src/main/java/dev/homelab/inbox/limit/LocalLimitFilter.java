package dev.homelab.inbox.limit;

import dev.homelab.inbox.frontdoor.SecurityHeaders;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The usage limit for the box's other services (HL-7), such as the LLM router and forge: {@code GET /api/local/limit}
 * gives the state, {@code POST} reports what a Claude run saw ({@code {"source", "answered": true}} or
 * {@code {"source", "stdout", "stderr", "exit"}}) and answers with the state plus {@code limit}: whether that run failed on
 * the limit. Only a loopback connection owned by one of the {@link LocalAccounts} gets in; the front door refuses the box
 * itself, so this sits before it. A report must be JSON, which a web page cannot send across sites by itself.
 */
@Component
@ConditionalOnProperty(name = "inbox.front-door.enabled", havingValue = "true")
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class LocalLimitFilter extends OncePerRequestFilter {

    static final String PATH = "/api/local/limit";
    private static final int MAX_BODY = 256 * 1024;

    private final LocalAccounts accounts;
    private final ClaudeLimit limit;
    private final LimitReports reports;
    private final JsonMapper json;

    public LocalLimitFilter(LocalAccounts accounts, ClaudeLimit limit, LimitReports reports, JsonMapper json) {
        this.accounts = accounts;
        this.limit = limit;
        this.reports = reports;
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest in, HttpServletResponse out, FilterChain chain)
            throws ServletException, IOException {
        if (!in.getRequestURI().equals(PATH)) {
            chain.doFilter(in, out);
            return;
        }
        if (!accounts.owns(in.getRemoteAddr(), in.getRemotePort(), in.getLocalPort())) {
            reply(out, 403, Map.of("error", "only for the box's own services"));
            return;
        }
        switch (in.getMethod()) {
            case "GET" -> reply(out, 200, limit.now().toMap());
            case "POST" -> report(in, out);
            default -> reply(out, 405, Map.of("error", in.getMethod() + " is not supported"));
        }
    }

    private void report(HttpServletRequest in, HttpServletResponse out) throws IOException {
        String type = in.getContentType();
        if (type == null || !type.startsWith("application/json")) {
            reply(out, 415, Map.of("error", "send application/json"));
            return;
        }
        byte[] raw = in.getInputStream().readNBytes(MAX_BODY + 1);
        if (raw.length > MAX_BODY) {
            reply(out, 413, Map.of("error", "the report is too large"));
            return;
        }
        JsonNode body;
        try {
            body = json.readTree(raw);
        } catch (RuntimeException e) {
            reply(out, 400, Map.of("error", "the body is not JSON"));
            return;
        }
        String source = body.path("source").asString("").strip();
        if (source.isEmpty() || source.length() > 40) {
            reply(out, 400, Map.of("error", "source must be 1 to 40 characters"));
            return;
        }
        boolean hit = record(source, body);
        Map<String, Object> answer = new LinkedHashMap<>(limit.now().toMap());
        answer.put("limit", hit);
        reply(out, 200, answer);
    }

    private boolean record(String source, JsonNode body) {
        if (body.path("answered").asBoolean(false)) {
            reports.answered(source);
            return false;
        }
        ClaudeOutput seen = ClaudeOutput.read(body.path("stdout").asString(""), body.path("stderr").asString(""),
                body.path("exit").asInt(1));
        if (seen.answered()) {
            reports.answered(source);
            return false;
        }
        return reports.failed(source, seen.failure());
    }

    private void reply(HttpServletResponse out, int status, Map<String, Object> body) throws IOException {
        byte[] data = json.writeValueAsBytes(body);
        SecurityHeaders.apply(out);
        out.setStatus(status);
        out.setHeader("Content-Type", "application/json; charset=utf-8");
        out.setHeader("Cache-Control", "no-store");
        out.setContentLength(data.length);
        out.getOutputStream().write(data);
    }
}
