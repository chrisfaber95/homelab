package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.AfterEffects;
import dev.homelab.inbox.core.Effects.Research;
import dev.homelab.inbox.core.Effects.ResearchRun;
import dev.homelab.inbox.core.Effects.WorkingCopies;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What happens when the round of a task ends ({@code queue.finish_round} and {@code finish_research}, H-026 K2): the
 * result of Claude becomes an answer, a question, a refusal, a capped task, a failure or a PR, with the notification and
 * conversation note that go with it. Everything outside the task store goes through {@link Effects}, so with the shadow
 * effects nothing is pushed, opened, merged or notified. The Dutch status notes and titles are those of the Python inbox:
 * the page shows them.
 */
public class RoundFinisher {

    private static final Logger log = LoggerFactory.getLogger(RoundFinisher.class);
    private static final Pattern SKILL = Pattern.compile(
            "^SKILL-(?:PROPOSAL|VOORSTEL):\\s*([a-z0-9][a-z0-9-]{0,40})\\s*\\n\\s*(?:description|beschrijving):\\s*(.+?)\\n(.+)$",
            Pattern.DOTALL | Pattern.MULTILINE);
    private static final Pattern SKILL_START = Pattern.compile("SKILL-(?:PROPOSAL|VOORSTEL):");
    private static final Set<String> SKILL_KINDS = Set.of("DONE", "ANSWER");
    /** The Dutch markers of before 2026-11-29, still accepted from a session that started with them. */
    static final Map<String, String> LEGACY_KINDS = Map.of("KLAAR", "DONE", "ANTWOORD", "ANSWER", "VRAAG", "QUESTION",
            "GEWEIGERD", "REFUSED");

    private final TaskStore store;
    private final WorkingCopies copies;
    private final Research research;
    private final ResearchFinish researchFinish;
    private final TaskPr taskPr;
    private final AfterEffects after;
    private final Telling telling;
    private final Executor background;

    public RoundFinisher(TaskStore store, WorkingCopies copies, Research research, TaskPr taskPr, AfterEffects after,
                         Telling telling, CoreRuntime runtime) {
        this.store = store;
        this.copies = copies;
        this.research = research;
        this.researchFinish = new ResearchFinish(store, copies, research, telling, runtime.clock());
        this.taskPr = taskPr;
        this.after = after;
        this.telling = telling;
        this.background = runtime.background();
    }

    /** A skill proposal split off the answer: the text without it, and (name, description, instructions) or null. */
    record SkillSplit(String text, List<String> proposal) {}

    static SkillSplit splitSkill(String text) {
        Matcher start = SKILL_START.matcher(text);
        if (!start.find()) {
            return new SkillSplit(text, null);
        }
        int i = start.start();
        Matcher m = SKILL.matcher(text.substring(i).strip());
        return new SkillSplit(text.substring(0, i).strip(),
                m.lookingAt() ? List.of(m.group(1), m.group(2), m.group(3)) : null);
    }

    static String firstLine(String text) {
        String s = text == null ? "" : text.strip();
        if (s.isEmpty()) {
            return "task";
        }
        String line = s.lines().findFirst().orElse("");
        return line.length() > 70 ? line.substring(0, 70) : line;
    }

    static String cut(String s, int n) {
        return s.length() > n ? s.substring(0, n) : s;
    }

    static String orElse(String a, String b) {
        return a == null || a.isEmpty() ? b : a;
    }

    /**
     * @param cache the path of the service's copy of the repo
     * @param text what Claude answered, without its memory blocks
     * @param permissionDenials the number of actions auto mode refused
     * @param capped the limit the round stopped at ("80 turns", "cancelled", ...), or null
     */
    public void finish(long taskId, String cache, String text, int permissionDenials, String capped) {
        Task t = store.get(taskId).orElseThrow();
        SkillSplit split = splitSkill(text);
        String note = permissionDenials > 0 ? permissionDenials + " action(s) refused by auto mode" : null;
        Ending e = Ending.of(t, split.text(), note, capped);
        if (split.proposal() != null && SKILL_KINDS.contains(e.kind()) && capped == null) {
            List<String> p = split.proposal();
            background.execute(() -> after.proposeSkill(t, p.get(0), p.get(1), p.get(2)));
        }
        try {
            settle(e, cache);
        } catch (RuntimeException x) {
            log.warn("task {} finish: {}", taskId, x.toString());
            store.update(taskId, TaskStore.fields("status", "failed", "ended", store.now(),
                    "note", cut("finishing failed: " + x.getMessage(), 500)));
            tell(e, " failed", String.valueOf(x.getMessage()));
        }
    }

    /**
     * How a round ended: what Claude answered ({@code text}) as its marker ({@code kind}) and the {@code body} after it,
     * a note for the page or null, and the limit it stopped at or null.
     */
    private record Ending(Task task, String kind, String body, String text, String note, String capped) {

        static Ending of(Task t, String text, String note, String capped) {
            String stripped = text.strip();
            int colon = stripped.indexOf(':');
            String kind = (colon < 0 ? stripped : stripped.substring(0, colon)).strip().toUpperCase(Locale.ROOT);
            return new Ending(t, LEGACY_KINDS.getOrDefault(kind, kind),
                    colon < 0 ? "" : stripped.substring(colon + 1).strip(), text, note, capped);
        }

