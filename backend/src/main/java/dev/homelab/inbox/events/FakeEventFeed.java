package dev.homelab.inbox.events;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Injects any event kind for tests and for the check after a deploy (H-035). A fake event goes through the same
 * {@link BoxEvents#emit} as a real one, so it reaches the change bus the same way, but it is marked {@code test: true}
 * and its id starts with {@code test:}. Consumers must not count it towards a cap or send it to Discord.
 */
public class FakeEventFeed {

    private final BoxEvents events;

    public FakeEventFeed(BoxEvents events) {
        this.events = events;
    }

    /**
     * @param id a fixed id (to test de-duplication: the second call with the same id emits nothing), or null for a new one
     * @param payload the payload, or null for the sample payload of the kind
     * @return the event when it was emitted, null when the id was used before
     */
    public BoxEvent inject(EventKind kind, String id, Map<String, Object> payload) {
        String eventId = id == null || id.isBlank() ? "test:" + UUID.randomUUID() : id.startsWith("test:") ? id : "test:" + id;
        BoxEvent e = events.event(eventId, kind, true, payload == null ? sample(kind) : payload);
        return events.emit(e) ? e : null;
    }

    /** The shape of a real payload of this kind, with made-up values. */
    public static Map<String, Object> sample(EventKind kind) {
        Map<String, Object> p = new LinkedHashMap<>();
        switch (kind) {
            case PR_MERGED -> {
                p.put("repo", "chrisfaber95/example");
                p.put("number", 1);
                p.put("title", "Example change");
                p.put("url", "https://github.com/chrisfaber95/example/pull/1");
                p.put("author", "example");
            }
            case TASK_DONE, TASK_FAILED -> {
                p.put("task", 0);
                p.put("repo", "example");
                p.put("build", false);
                p.put("status", kind == EventKind.TASK_DONE ? "pr_open" : "failed");
                p.put("title", "Example task");
            }
            case DEPLOY_OK, DEPLOY_FAILED -> {
                p.put("repo", "example");
                p.put("slug", "chrisfaber95/example");
                p.put("sha", "0000000000000000000000000000000000000000");
                p.put("message", kind == EventKind.DEPLOY_OK ? "gedeployd" : "build mislukt: example");
            }
            case HEALTH_RED -> p.put("checks", Map.of("example", "example check failed"));
            case HEALTH_GREEN -> { }
            case BRIEF_WAITING -> {
                p.put("brief", "H-000");
                p.put("title", "Example brief");
            }
            case PR_OPENED, CI_GREEN, CI_RED -> {
                p.put("repo", "chrisfaber95/example");
                p.put("number", 1);
                p.put("title", "Example change");
                p.put("url", "https://github.com/chrisfaber95/example/pull/1");
                p.put("task", 0);
                if (kind != EventKind.PR_OPENED) {
                    p.put("sha", "0000000000000000000000000000000000000000");
                }
            }
            case JOB_FAILED -> {
                p.put("run", 0);
                p.put("job", "example");
                p.put("note", "example failure");
            }
        }
        return p;
    }
}
