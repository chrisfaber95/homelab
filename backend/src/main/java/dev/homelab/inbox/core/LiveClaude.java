package dev.homelab.inbox.core;

import dev.homelab.inbox.core.CommandRunner.Command;
import dev.homelab.inbox.core.CommandRunner.Finished;
import dev.homelab.inbox.core.Effects.BriefClaude;
import dev.homelab.inbox.core.Effects.ClaudeAnswer;
import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.read.Settings;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The Claude calls without tools: the router ({@code runner/route.py}), the brief planner ({@code homelab-inbox-task plan})
 * and the brief reviewer ({@code runner/review.py}). Each writes {@code share/r<id>} or {@code share/v<id>} and removes it
 * afterwards, as the Python {@code route_task}, {@code plan_task} and {@code review_pr} do.
 */
final class LiveClaude implements RouteClaude, BriefClaude, Effects.DraftClaude {

    private static final Duration ROUTE_TIMEOUT = Duration.ofSeconds(300);
    private static final Duration PLAN_TIMEOUT = Duration.ofSeconds(900);
    private static final Duration REVIEW_TIMEOUT = Duration.ofSeconds(900);
    private static final Duration DRAFT_TIMEOUT = Duration.ofSeconds(300);

    private RunRecords runs;
    private final CommandRunner commands;
    private final Settings conf;
    private final Runner runner;

    /** What the runner scripts and {@code homelab-inbox-task} need: the commands (see {@link LiveEffects}). */
    interface Runner {
        List<String> taskCmdBase();

        Path runnerDir();

        Effects.Result taskCmd(Duration timeout, Object... args);
    }

    /** Where the lookup runs leave their records (H-040); none: no records. */
    void runs(RunRecords runs) {
        this.runs = runs;
    }

    LiveClaude(CommandRunner commands, Settings conf, Runner runner) {
        this.commands = commands;
        this.conf = conf;
        this.runner = runner;
    }

    private Path share(String id) {
        return conf.runnerHome().resolve("share").resolve(id);
    }

    /** {@code helpers.run_runner}'s result event of a runner script, or null; the last {@code result} line wins. */
    private JsonNode resultEvent(String stdout) {
        JsonNode found = null;
        for (String line : stdout.split("\n")) {
            try {
                JsonNode ev = Gh.JSON.readTree(line);
                if (ev.isObject() && "result".equals(ev.path("event").asString(""))) {
                    found = ev;
                }
            } catch (RuntimeException e) {
                // not JSON: ignored
            }
        }
        return found;
    }

    private Finished runScript(String script, long taskId, Duration timeout) {
        return runScript(script, String.valueOf(taskId), timeout);
    }

    private Finished runScript(String script, String arg, Duration timeout) {
        return commands.run(Command.of("python3", "-I", runner.runnerDir().resolve(script).toString(), arg)
                .withEnv(Map.of("TASK_CMD", String.join(" ", runner.taskCmdBase()))).withTimeout(timeout));
    }

    @Override
    public RouteAnswer route(long taskId, String system, String prompt) {
        return route(taskId, system, prompt, false);
    }

    /** {@code runner/route.py <id> answer}: the router's call with {@code ANSWER_MODEL}. */
    @Override
    public RouteAnswer answer(long id, String system, String prompt) {
        return route(id, system, prompt, true);
    }

    private RouteAnswer route(long taskId, String system, String prompt, boolean answer) {
        Path dir = share("r" + taskId);
        try {
            Share.write(dir, prompt, system);
            Finished o = answer
                    ? commands.run(Command.of("python3", "-I", runner.runnerDir().resolve("route.py").toString(),
                            String.valueOf(taskId), "answer")
                            .withEnv(Map.of("TASK_CMD", String.join(" ", runner.taskCmdBase()))).withTimeout(ROUTE_TIMEOUT))
                    : runScript("route.py", taskId, ROUTE_TIMEOUT);
            if (o.timedOut()) {
                return new RouteAnswer("", true, "the router took longer than " + ROUTE_TIMEOUT.toSeconds() + " s");
            }
            JsonNode ev = resultEvent(o.stdout());
            if (ev == null) {
                String err = o.stderr().strip();
                return new RouteAnswer("", true, err.isEmpty() ? "the route runner gave no result" : err);
            }
            String stderr = ev.path("stderr").asString("");
            return new RouteAnswer(ev.path("text").asString(""), ev.path("is_error").asBoolean(true),
                    stderr.isEmpty() ? o.stderr().strip() : stderr);
        } finally {
            Share.remove(dir);
        }
    }

    /**
     * kitt's lookup run: {@code sudo -n -u claude <bin>/homelab-kitt-assist <id> act|read}, the prompt on stdin, Claude's
     * {@code --output-format json} document on stdout. {@code ASSIST_SECONDS} (default 300) bounds the whole run.
     */
    public RouteAnswer assist(long id, String prompt, boolean mayAct) {
        return assist(id, prompt, mayAct, null, false);
    }

    /** The same in the Claude session {@code session} of a conversation: started (resume false) or resumed. Null: a one-off run. */
    @Override
    public RouteAnswer assist(long id, String prompt, boolean mayAct, String session, boolean resume) {
        return assist(id, prompt, mayAct, session, resume, null);
    }