        long id() {
            return task.id();
        }

        String noteAfter(String first) {
            return first + (note != null ? "; " + note : "");
        }
    }

    private void settle(Ending e, String cache) {
        if ("cancelled".equals(e.capped())) {
            cancelled(e);
            return;
        }
        ResearchRun run = research.runOf(e.task()).orElse(null);
        if (run != null) {
            if (e.capped() == null) {
                researchFinish.finish(e.task(), run, e.kind(), e.body(), e.text(), e.note());
            } else {
                cappedResearch(e, run);
            }
            return;
        }
        switch (e.capped() == null ? e.kind() : "") {
            case "ANSWER" -> answered(e);
            case "QUESTION" -> asked(e);
            case "REFUSED" -> refused(e);
            default -> worked(e, cache);
        }
    }

    private void cancelled(Ending e) {
        store.update(e.id(), TaskStore.fields("status", "cancelled", "ended", store.now(), "note", e.note()));
        if (!e.task().has("pr_number")) {
            copies.cleanup(e.id());
        }
    }

    /** A question makes no commit, branch or PR; commits that exist stay local and are thrown away. */
    private void answered(Ending e) {
        boolean job = e.task().has("job");
        String url = telling.taskUrl(e.id());
        store.update(e.id(), TaskStore.fields("status", "answered", "answer", e.body(), "ended", store.now(),
                "note", e.note()));
        if (!job) {
            telling.notes().note("claude", "inbox", "answer", e.body(), url, "task:" + e.id());
        }
        copies.cleanup(e.id());
        if (job) { // a job reports only what the user needs; the result is on the page
            research.deliver(e.task(), e.body(), url); // only when the file asks for it
            return;
        }
        telling.notifier().notify("Inbox " + e.id() + ": answer", e.body(), url, false);
    }

    private void asked(Ending e) {
        String url = telling.taskUrl(e.id());
        store.update(e.id(), TaskStore.fields("status", "waiting", "question", e.body(), "note", e.note()));
        telling.notes().note("claude", "inbox", "question", e.body(), url, "task:" + e.id());
        telling.notifier().notify(TaskActions.label(e.task()) + ": question", e.body(), url, false);
    }

    private void refused(Ending e) {
        store.update(e.id(), TaskStore.fields("status", "refused", "summary", e.body(), "ended", store.now(),
                "note", e.note()));
        copies.cleanup(e.id());
        tell(e, ": refused", e.body());
    }

    /** A research run that hit its limit: nothing is pushed, whatever the working copy holds. */
    private void cappedResearch(Ending e, ResearchRun run) {
        copies.cleanup(e.id());
        store.update(e.id(), TaskStore.fields("status", "capped", "ended", store.now(),
                "note", e.noteAfter("stopped at " + e.capped())));
        tell(e, ": stopped at " + e.capped(), run.mode() + " research not finished");
    }

    /** The round was work in the repo: its commits are pushed, and with a finished task they become a PR. */
    private void worked(Ending e, String cache) {
        List<String> commits = taskPr.push(e.id(), cache);
        if (e.capped() != null) {
            cappedWork(e, commits);
        } else if (commits.isEmpty()) {
            noCommits(e);
        } else {
            prReady(e, cache, commits);
        }
    }

    /**
     * The working copy stays: Continue on the page carries on in it, uncommitted work included. {@link CappedSweep} removes
     * it when nobody continued the task for {@code CAPPED_KEEP_DAYS}.
     */
    private void cappedWork(Ending e, List<String> commits) {
        store.update(e.id(), TaskStore.fields("status", "capped", "ended", store.now(), "note", e.noteAfter(
                "stopped at " + e.capped() + (commits.isEmpty() ? "" : "; branch inbox/" + e.id() + " pushed"))));
        tell(e, ": stopped at " + e.capped(),
                commits.isEmpty() ? "no commits" : commits.size() + " commit(s) on inbox/" + e.id());
    }

    private void noCommits(Ending e) {
        if (!e.task().has("pr_number")) {
            copies.cleanup(e.id());
        }
        store.update(e.id(), TaskStore.fields("status", "failed", "ended", store.now(),
                "summary", orElse(e.body(), cut(e.text(), 500)),
                "note", e.noteAfter("Claude gave no DONE/ANSWER/QUESTION and made no commits")));
        tell(e, " failed", orElse(e.body(), e.text()));
    }

    private void prReady(Ending e, String cache, List<String> commits) {
        String summary = orElse(e.body(), cut(e.text(), 500));
        TaskPr.Shown pr = taskPr.ready(e.task(), summary, e.note(), commits);
        if (e.task().has("brief")) { // H-001: the reviewer notifies (or sends it back once) instead
            background.execute(() -> after.reviewPr(e.id(), cache));
            return;
        }
        telling.notifier().notify(TaskActions.label(e.task()) + ": " + pr.name(), summary, pr.url());
    }

    /** A notification about the task ("Inbox 3" + {@code what}) that links to its page. */
    private void tell(Ending e, String what, String body) {
        telling.notifier().notify(TaskActions.label(e.task()) + what, body, telling.taskUrl(e.id()));
    }
}
