package dev.homelab.inbox.core;

import dev.homelab.inbox.frontdoor.ErrorPage;
import dev.homelab.inbox.frontdoor.FrontDoorFilter;
import dev.homelab.inbox.read.Jobs;
import dev.homelab.inbox.read.Settings;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * The task routes of {@code server.py} (H-028 W2a): {@code GET /api/tasks}, {@code GET /api/tasks/{id}},
 * {@code GET /taken}, {@code GET /task/{id}}, {@code POST /tasks} and {@code POST /task/{id}/(accept|answer|cancel|
 * attended|retry)}. Same paths, status codes, bodies and Dutch texts as Python. Every mutating route is behind the
 * front door ({@code frontdoor.FrontDoorFilter}: tailnet owner, Origin and CSRF token) or, while Python still faces the
 * tailnet, behind the same checks of its facade; this class does neither itself. What a route changes goes through
 * {@link TaskPageActions} and the {@link Effects}, so in shadow nothing is started.
 */
@RestController
public class TaskController {

    private static final String JSON_UTF8 = "application/json; charset=utf-8";
    private static final String HTML_UTF8 = "text/html; charset=utf-8";
    private static final Set<String> ACTIONS = Set.of("accept", "answer", "cancel", "attended", "retry");

    private final TaskStore store;
    private final TaskPages pages;
    private final TaskPageActions actions;
    private final Jobs jobs;
    private final Settings conf;
    private final JsonMapper json;

    public TaskController(TaskStore store, TaskPages pages, TaskPageActions actions, Jobs jobs, Settings conf, JsonMapper json) {
        this.store = store;
        this.pages = pages;
        this.actions = actions;
        this.jobs = jobs;
        this.conf = conf;
        this.json = json;
    }

    // ---- answers

    ResponseEntity<String> api(int status, Object body) {
        return ResponseEntity.status(status).header("Content-Type", JSON_UTF8).header("Cache-Control", "no-store")
                .body(json.writeValueAsString(body));
    }

    static ResponseEntity<String> html(int status, String body) {
        return ResponseEntity.status(status).header("Content-Type", HTML_UTF8).header("Cache-Control", "no-store").body(body);
    }

    static ResponseEntity<String> notFoundPage() {
        return html(404, ErrorPage.html("not found", "<p>Not found.</p>"));
    }

    static ResponseEntity<String> redirect(String location) {
        return ResponseEntity.status(303).header("Content-Type", HTML_UTF8).header("Cache-Control", "no-store")
                .header("Location", location).body("");
    }

    /** {@code get(int(id))}: an id too big for a task is just an unknown task. */
    private Optional<Task> task(String id) {
        try {
            return store.get(Long.parseLong(id));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    // ---- reads

    @GetMapping("/api/tasks")
    public ResponseEntity<String> list() {
        return api(200, pages.list(new ArrayList<>(jobs.repoNames())));
    }

    @GetMapping("/api/tasks/{id:\\d+}")
    public ResponseEntity<String> detail(@PathVariable String id) {
        Optional<Task> t = task(id);
        return t.isPresent() ? api(200, pages.detail(t.get().id()).orElseThrow()) : api(404, Map.of("error", "Not found."));
    }

    /** The Tasks page is TypeScript: {@code frontend/dist/index.html}, or 503 while the build is missing. */
    @GetMapping("/taken")
    public ResponseEntity<String> tasksPage() {
        return index();
    }

    /** The task page: only for a task that exists, and only without a query string (Python matches {@code self.path}). */
    @GetMapping("/task/{id:\\d+}")
    public ResponseEntity<String> taskPage(@PathVariable String id, HttpServletRequest request) {
        return request.getQueryString() == null && task(id).isPresent() ? index() : notFoundPage();
    }

    ResponseEntity<String> index() {
        Path index = conf.frontendDist().resolve("index.html");
        try {
            if (Files.isRegularFile(index)) {
                return html(200, Files.readString(index));
            }
        } catch (IOException e) {
            // unreadable counts as missing
        }
        return html(503, ErrorPage.html("error", "<p>The frontend isn't built (frontend/dist is missing).</p>"));
    }

    // ---- writes

    /** A new task from the page form; 303 to its page, or the 400 page for an unknown repo or an empty text. */
    @PostMapping("/tasks")
    public ResponseEntity<String> create(HttpServletRequest request) {
        String repo = param(request, "repo");
        String text = param(request, "text").strip();
        if ((!jobs.repoNames().contains(repo) && !repo.equals(CoreSettings.AUTO)) || text.isEmpty()) {
            return html(400, ErrorPage.html("error", "<p>Choose a repo from the list and describe the task.</p>"));
        }
        return redirect("/task/" + actions.create(repo, text));
    }

    /**
     * accept, answer, cancel, attended and retry: always 303 to the task page when the task exists, also when the action
     * did nothing because it does not apply now. Unknown task or action: the 404 page.
     */
    @PostMapping("/task/{id:\\d+}/{action}")
    public ResponseEntity<String> act(@PathVariable String id, @PathVariable String action, HttpServletRequest request) {
        Optional<Task> found = request.getQueryString() == null && ACTIONS.contains(action) ? task(id) : Optional.empty();
        if (found.isEmpty()) {
            return notFoundPage();
        }
        Task t = found.get();
        switch (action) {
            case "answer" -> actions.answer(t, param(request, "answer"));
            case "cancel" -> actions.cancel(t);
            case "retry" -> actions.retry(t, param(request, "note"));
            case "accept" -> actions.accept(t);
            default -> actions.attended(t, who(request));
        }
        return redirect("/task/" + t.id());
    }

    /** The first value of a form field; a blank or missing one is the empty string ({@code parse_qs}). */
    static String param(HttpServletRequest request, String name) {
        String v = request.getParameter(name);
        return v == null ? "" : v;
    }

    static String who(HttpServletRequest request) {
        Object who = request.getAttribute(FrontDoorFilter.WHO);
        if (who != null) {
            return who.toString();
        }
        String header = request.getHeader("X-Inbox-Who");
        return header == null ? "?" : header;
    }

    /** server.guarded: an unexpected exception on /api/* is a 500 with a JSON error; a store that is down is a 503. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<String> failed(Exception e, HttpServletRequest request) {
        org.apache.commons.logging.LogFactory.getLog(TaskController.class)
                .warn(request.getMethod() + " " + request.getRequestURI() + ": " + e);
        boolean down = e instanceof dev.homelab.inbox.conversation.ConversationDb.Unavailable;
        int status = down ? 503 : 500;
        String error = down ? "the task store is not available; see the inbox journal"
                : "the request failed; see the inbox journal";
        return request.getRequestURI().startsWith("/api/") ? api(status, Map.of("error", error))
                : html(status, ErrorPage.html("error", "<p>" + ErrorPage.escape(error) + "</p>"));
    }
}
