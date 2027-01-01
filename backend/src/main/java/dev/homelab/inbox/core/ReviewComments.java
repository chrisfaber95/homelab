package dev.homelab.inbox.core;

import static dev.homelab.inbox.core.GitHubPoller.text;

import dev.homelab.inbox.core.Effects.GitHubReads;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/** The owner's new comments on a task's PR send the task back to its session. */
final class ReviewComments {

    private static final Logger log = LoggerFactory.getLogger(ReviewComments.class);

    private record Comment(String when, String body, String link) {}

    private final TaskStore store;
    private final GitHubReads reads;
    private final String owner;

    ReviewComments(TaskStore store, GitHubReads reads, String owner) {
        this.store = store;
        this.reads = reads;
        this.owner = owner;
    }

    /** Whether there were new comments; the task is then back in the queue with them. */
    boolean sendBack(Task t, String slug) {
        int number = t.num("pr_number");
        List<Comment> comments = newComments(t, slug, number);
        if (comments.isEmpty()) {
            return false;
        }
        comments.sort(Comparator.comparing(Comment::when).thenComparing(Comment::body).thenComparing(Comment::link));
        StringBuilder b = new StringBuilder("Review comments on the PR:\n\n");
        for (int i = 0; i < comments.size(); i++) {
            b.append(i == 0 ? "" : "\n\n").append("- ").append(comments.get(i).body());
        }
        b.append("\n\nWork them in on the same branch and end with DONE: again (or QUESTION:/REFUSED:). ")
                .append(TaskActions.LEARN_HINT);
        store.update(t.id(), TaskStore.fields("status", "queued", "pending_input", b.toString(),
                "last_comment_at", comments.get(comments.size() - 1).when(), "ended", null,
                "mem_source", "your PR comment on PR #" + number + " (" + TaskActions.label(t).toLowerCase() + ")",
                "mem_link", comments.get(0).link(), "review_ok", null));
        log.info("task {}: {} review comment(s), back in the queue", t.id(), comments.size());
        return true;
    }

    private List<Comment> newComments(Task t, String slug, int number) {
        String since = t.has("last_comment_at") ? t.str("last_comment_at") : t.has("ended") ? t.str("ended") : t.str("created");
        List<Comment> comments = new ArrayList<>();
        for (String path : List.of("/repos/" + slug + "/issues/" + number + "/comments",
                "/repos/" + slug + "/pulls/" + number + "/comments", "/repos/" + slug + "/pulls/" + number + "/reviews")) {
            JsonNode all = reads.get(path + "?per_page=100");
            if (all == null || !all.isArray()) {
                continue;
            }
            for (JsonNode c : all) {
                String when = orEmpty(text(c, "created_at") != null ? text(c, "created_at") : text(c, "submitted_at"))
                        .replace("Z", "+00:00");
                String body = orEmpty(text(c, "body")).strip();
                // Only your comments count; other accounts are ignored.
                if (owner.equals(text(c.path("user"), "login")) && when.compareTo(since) > 0 && !body.isEmpty()
                        && !body.contains("<!-- homelab-inbox")) {
                    String line = text(c, "line") != null ? text(c, "line") : text(c, "original_line");
                    String where = text(c, "path") != null ? " (at " + text(c, "path") + ":" + line + ")" : "";
                    String link = text(c, "html_url") != null ? text(c, "html_url") : t.str("pr_url");
                    comments.add(new Comment(when, body + where, link));
                }
            }
        }
        return comments;
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }
}