    /** The same; {@code conversation} (the box conversation's id, null for a one-off run) goes into the run's record. */
    @Override
    public RouteAnswer assist(long id, String prompt, boolean mayAct, String session, boolean resume,
                              String conversation) {
        Duration limit = Duration.ofSeconds(conf.confInt("ASSIST_SECONDS", 300));
        String bin = runner.runnerDir().resolveSibling("bin").resolve("homelab-kitt-assist").toString();
        String cmd = conf.env("ASSIST_CMD");
        List<String> base = cmd == null || cmd.isBlank() ? List.of("sudo", "-n", "-u", "claude", bin)
                : List.of(cmd.strip().split("\\s+"));
        List<String> args = new java.util.ArrayList<>(base);
        args.add(String.valueOf(id));
        args.add(mayAct ? "act" : "read");
        if (session != null) {
            args.add(session);
            args.add(resume ? "resume" : "new");
        }
        RunRecords.Run rec = runs == null ? null
                : runs.start(session, "lookup", mayAct ? "act" : "read", conversation, (int) limit.toSeconds());
        RouteAnswer a = null;
        String outcome = RunRecords.FAILED;
        try {
            Finished o = commands.run(Command.of(args.toArray(String[]::new)).withStdin(prompt).withTimeout(limit));
            if (o.timedOut()) {
                outcome = RunRecords.TIMED_OUT;
                a = new RouteAnswer("", true, "the lookup took longer than " + limit.toSeconds() + " s");
                return a;
            }
            JsonNode doc = claudeDocument(o.stdout());
            if (doc == null) {
                String err = o.stderr().strip();
                a = new RouteAnswer("", true, err.isEmpty() ? "the lookup gave no result (exit " + o.code() + ")"
                        : tail(err, 1000));
                return a;
            }
            a = new RouteAnswer(doc.path("result").asString(""), doc.path("is_error").asBoolean(false) || o.code() != 0,
                    tail(o.stderr().strip(), 1000));
            outcome = a.error() ? RunRecords.FAILED : RunRecords.DONE;
            return a;
        } finally {
            if (rec != null) {
                String text = a == null ? "The run failed." : a.text() == null || a.text().isBlank() ? a.stderr() : a.text();
                runs.finish(rec.id(), outcome, text);
            }
        }
    }

    /** The last line of {@code out} that is a JSON object with {@code result} or {@code is_error} (Claude's json output
     * is one line; a warning line around it does not break this). */
    static JsonNode claudeDocument(String out) {
        JsonNode found = null;
        for (String line : out.split("\n")) {
            String l = line.strip();
            if (!l.startsWith("{")) {
                continue;
            }
            try {
                JsonNode obj = Gh.JSON.readTree(l);
                if (obj.isObject() && (obj.has("result") || obj.has("is_error"))) {
                    found = obj;
                }
            } catch (RuntimeException e) {
                // not JSON: ignored
            }
        }
        return found;
    }

    /** {@code jobs.make_draft}: {@code runner/draft.py d<id>}; the job file out of its result, or the failure text. */
    @Override
    public Effects.DraftAnswer draft(long draftId, String system, String prompt) {
        Path dir = share("d" + draftId);
        try {
            Share.write(dir, prompt, system);
            Finished o = runScript("draft.py", "d" + draftId, DRAFT_TIMEOUT);
            if (o.timedOut()) {
                return new Effects.DraftAnswer(null, "timed out after " + DRAFT_TIMEOUT.toSeconds() + " seconds");
            }
            return new Effects.DraftAnswer(DraftRunnerOutput.jobFile(o.stdout(), o.code(), o.stderr()), null);
        } catch (RuntimeException e) {
            return new Effects.DraftAnswer(null, String.valueOf(e.getMessage()));
        } finally {
            Share.remove(dir);
        }
    }

    /** The planner: {@code claude_result} of {@code homelab-inbox-task plan r<id>}, its own action for its own model. */
    @Override
    public ClaudeAnswer plan(long taskId, String system, String prompt) {
        Path dir = share("r" + taskId);
        try {
            Share.write(dir, prompt, system);
            Effects.Result r = runner.taskCmd(PLAN_TIMEOUT, "plan", "r" + taskId);
            JsonNode result = claudeResult(r.out());
            boolean error = r.code() != 0 || result.path("is_error").asBoolean(false);
            return new ClaudeAnswer(!error, result.path("result").asString(""), r.out());
        } finally {
            Share.remove(dir);
        }
    }

    @Override
    public ClaudeAnswer review(long taskId, String system, String prompt) {
        Path dir = share("v" + taskId);
        try {
            Share.write(dir, prompt, system);
            Finished o = runScript("review.py", taskId, REVIEW_TIMEOUT);
            if (o.timedOut()) {
                return new ClaudeAnswer(false, "", "timed out after " + REVIEW_TIMEOUT.toSeconds() + " s");
            }
            JsonNode ev = resultEvent(o.stdout());
            if (ev == null) {
                return new ClaudeAnswer(false, "", tail(o.stdout() + o.stderr(), 1000));
            }
            return new ClaudeAnswer(ev.path("ok").asBoolean(false), ev.path("text").asString(""),
                    ev.path("detail").asString(""));
        } finally {
            Share.remove(dir);
        }
    }

    private static String tail(String s, int n) {
        String t = s.strip();
        return t.length() > n ? t.substring(t.length() - n) : t;
    }

    /** {@code helpers.claude_result}: the first JSON object after the first {@code {}; a warning line after it is ignored. */
    static JsonNode claudeResult(String out) {
        int start = out.indexOf('{');
        if (start < 0) {
            return tools.jackson.databind.node.MissingNode.getInstance();
        }
        try {
            JsonNode n = Gh.JSON.reader().without(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(out.substring(start));
            return n.isObject() ? n : tools.jackson.databind.node.MissingNode.getInstance();
        } catch (RuntimeException e) {
            return tools.jackson.databind.node.MissingNode.getInstance();
        }
    }
}
