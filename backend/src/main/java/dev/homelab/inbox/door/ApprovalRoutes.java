package dev.homelab.inbox.door;

import dev.homelab.inbox.core.Task;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.door.Ports.Brief;
import dev.homelab.inbox.door.Ports.Briefs;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/** What waits for Chris in kitt: draft briefs, which he can approve there, and questions of tasks. */
class ApprovalRoutes implements DoorArea {

    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");

    private final KittAccess access;
    private final ChatActions chat;
    private final TaskStore tasks;
    private final Briefs briefs;

    ApprovalRoutes(KittAccess access, ChatActions chat, TaskStore tasks, Briefs briefs) {
        this.access = access;
        this.chat = chat;
        this.tasks = tasks;
        this.briefs = briefs;
    }

    @Override
    public List<Route<Call.Handler>> routes() {
        return List.of(
                Route.get("/api/approvals", c -> list()),
                Route.post("/api/approvals/{item}", c -> decide(c.part(0), c.text("decision")), "[^/]+"));
    }

    /** The bell: draft briefs waiting for Chris, and tasks waiting on his answer. */
    private Result list() {
        Result r = access.need("read");
        if (r != null) {
            return r;
        }
        List<Object> items = new ArrayList<>();
        for (Brief b : briefs.all()) {
            if (b.status().equals("draft")) {
                items.add(Result.of(0, "id", b.id(), "kind", "brief", "title", b.id() + ": " + b.title(), "at",
                        draftSince(b)).body());
            }
        }
        for (Task t : tasks.withStatus("waiting")) {
            String text = t.has("question") && !t.str("question").isEmpty() ? t.str("question") : t.str("text");
            String at = t.has("ended") ? t.str("ended") : t.has("started") ? t.str("started") : t.str("created");
            items.add(Result.of(0, "id", "question:" + t.id(), "kind", "question", "title",
                    Texts.cut(Texts.firstLine(text), 200), "at", at).body());
        }
        return Result.of(200, "items", items);
    }

    /** When the brief became a draft; now when the product repo does not say. */
    private String draftSince(Brief b) {
        Instant since = briefs.draftSince(b.id());
        return since == null ? tasks.now() : since.atOffset(ZoneOffset.UTC).format(ISO_SECONDS);
    }

    /**
     * Approve and build ({@code approve}) or Approve and build without me ({@code approve_unattended}) for a brief. kitt
     * has asked for its own confirm already, so both steps of the approval run here, which keeps the same checks, the
     * "approved from kitt" record and the ntfy notification as Discord's approval.
     */
    private Result decide(String item, String decision) {
        String mode = "approve".equals(decision) ? "build" : "approve_unattended".equals(decision) ? "without-me" : null;
        if (mode == null) {
            return Result.error(400, "kitt approves with approve or approve_unattended; denying is not offered");
        }
        if (!BriefApprovals.BRIEF_ID.matcher(item).matches()) {
            return Result.error(409, "only a brief is approved; answer a question from Claude in the thread");
        }
        Result refused = access.need("approve");
        if (refused != null) {
            return refused;
        }
        Result r = chat.approvalRequest(KittAccess.CLIENT, item, mode);
        return r.status() == 200 ? chat.approvalConfirm(KittAccess.CLIENT, String.valueOf(r.get("confirm"))) : r;
    }
}
