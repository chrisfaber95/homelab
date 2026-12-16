package dev.homelab.inbox.work;

import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationSessions.LookupSession;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.RunRecords;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * kitt's working sessions (H-041, docs/kitt-work.md): one long-lived {@code claude} process per conversation, in
 * stream-json mode. It replaces the lookup run of one {@code claude -p} per message and its 300 s limit.
 * <ul>
 * <li>The process starts with the conversation's first lookup and stays between messages. It has no time limit. It ends
 *     when its conversation ends (the quiet rule or New conversation), on H-040's Stop, or never by itself at the usage
 *     limit: then it pauses and waits for Chris's word.</li>
 * <li>A message while a run is busy is written into the same process. {@link #interrupt} is Esc.</li>
 * <li>Every tool call becomes one progress line in the conversation (ref {@value #PROGRESS}), scrubbed like every entry;
 *     the answer is a separate {@code answer} entry. Both are stored, so a run goes on, and its answer is waiting,
 *     with no kitt tab open.</li>
 * <li>A process that exits for another reason is started again with {@code --resume} by the next message.</li>
 * <li>Each busy period is one run record ({@link RunRecords}), so it is a live card on the Sessions tab and H-040's Stop
 *     (which signals the process through its session file) ends it.</li>
 * </ul>
 * Locking: state is changed under the lock of one {@link Work}; the conversation is written to only after the lock is
 * released, because the store calls back into {@link ConversationSessions}, which asks {@link #busy()}.
 */
public final class WorkingSessions {

    public static final String PROGRESS = "progress";
    public static final String ANSWER_REF = "work";
    /** Like {@link #HANDED}, but the message waits behind a busy run and goes in after it (Discord). */
    public static final String QUEUED = "\u0000queued behind the working session";
    /** What {@code ClaudeVoiceAnswerer} returns when the message went into a session: its answer is stored when it comes. */
    public static final String HANDED = "\u0000handed to the working session";

    /** What happened to a message: {@code handed} (it is in the process) or {@code say}, a sentence for the chat instead. */
    public record Sent(boolean handed, String say, boolean queued) {
        static Sent ok() {
            return new Sent(true, null, false);
        }

        static Sent said(String s) {
            return new Sent(false, s, false);
        }

        /** Waiting behind the busy run (Discord): it is sent to the session when that run is over, not before. */
        static Sent waiting() {
            return new Sent(true, null, true);
        }
    }

    /** A Discord message that came while a run was busy: its prompt is built when its turn comes. */
    private record Queued(boolean act, Prompter prompter) { }

    /** Builds the prompt for the message from the conversation's session (what Claude has not been told yet goes in it). */
    public interface Prompter {
        String prompt(LookupSession session);
    }

    enum State { IDLE, BUSY, PAUSED }

    private static final Logger LOG = LoggerFactory.getLogger(WorkingSessions.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern LIMIT = Pattern.compile(
            "(?i)usage limit|limit reached|hit your limit|rate.?limit|out of (extra )?usage|session limit");
    private static final Pattern EPOCH = Pattern.compile("\\|(\\d{9,13})\\b");
    private static final Pattern RESETS = Pattern.compile("(?i)resets?\\s+(?:at\\s+)?([^.|\\n]{2,40})");
    static final Pattern GO_ON = Pattern.compile("(?i)\\s*(?:ok(?:ay)?[, ]+)?(?:go on|go ahead|continue|carry on|resume|proceed"
            + "|yes(?: please)?|ja|ga door|ga maar door|doorgaan|verder)[.! ]*");
    private static final DateTimeFormatter UTC_TIME = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);
    static final String CONTINUE = "Chris says to go on: his usage limit is lifted. Continue where you stopped.";
    private static final int PROGRESS_MAX = 240;

    private final class Work {
        final long conv;
        String session;
        boolean act;
        boolean runWork = true;
        WorkProc proc;
        int gen;
        volatile State state = State.IDLE;
        RunRecords.Run run;
        int outstanding;
        String tab;
        boolean interrupted;
        boolean ending;
        boolean retried;
        String resets;       // when the usage limit lifts, as said in the chat; null when the CLI gave none
        String limitSeen;    // a rejected rate-limit event of this turn: its reset time
        String lastPrompt;
        Prompter lastPrompter;
        final java.util.ArrayDeque<Queued> queue = new java.util.ArrayDeque<>();
        Work(long conv) {
            this.conv = conv;
        }
    }

    private final WorkLauncher launcher;
    private final ConversationSessions sessions;
    private final RunRecords runs;
    private final ConversationNotes notes;
    private final Executor background;
    private final Map<Long, Work> works = new ConcurrentHashMap<>();
    private final AtomicInteger requests = new AtomicInteger();
    private volatile BiConsumer<String, String> answered = (tab, text) -> { };
    private volatile long stopWaitMillis = 3000;
    private final java.util.List<Runnable> changed = new java.util.concurrent.CopyOnWriteArrayList<>();

    public WorkingSessions(WorkLauncher launcher, ConversationSessions sessions, RunRecords runs, ConversationNotes notes,
                           Executor background) {
        this.launcher = launcher;
        this.sessions = sessions;
        this.runs = runs;
        this.notes = notes;
        this.background = background;
        sessions.busyWhen(this::busy);
        sessions.onEnd(this::end);
    }

    /** Told with (tab, answer) for every real answer, to speak it in the tab it was asked in (H-037). */
    public void onAnswer(BiConsumer<String, String> hook) {
        this.answered = hook;
    }

    /**
     * Told whenever a session's state (idle, busy, paused) changes, so kitt's chat stream can push it (H-041). The hook
     * must be quick and must not call back into this class while it runs: it is called with the session's lock held.
     */
    public void onChange(Runnable hook) {
        changed.add(hook);
    }

    private void set(Work w, State s) {
        if (w.state == s) {
            return;
        }
        w.state = s;
        for (Runnable r : changed) {
            try {
                r.run();
            } catch (RuntimeException e) {
                LOG.warn("kitt work {}: a state listener failed: {}", w.conv, e.toString());
            }
        }
    }

    /** Tests: how long the exit of a process waits for H-040's Stop to mark its record (default 3 s). */
    void stopWait(long millis) {
        this.stopWaitMillis = millis;
    }

    // --- state --------------------------------------------------------------------------------------------------------

    /** True while any session is working or paused: the conversation is not quiet then (H-037's rule, H-041). */
    public boolean busy() {
        for (Work w : works.values()) {
            if (w.state != State.IDLE) {
                return true;
            }
        }
        return false;
    }

    /** True when the current conversation's session is busy or paused: a message then goes straight into it. */
    public boolean engaged() {
        Work w = works.get(sessions.currentId());
        return w != null && w.state != State.IDLE;
    }

    /** {@code state} (none, idle, busy, paused), the conversation, the process id, and when the limit lifts, for the API. */
    public Map<String, Object> state() {
        Work w = works.get(sessions.currentId());
        Map<String, Object> m = new LinkedHashMap<>();
        boolean up = w != null && w.proc != null && w.proc.alive();
        m.put("state", w == null || !up && w.state == State.IDLE ? "none" : w.state.name().toLowerCase());
        m.put("conversation", sessions.currentId());
        m.put("pid", up ? w.proc.pid() : null);
        m.put("session", w == null ? null : w.session);
        m.put("resets_at", w == null ? null : w.resets);
        return m;
    }

    // --- messages -------------------------------------------------------------------------------------------------------

    /**
     * Gives Chris's message to the current conversation's session, starting its process when there is none (or resuming
     * the Claude session when the process is gone). While the session is paused at the usage limit only "go on" goes in.
     */
    private volatile java.util.function.BooleanSupplier runWork = () -> true;

    /** The switch "Kitt may run work", read when a process starts; off keeps subagents out of it (H-041). */
    public void runWorkSwitch(java.util.function.BooleanSupplier s) {
        this.runWork = s;
    }

    public Sent send(String text, String tab, boolean act, Prompter prompter) {
        LookupSession s = sessions.lookupSession();
        Work w = works.computeIfAbsent(s.conversation(), Work::new);
        String prompt = null;
        synchronized (w) {
            if (w.state == State.PAUSED) {
                if (!GO_ON.matcher(text).matches()) {
                    return Sent.said(pausedSentence(w));
                }
                prompt = CONTINUE;
            }
        }
        if (prompt == null) {
            prompt = prompter.prompt(s);
        }
        return deliver(w, s, prompt, tab, act, prompter);
    }

    /**
     * A message from Discord (H-041): it never goes into a busy run. While the session is busy it waits in a queue and is
     * sent, in order, once that run has ended; while paused at the usage limit it is refused with the pause sentence (only
     * Chris's "go on" in kitt resumes). On an idle session it is sent at once, like {@link #send}.
     */
    public Sent sendQueued(boolean act, Prompter prompter) {
        LookupSession s = sessions.lookupSession();
        Work w = works.computeIfAbsent(s.conversation(), Work::new);
        synchronized (w) {
            if (w.state == State.PAUSED) {
                return Sent.said(pausedSentence(w));
            }
            if (w.state == State.BUSY) {
                w.queue.add(new Queued(act, prompter));
                return Sent.waiting();
            }
        }
        return deliver(w, s, prompter.prompt(s), null, act, prompter);
    }

    /** The run is over: the first Discord message that waited goes in now (the next one after that run, and so on). */
    private void drainQueue(Work w) {
        Queued q;
        synchronized (w) {
            if (w.state != State.IDLE || w.ending) {
                return;
            }
            q = w.queue.poll();
        }
        if (q == null) {
            return;
        }
        background.execute(() -> {
            try {
                LookupSession s = sessions.lookupSession();
                if (s.conversation() != w.conv) {
                    return;  // the conversation ended meanwhile: the message belongs to one that is closed
                }
                Sent sent = deliver(w, s, q.prompter().prompt(s), null, q.act(), q.prompter());
                if (!sent.handed()) {
                    say(w, sent.say());
                }
            } catch (RuntimeException e) {
                LOG.error("kitt work {}: a queued Discord message could not be sent", w.conv, e);
                say(w, "I could not send a queued message to my working session; please send it again.");
            }
        });
    }

    /** The resume of a paused session (the API): only Chris's call does this, never a timer. False when nothing is paused. */
    public Sent resume(String tab, boolean act) {
        LookupSession s = sessions.lookupSession();
        Work w = works.get(s.conversation());
        if (w == null || w.state != State.PAUSED) {
            return Sent.said("Nothing is paused.");
        }
        return deliver(w, s, CONTINUE, tab, act, null);
    }

    private Sent deliver(Work w, LookupSession s, String prompt, String tab, boolean act, Prompter prompter) {
        String failed = null;
        RunRecords.Run started = null;
        synchronized (w) {
            try {
                boolean fresh = w.proc == null || !w.proc.alive() || w.state == State.IDLE && (w.act != act || w.runWork != runWork.getAsBoolean());
                if (fresh) {
                    if (w.proc != null && w.proc.alive()) {
                        w.gen++;
                        w.proc.kill();  // the mode (acting or not) is fixed when claude starts: restart it, same session
                    }
                    w.gen++;
                    int gen = w.gen;
                    w.session = s.session();
                    w.act = act;
                    w.runWork = runWork.getAsBoolean();
                    w.retried = false;
                    w.proc = launcher.start(new WorkLauncher.Launch(s.conversation(), s.session(), s.resume(), act, w.runWork),
                            line -> onLine(w, gen, line), code -> onExit(w, gen, code));
                    LOG.info("kitt work {}: process {} started ({} session {})", w.conv, w.proc.pid(),
                            s.resume() ? "resumed" : "new", s.session());
                }
                w.proc.write(userMessage(prompt));
                w.outstanding++;
                w.tab = tab;
                w.lastPrompt = prompt;
                w.lastPrompter = prompter;
                if (w.state != State.BUSY) {
                    set(w, State.BUSY);
                    started = runs.start(s.session(), "lookup", act ? "act" : "read", String.valueOf(s.conversation()), 0);
                    w.run = started;
                }
            } catch (IOException | RuntimeException e) {
                LOG.error("kitt work {}: the message could not be given to the session", w.conv, e);
                failed = "I could not reach my working session just now; please send that again.";
                if (w.proc != null && !w.proc.alive()) {
                    w.proc = null;
                }
            }
        }
        if (failed != null) {
            return Sent.said(failed);
        }
        sessions.lookupDone(s.session(), sessions.lastId());  // from here on the session knows the conversation so far
        return Sent.ok();
    }

    static String userMessage(String prompt) {
        return JSON.writeValueAsString(Map.of("type", "user", "message", Map.of("role", "user", "content", prompt)));
    }

    // --- interrupt ------------------------------------------------------------------------------------------------------

    /** Esc: stops the current step of a busy run; the session stays up and answers the next message. False when nothing is busy. */
    public boolean interrupt() {
        Work w = works.get(sessions.currentId());
        if (w == null) {
            return false;
        }
        synchronized (w) {
            if (w.state != State.BUSY || w.proc == null) {
                return false;
            }
            w.interrupted = true;
            try {
                w.proc.write(JSON.writeValueAsString(Map.of("type", "control_request",
                        "request_id", "interrupt-" + requests.incrementAndGet(), "request", Map.of("subtype", "interrupt"))));
                return true;
            } catch (IOException | RuntimeException e) {
                w.interrupted = false;
                LOG.error("kitt work {}: the interrupt could not be sent", w.conv, e);
                return false;
            }
        }
    }

    // --- what the process says ------------------------------------------------------------------------------------------

    private void onLine(Work w, int gen, String line) {
        JsonNode ev;
        try {
            ev = JSON.readTree(line);
        } catch (RuntimeException e) {
            LOG.debug("kitt work {}: a line that is not JSON: {}", w.conv, line);
            return;
        }
        String type = ev.path("type").asString("");
        synchronized (w) {
            if (gen != w.gen) {
                return;  // a process that was replaced
            }
        }
        switch (type) {
            case "assistant" -> {
                JsonNode content = ev.path("message").path("content");
                for (int i = 0; i < content.size(); i++) {
                    JsonNode block = content.get(i);
                    if ("tool_use".equals(block.path("type").asString(""))) {
                        progress(w, describe(block.path("name").asString("tool"), block.path("input")));
                    }
                }
            }
            case "rate_limit_event" -> {
                JsonNode info = ev.path("rate_limit_info");
                if ("rejected".equals(info.path("status").asString(""))) {
                    synchronized (w) {
                        w.limitSeen = info.has("resetsAt") ? at(info.path("resetsAt").asLong(0)) : "";
                    }
                }
            }
            case "result" -> result(w, ev);
            default -> { }
        }
    }

    private void progress(Work w, String line) {
        String clean = ConversationStore.scrub(line);
        try {
            notes.note("box", "kitt", "notification", clean, null, PROGRESS);
        } catch (RuntimeException e) {
            LOG.error("kitt work {}: a progress line could not be stored", w.conv, e);
        }
    }

    /** One line for a tool call: the command, file or pattern it works on, short. */
    static String describe(String tool, JsonNode input) {
        String what = "";
        for (String key : new String[] {"command", "file_path", "pattern", "url", "query", "description", "path", "prompt"}) {
            String v = input.path(key).asString("");
            if (!v.isBlank()) {
                what = v;
                break;
            }
        }
        if (what.isEmpty() && !input.isMissingNode()) {
            what = input.toString();
        }
        what = what.strip().replaceAll("\\s+", " ");
        String line = what.isEmpty() ? tool : tool + ": " + what;
        return line.length() > PROGRESS_MAX ? line.substring(0, PROGRESS_MAX) + "…" : line;
    }

    private void result(Work w, JsonNode ev) {
        String text = ev.path("result").asString("");
        boolean error = ev.path("is_error").asBoolean(false);
        String say = null;
        boolean answer = false;
        RunRecords.Run finish = null;
        String outcome = RunRecords.DONE;
        boolean retry = false;
        String tab;
        synchronized (w) {
            tab = w.tab;
            w.outstanding = Math.max(0, w.outstanding - 1);
            boolean limit = w.limitSeen != null || error && LIMIT.matcher(text).find();
            if (limit) {
                set(w, State.PAUSED);
                w.outstanding = 0;
                w.resets = resetTime(ev, text, w.limitSeen);
                w.limitSeen = null;
                outcome = RunRecords.FAILED;
                say = pausedSentence(w);
                text = "Paused at the usage limit.";
            } else if (w.interrupted) {
                w.interrupted = false;
                w.outstanding = 0;
                outcome = RunRecords.STOPPED;
                say = "Interrupted. I am ready for your next message.";
            } else if (error) {
                if (text.contains("No conversation found") && !w.retried && w.lastPrompter != null) {
                    retry = true;
                } else {
                    LOG.error("kitt work {}: the run ended with an error: {}", w.conv, text,
                            new IllegalStateException("claude reported an error result"));
                    outcome = RunRecords.FAILED;
                    say = "That run ended with an error, so there is no answer. Ask again and I will retry.";
                }
            } else {
                answer = !text.isBlank();
                say = answer ? text : "The run finished without an answer.";
            }
            if (!retry && w.outstanding == 0) {
                if (w.state != State.PAUSED) {
                    set(w, State.IDLE);
                }
                finish = w.run;
                w.run = null;
            }
        }
        if (retry) {
            retryLost(w);
            return;
        }
        if (finish != null) {
            finishRun(w, finish, outcome, answer ? text : say);
        }
        say(w, say);
        if (answer) {
            try {
                answered.accept(tab, say);
            } catch (RuntimeException e) {
                LOG.error("kitt work {}: the answer could not be spoken", w.conv, e);
            }
        }
        if (finish != null) {
            drainQueue(w);
        }
    }

    /** The Claude session could not be resumed (it is gone): the conversation gets a new one and the message is sent again. */
    private void retryLost(Work w) {
        LOG.warn("kitt work {}: the Claude session {} could not be resumed, starting a new one", w.conv, w.session);
        LookupSession s = sessions.lookupLost(w.session);
        Prompter p;
        boolean act;
        RunRecords.Run old;
        synchronized (w) {
            p = w.lastPrompter;
            act = w.act;
            w.retried = true;
            w.outstanding = 0;
            set(w, State.IDLE);
            old = w.run;
            w.run = null;
            w.gen++;
            if (w.proc != null) {
                WorkProc dead = w.proc;
                w.proc = null;
                background.execute(() -> kill(dead));
            }
        }
        if (old != null) {
            finishRun(w, old, RunRecords.FAILED, "The session was lost; starting a new one.");
        }
        Sent sent = deliver(w, s, p.prompt(s), w.tab, act, p);
        if (!sent.handed()) {
            say(w, sent.say());
        }
    }

    private void onExit(Work w, int gen, int code) {
        RunRecords.Run run;
        State was;
        synchronized (w) {
            if (gen != w.gen) {
                return;
            }
            w.proc = null;
            was = w.state;
            run = w.run;
            if (w.ending || was != State.BUSY) {
                if (was == State.BUSY) {
                    set(w, State.IDLE);
                }
                return;
            }
        }
        boolean stopped = waitForStop(run);
        synchronized (w) {
            if (gen != w.gen) {
                return;
            }
            set(w, State.IDLE);
            w.outstanding = 0;
            w.run = null;
        }
        if (stopped) {
            finishRun(w, run, RunRecords.STOPPED, "Stopped.");
            say(w, "The run was stopped, so there is no answer.");
        } else {
            LOG.error("kitt work {}: the process ended during a run (exit {})", w.conv, code,
                    new IllegalStateException("claude exited with " + code + " while a run was busy"));
            finishRun(w, run, RunRecords.FAILED, "The session ended during the run.");
            say(w, "My working session ended before it answered, so there is no answer. Send your message again and it "
                    + "carries on from where we were.");
        }
        drainQueue(w);
    }

    /** H-040's Stop signals the process first and marks the record after: give it a moment before calling an exit a crash. */
    private boolean waitForStop(RunRecords.Run run) {
        if (run == null) {
            return false;
        }
        long until = System.nanoTime() + stopWaitMillis * 1_000_000L;
        do {
            try {
                if (runs.get(run.id()).map(r -> RunRecords.STOPPED.equals(r.outcome())).orElse(false)) {
                    return true;
                }
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (RuntimeException e) {
                LOG.error("kitt work: the run record could not be read", e);
                return false;
            }
        } while (System.nanoTime() < until);
        return false;
    }

    private void finishRun(Work w, RunRecords.Run run, String outcome, String text) {
        try {
            runs.finish(run.id(), outcome, text);
        } catch (RuntimeException e) {
            LOG.error("kitt work {}: the run record could not be finished", w.conv, e);
        }
    }

    private void say(Work w, String text) {
        try {
            notes.note("box", "kitt", "answer", text, null, ANSWER_REF);
        } catch (RuntimeException e) {
            LOG.error("kitt work {}: the answer could not be stored", w.conv, e);
        }
    }

    // --- the usage limit --------------------------------------------------------------------------------------------

    private String resetTime(JsonNode ev, String text, String fromEvent) {
        if (fromEvent != null && !fromEvent.isEmpty()) {
            return fromEvent;
        }
        Matcher m = EPOCH.matcher(text);
        if (m.find()) {
            long n = Long.parseLong(m.group(1));
            return at(m.group(1).length() > 10 ? n / 1000 : n);
        }
        Matcher r = RESETS.matcher(text);
        return r.find() ? r.group(1).strip() : null;
    }

    private String at(long epochSeconds) {
        return epochSeconds <= 0 ? null : UTC_TIME.format(Instant.ofEpochSecond(epochSeconds)) + " UTC";
    }

    private static String pausedSentence(Work w) {
        return "I have paused at your Claude usage limit" + (w.resets == null ? "" : "; it lifts at " + w.resets)
                + ". Say \"go on\" when you want me to continue.";
    }

    // --- the end of a conversation ----------------------------------------------------------------------------------

    /** The conversation ended (the quiet rule, New conversation): its process and everything under it goes. */
    public void end(long conversation) {
        Work w = works.remove(conversation);
        if (w == null) {
            return;
        }
        RunRecords.Run run;
        WorkProc proc;
        synchronized (w) {
            w.ending = true;
            w.gen++;
            proc = w.proc;
            w.proc = null;
            run = w.run;
            w.run = null;
            set(w, State.IDLE);
            w.queue.clear();
        }
        if (run != null) {
            try {
                runs.markOutcome(run.id(), RunRecords.STOPPED);
            } catch (RuntimeException e) {
                LOG.error("kitt work {}: the run record could not be marked", conversation, e);
            }
        }
        if (proc != null) {
            LOG.info("kitt work {}: the conversation ended, ending process {}", conversation, proc.pid());
            background.execute(() -> kill(proc));
        }
    }

    private void kill(WorkProc proc) {
        try {
            proc.kill();
        } catch (RuntimeException e) {
            LOG.error("kitt work: process {} could not be taken down", proc.pid(), e);
        }
    }

    /** Called every minute: a session that is not busy and whose conversation is quiet or over is ended. */
    public void sweep() {
        long current = sessions.currentId();
        for (Work w : works.values()) {
            if (w.state != State.IDLE) {
                continue;
            }
            if (w.conv != current || sessions.quiet()) {
                end(w.conv);
            }
        }
    }

    /** The backend stops: every process goes (their stdin would close anyway). */
    public void close() {
        for (Long conv : java.util.List.copyOf(works.keySet())) {
            end(conv);
        }
    }

    /** The process of the current conversation, if there is one (tests, the API). */
    public WorkProc processOf(long conversation) {
        Work w = works.get(conversation);
        return w == null ? null : w.proc;
    }
}
