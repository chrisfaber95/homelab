package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.DraftClaude;
import dev.homelab.inbox.read.Jobs;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A job draft ({@code jobs.start_draft} and {@code jobs.make_draft}): the row is made at once, Claude writes the job file
 * on a background thread through {@link DraftClaude}, and the row becomes {@code ready} or {@code failed}. In shadow the
 * effect answers with an error, so nothing is started.
 */
public class Drafts {

    private static final Logger log = LoggerFactory.getLogger(Drafts.class);

    static final String SYSTEM = """
            You write a job file for the homelab inbox (F-022). You have no tools; you answer only with the file, in one
            ```job block, without any other text. Format:

            ```job
            ---
            name: short-name-with-dashes
            when: the schedule in plain words, in English
            schedule: "0 7 * * 1-5"   (only the five cron fields: minute hour day month weekday; time zone {tz}; 0 = Sunday)
            kind: box-report | repo-chore | digest | script | repo-watch
            model: local | claude
            repo: only for repo-chore (required) and script (default homelab); one of: {repos}
            skills: [only for model claude, and only from: {skills}]
            script: only for script: path in the repo
            args: [only for script, optional]
            sources: [only for digest and repo-watch (there only github:owner/repo): https URLs (RSS or web page) or github:owner/repo]
            deliver: page | ntfy | conversation   (optional; default page. For ntfy or conversation the instruction must say what "nothing to report" is and then answer with {marker} as the first line)
            minutes: how many minutes of manual work a run saves the user (estimate, whole number)
            ---
            The instruction: what the job does and what the result must look like, short and concrete.
            ```

            Kinds: box-report (report from the state of the box: health checks, deploys, LLM use, changes, backup),
            repo-chore (a chore in a repo that ends in a PR, for example updating dependencies or old branches),
            digest (fetch sources and summarise them), repo-watch (new commits, PRs and releases of GitHub repos since the day of the previous run), script (run a script from a repo and summarise its output).
            Model: local (the local model, free) if the job only summarises or extracts text the job gathers itself
            (box-report, digest, script); claude if tools, code or a repo are needed (repo-chore always claude).
            Leave out fields that don't apply. The instruction for a local job is an order to a small model: short, one
            task, with the form wanted (for example "only what failed, in at most five lines; nothing wrong: say so in one sentence").""";

    private final JobRuns runs;
    private final TaskStore store;
    private final Jobs jobs;
    private final JobSettings settings;
    private final DraftClaude claude;
    private final Executor background;

    public Drafts(JobRuns runs, TaskStore store, Jobs jobs, JobSettings settings, DraftClaude claude, Executor background) {
        this.runs = runs;
        this.store = store;
        this.jobs = jobs;
        this.settings = settings;
        this.claude = claude;
        this.background = background;
    }

    /** The row of a new draft ({@code base} null for a new job, a job name for a change); Claude is started behind it. */
    public long start(String request, String base) {
        long id = runs.insertDrafting(store.now(), request, base);
        background.execute(() -> make(id));
        return id;
    }

    void make(long id) {
        try {
            var d = runs.draft(id).orElseThrow();
            String request = String.valueOf(d.get("request"));
            String base = d.get("base") == null ? null : d.get("base").toString();
            String baseText = null;
            if (base != null && jobs.load().containsKey(base)) {
                baseText = jobs.fileText(base).orElse(null);
            }
            String system = SYSTEM.replace("{tz}", settings.tz().getId()).replace("{marker}", JobText.NOTHING_MARKER)
                    .replace("{repos}", String.join(", ", jobs.repoNames()))
                    .replace("{skills}", jobs.skillNames().isEmpty() ? "(none yet)" : String.join(", ", jobs.skillNames()));
            Effects.DraftAnswer a = claude.draft(id, system, DraftRunnerOutput.prompt(request, base, baseText));
            if (a.text() != null) {
                runs.updateDraft(id, TaskStore.fields("status", "ready", "text", a.text()));
            } else {
                runs.updateDraft(id, TaskStore.fields("status", "failed", "error", cut(a.error(), 500)));
            }
        } catch (RuntimeException e) {
            log.warn("draft {}: {}", id, e.toString());
            try {
                runs.updateDraft(id, TaskStore.fields("status", "failed", "error", cut(String.valueOf(e.getMessage()), 500)));
            } catch (RuntimeException again) {
                log.warn("draft {} could not be marked failed: {}", id, again.toString());
            }
        }
    }

    private static String cut(String s, int n) {
        String v = String.valueOf(s);
        return v.length() > n ? v.substring(0, n) : v;
    }
}
