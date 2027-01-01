package dev.homelab.inbox.voice;

import dev.homelab.inbox.limit.ClaudeLimit;
import dev.homelab.inbox.limit.LimitState;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Starts, stops and time-limits idea runs in the background (H-038). The prompt, permissions, model and budget come from
 * {@link IdeaRun}; the Claude call is an {@link IdeaModel}.
 * <ul>
 *   <li>One run at a time: a request while one is {@link State#RUNNING} is answered, not started.</li>
 *   <li>A run ends in exactly one of {@link State#STOPPED} (no result, ever), {@link State#DONE}, {@link State#CUT_SHORT}
 *       (the time limit was reached: the result is what the run had) or {@link State#FAILED} (with why).</li>
 *   <li>No daily cap. Only Chris's Claude usage limit stops a start, and a run that meets it fails saying so.</li>
 *   <li>The run is in the background, so the caller is free at once; nothing here blocks a chat message.</li>
 * </ul>
 * Delivering the result (conversation, voice, Discord) is not done here: a later task listens with {@link #onEnd}
 * and reads {@link Status#state()} and {@link Status#result()}.
 */
public class IdeaRuns {

    public enum State {
        RUNNING, STOPPED, DONE, CUT_SHORT, FAILED;

        public boolean ended() {
            return this != RUNNING;
        }
    }

    /**
     * One run as it stands. {@code result} is the text of a {@link State#DONE} or {@link State#CUT_SHORT} run; it is null
     * for every other state, a stopped run included. {@code why} is the reason of a {@link State#FAILED} run.
     */
    public record Status(long id, State state, String question, String project, Duration budget, Instant startedAt,
                         Instant endedAt, String result, String why) {

        /** The mark a delivery puts on the result of a run that was cut short; null for every other state. */
        public String marker() {
            return state == State.CUT_SHORT
                    ? "Cut short: the time limit of " + minutes(budget) + " was reached, so this is what the run had."
                    : null;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id", id);
            m.put("state", state.name().toLowerCase(java.util.Locale.ROOT));
            m.put("question", question);
            m.put("project", project);
            m.put("budget_seconds", budget.toSeconds());
            m.put("started_at", startedAt.toString());
            m.put("ended_at", endedAt == null ? null : endedAt.toString());
            m.put("result", result);
            m.put("cut_short", state == State.CUT_SHORT);
            m.put("why", why);
            return m;
        }
    }

    /** {@code started}: false when none was started, then {@code say} is the reason kitt gives; {@code status} is the running or last run. */
    public record Started(boolean started, String say, Status status) { }

    /** Fires {@code task} after {@code delay} and returns what cancels it. The real one is a scheduler; a test's follows a fake clock. */
    public interface Timer {
        Runnable after(Duration delay, Runnable task);
    }

    private static final Logger LOG = LoggerFactory.getLogger(IdeaRuns.class);

    private final Clock clock;
    private final Executor executor;
    private final Timer timer;
    private final IdeaModel model;
    private final ClaudeLimit limit;
    private final IdeaContext context;
    private final Consumer<String> kittSays;
    private final List<Consumer<Status>> listeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> changeListeners = new CopyOnWriteArrayList<>();
    private long counter;
    private Run current;
    private Status last;

    /** What the worker of one run keeps; touched under the lock of {@link IdeaRuns}. */
    private static final class Run {
        final long id;
        final String question;
        final String project;
        final Duration budget;
        final Instant startedAt;
        String conversation;
        State state = State.RUNNING;
        Thread worker;
        Runnable cancelTimer = () -> { };
        volatile String partial = "";

        Run(long id, String question, String project, Duration budget, Instant startedAt) {
            this.id = id;
            this.question = question;
            this.project = project;
            this.budget = budget;
            this.startedAt = startedAt;
        }
    }

    /** {@code kittSays}: what kitt shows in the chat on its own (a failure says why). */
    public IdeaRuns(Clock clock, Executor executor, Timer timer, IdeaModel model, ClaudeLimit limit, IdeaContext context,
                    Consumer<String> kittSays) {
        this.clock = clock;
        this.executor = executor;
        this.timer = timer;
        this.model = model;
        this.limit = limit;
        this.context = context;
        this.kittSays = kittSays;
    }

    /** Called once for every run that ends, with its final status (any thread). The delivery of a later task hangs here. */
    public void onEnd(Consumer<Status> listener) {
        listeners.add(listener);
    }

    /** What runs are told about the projects; kitt's project guess reads the descriptions too. */
    public IdeaContext context() {
        return context;
    }

    /** The running run, else null. */
    public synchronized Status running() {
        return current == null ? null : status(current, null, null, null);
    }

    /** The running run, else the last one that ended, else null. */
    public synchronized Status current() {
        return current != null ? status(current, null, null, null) : last;
    }

    public Started start(String question, String project) {
        return start(question, project, null);
    }

    /** {@code conversation}: the id of the box conversation the run belongs to; it goes into the run's record. */
    public Started start(String question, String project, String conversation) {
        Started busy = busy();
        if (busy != null) {
            return busy;
        }
        String stopper = usageLimitSay();
        if (stopper != null) {
            return new Started(false, stopper, current());
        }
        Run run;
        synchronized (this) {
            busy = busy();
            if (busy != null) {
                return busy;
            }
            Duration budget = IdeaRun.budget(question);
            run = new Run(++counter, question, project, budget, clock.instant());
            run.conversation = conversation;
            current = run;
            Run started = run;
            run.cancelTimer = timer.after(budget, () -> finish(started, State.CUT_SHORT, null, null));
        }
        Run started = run;
        changed();
        executor.execute(() -> work(started));
        return new Started(true, "Going into idea mode. It will take about " + minutes(run.budget)
                + "; you can keep talking to me meanwhile, and stop it whenever you like.", running());
    }

    /** Stops the running run: the status it ended with, or null when none runs. A stopped run delivers no result. */
    public Status stop() {
        Run r;
        synchronized (this) {
            r = current;
        }
        return r == null ? null : finish(r, State.STOPPED, null, null);
    }

    /** What the doors see of the runs: the state, and a stop that says what happened (kitt's endpoint, Discord's {@code !stop}). */
    public dev.homelab.inbox.door.IdeaControl control() {
        IdeaRuns runs = this;
        return new dev.homelab.inbox.door.IdeaControl() {
            @Override
            public Map<String, Object> state() {
                Status s = runs.current();
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("running", s != null && s.state() == State.RUNNING);
                m.put("idea", s == null ? null : s.toMap());
                return m;
            }

            @Override
            public Map<String, Object> stop() {
                Status s = runs.stop();
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("stopped", s != null);
                m.put("say", s != null ? "The idea run is stopped. No result will come from it." : "No idea run is running.");
                m.put("idea", s == null ? null : s.toMap());
                return m;
            }

            @Override
            public void onChange(Runnable listener) {
                runs.changeListeners.add(listener);
            }
        };
    }

    private synchronized Started busy() {
        if (current == null) {
            return null;
        }
        long left = Math.max(0, current.budget.minus(Duration.between(current.startedAt, clock.instant())).toSeconds());
        return new Started(false, "An idea run is already working, with about " + minutes(Duration.ofSeconds(left))
                + " left at most. Wait for it, or stop it first.", running());
    }

    /** What kitt says when Chris's Claude usage limit is reached, or null when a run may start (also when the limit cannot be read). */
    private String usageLimitSay() {
        LimitState s;
        try {
            s = limit == null ? LimitState.UNKNOWN : limit.check();
        } catch (RuntimeException e) {
            LOG.warn("idea run: the usage limit could not be read: {}", e.toString());
            return null;
        }
        if (!s.reached()) {
            return null;
        }
        return "Your Claude usage limit is reached, so I am not starting an idea run"
                + (s.resetsAt() == null ? "." : "; it resets at " + s.resetsAt() + ".");
    }

    private void work(Run r) {
        synchronized (this) {
            if (r.state != State.RUNNING) {
                return;
            }
            r.worker = Thread.currentThread();
        }
        try {
            IdeaModel.Request req = new IdeaModel.Request(r.id, IdeaRun.prompt(new IdeaRun.Inputs(r.question, r.project,
                    IntentRouter.PROJECTS, context.described(), context.planned())), IdeaRun.model(),
                    IdeaRun.permissions(), r.budget, r.conversation);
            IdeaModel.Outcome o = model.run(req, text -> r.partial = text == null ? "" : text);
            if (o == null) {
                finish(r, State.FAILED, null, "the run gave no result");
            } else if (o.error()) {
                String why = o.usageLimit() ? "Your Claude usage limit was reached" + (blank(o.why()) ? "." : ": " + o.why())
                        : blank(o.why()) ? "the run gave no reason" : o.why();
                finish(r, State.FAILED, null, why);
            } else if (blank(o.text())) {
                finish(r, State.FAILED, null, "the run ended without any ideas");
            } else {
                finish(r, State.DONE, o.text().strip(), null);
            }
        } catch (InterruptedException e) {
            // stopped or cut short: finish() already decided the end
        } catch (RuntimeException e) {
            LOG.warn("idea run {}: the model call failed: {}", r.id, e.toString());
            finish(r, State.FAILED, null, String.valueOf(e.getMessage()));
        } finally {
            synchronized (this) {
                r.worker = null;
            }
            Thread.interrupted(); // an interrupt that arrived late must not stay on a pooled thread
        }
    }

    /**
     * Ends the run once and returns its final status; null when it had ended already (a late result of a stopped run is
     * dropped here). A run that is cut short keeps what it had so far; with nothing yet it failed, and says so.
     */
    private Status finish(Run r, State to, String result, String why) {
        Status s;
        synchronized (this) {
            if (r.state != State.RUNNING) {
                return null;
            }
            if (to == State.CUT_SHORT) {
                result = r.partial == null ? "" : r.partial.strip();
                if (result.isEmpty()) {
                    to = State.FAILED;
                    result = null;
                    why = "the time limit of " + minutes(r.budget) + " was reached before the run had anything to report";
                }
            }
            r.state = to;
            r.cancelTimer.run();
            if (r.worker != null && r.worker != Thread.currentThread()) {
                r.worker.interrupt();
            }
            s = status(r, to, result, why);
            last = s;
            if (current == r) {
                current = null;
            }
        }
        changed();
        if (to == State.FAILED) {
            try {
                kittSays.accept("The idea run failed: " + why + (why.endsWith(".") ? "" : "."));
            } catch (RuntimeException e) {
                LOG.warn("idea run {}: kitt could not say it failed: {}", r.id, e.toString());
            }
        }
        for (Consumer<Status> l : listeners) {
            try {
                l.accept(s);
            } catch (RuntimeException e) {
                LOG.warn("idea run {}: a listener failed: {}", r.id, e.toString());
            }
        }
        return s;
    }

    /** {@link #current()} changed: a run started or ended. */
    private void changed() {
        for (Runnable l : changeListeners) {
            try {
                l.run();
            } catch (RuntimeException e) {
                LOG.warn("idea run: a change listener failed: {}", e.toString());
            }
        }
    }

    private Status status(Run r, State state, String result, String why) {
        State st = state == null ? r.state : state;
        return new Status(r.id, st, r.question, r.project, r.budget, r.startedAt, st.ended() ? clock.instant() : null,
                result, why);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    static String minutes(Duration d) {
        long m = Math.max(1, (d.toSeconds() + 30) / 60);
        return m == 1 ? "1 minute" : m + " minutes";
    }
}
