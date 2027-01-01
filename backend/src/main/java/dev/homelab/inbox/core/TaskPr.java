package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.PullRequests;
import dev.homelab.inbox.core.Effects.Pushes;
import dev.homelab.inbox.core.Effects.Repos;
import dev.homelab.inbox.core.Effects.Research;
import java.util.List;
import java.util.stream.Collectors;

/** The pull request of a task: its branch {@code inbox/<id>}, and the PR that is opened or updated with it. */
public final class TaskPr {

    /** The PR as a notification names it ("PR #3", "PR #3 updated"), and its address. */
    record Shown(String name, String url) {}

    private final TaskStore store;
    private final Repos repos;
    private final Pushes pushes;
    private final PullRequests pullRequests;
    private final Research research;

    public TaskPr(TaskStore store, Repos repos, Pushes pushes, PullRequests pullRequests, Research research) {
        this.store = store;
        this.repos = repos;
        this.pushes = pushes;
        this.pullRequests = pullRequests;
        this.research = research;
    }

    /** Pushes the task's commits to its branch and returns them. */
    List<String> push(long taskId, String cache) {
        return pushes.push(taskId, cache);
    }

    /** The pushed commits are ready: a new PR, or the one the task already has. */
    Shown ready(Task t, String summary, String note, List<String> commits) {
        String slug = repos.list().get(t.repo());
        if (t.has("pr_number")) {
            store.update(t.id(), TaskStore.fields("status", "pr_open", "summary", summary, "ended", store.now(),
                    "note", note, "review", null));
            return new Shown("PR #" + t.num("pr_number") + " updated", t.str("pr_url"));
        }
        String title = title(t, research);
        PullRequests.Opened pr = pullRequests.open(slug, title.length() > 100 ? title.substring(0, 100) : title,
                "inbox/" + t.id(), "main", body(t, summary, commits));
        store.update(t.id(), TaskStore.fields("status", "pr_open", "summary", summary, "pr_number", pr.number(),
                "pr_url", pr.url(), "ended", store.now(), "last_comment_at", store.now(), "note", note,
                "review", null));
        return new Shown("PR #" + pr.number(), pr.url());
    }

    /** What the PR of a task is called; a job goes by its instruction. */
    static String title(Task t, Research research) {
        if (t.has("job")) {
            String instruction = research.jobInstruction(t.str("job"));
            return "job " + t.str("job") + ": " + RoundFinisher.firstLine(instruction == null ? "" : instruction);
        }
        return "inbox " + t.id() + ": " + RoundFinisher.firstLine(t.str("text"));
    }

    private static String body(Task t, String summary, List<String> commits) {
        return summary + "\n\n**Task** (via the homelab inbox, #" + t.id() + "):\n> "
                + shownText(t).replace("\n", "\n> ") + "\n\nCommits:\n"
                + commits.stream().map(c -> "- " + c).collect(Collectors.joining("\n"))
                + "\n\nYour review comments send the task back to the inbox."
                + "\n\n<!-- homelab-inbox task=" + t.id() + " -->";
    }

    /** The task as shown in its PR: for a brief task without the brief itself (that repo is private). */
    private static String shownText(Task t) {
        String text = t.str("text");
        if (t.has("brief")) {
            int i = text.indexOf("\n\nThis task is part of brief");
            return (i < 0 ? text : text.substring(0, i)) + "\n\n(Part of brief " + t.str("brief") + ".)";
        }
        return text;
    }
}
