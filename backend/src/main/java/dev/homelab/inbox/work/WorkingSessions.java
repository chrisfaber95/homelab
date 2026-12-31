package dev.homelab.inbox.work;

import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationSessions.LookupSession;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.RunRecords;
import dev.homelab.inbox.limit.LimitReports;
import dev.homelab.inbox.work.Work.State;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    /** Builds the prompt for the message from the conversation's session (what Claude has not been told yet goes in it). */
    public interface Prompter {
        String prompt(LookupSession session);
    }

    private static final Logger LOG = LoggerFactory.getLogger(WorkingSessions.class);

    private final ConversationSessions sessions;
    private final WorkRecords records;
    private final WorkRunner runner;
    private final Map<Long, Work> works = new ConcurrentHashMap<>();
    private final AtomicInteger requests = new AtomicInteger();
    private final List<Runnable> changed = new CopyOnWriteArrayList<>();

    public WorkingSessions(WorkLauncher launcher, ConversationSessions sessions, RunRecords runs, ConversationNotes notes,
                           Executor background, LimitReports limits) {
        this.sessions = sessions;
        this.records = new WorkRecords(runs);
        this.runner = new WorkRunner(launcher, sessions, records, new WorkTalk(notes), background, limits);
        sessions.busyWhen(this::busy);
        sessions.onEnd(this::end);
    }

    /** Told with (tab, answer) for every real answer, to speak it in the tab it was asked in (H-037). */
    public void onAnswer(BiConsumer<String, String> hook) {
        runner.onAnswer(hook);
    }

    /**
     * Told whenever a session's state (idle, busy, paused) changes, so kitt's chat stream can push it (H-041). The hook
     * must be quick and must not call back into this class while it runs: it is called with the session's lock held.
     */
    public void onChange(Runnable hook) {
        changed.add(hook);
    }

    private void changed(Work w) {
        for (Runnable r : changed) {
            try {
                r.run();
            } catch (RuntimeException e) {
                LOG.warn("kitt work {}: a state listener failed: {}", w.conv, e.toString());
            }
        }
    }

    /** The switch "Kitt may run work", read when a process starts; off keeps subagents out of it (H-041). */
    public void runWorkSwitch(BooleanSupplier s) {
        runner.runWorkSwitch(s);
    }

    /** Tests: how long the exit of a process waits for H-040's Stop to mark its record (default 3 s). */
    void stopWait(long millis) {
        records.stopWait(millis);
    }

    // --- state --------------------------------------------------------------------------------------------------------

    /** True while any session is working or paused: the conversation is not quiet then (H-037's rule, H-041). */
    public boolean busy() {
        return works.values().stream().anyMatch(w -> w.state() != State.IDLE);
    }

    /** True when the current conversation's session is busy or paused: a message then goes straight into it. */
    public boolean engaged() {
        Work w = works.get(sessions.currentId());
        return w != null && w.state() != State.IDLE;
    }

    /** {@code state} (none, idle, busy, paused), the conversation, the process id, and when the limit lifts, for the API. */
    public Map<String, Object> state() {
        Work w = works.get(sessions.currentId());
        Map<String, Object> m = new LinkedHashMap<>();
        boolean up = w != null && w.up();
        m.put("state", w == null || !up && w.state() == State.IDLE ? "none" : w.state().name().toLowerCase());
        m.put("conversation", sessions.currentId());
        m.put("pid", up ? w.proc.pid() : null);
        m.put("session", w == null ? null : w.session);
        m.put("resets_at", w == null ? null : UsagePause.clockTime(w.resets));
        return m;
    }

    // --- messages -------------------------------------------------------------------------------------------------------

    /**
     * Gives Chris's message to the current conversation's session, starting its process when there is none (or resuming
     * the Claude session when the process is gone). While the session is paused at the usage limit only "go on" goes in.
     */
    public Sent send(String text, String tab, boolean act, Prompter prompter) {
        LookupSession s = sessions.lookupSession();
        Work w = works.computeIfAbsent(s.conversation(), c -> new Work(c, this::changed));
        String prompt = null;
        synchronized (w) {
            if (w.state() == State.PAUSED) {
                if (!UsagePause.goOn(text)) {
                    return Sent.said(UsagePause.sentence(w));
                }
                prompt = UsagePause.CONTINUE;
            }
        }
        if (prompt == null) {
            prompt = prompter.prompt(s);
        }
        return runner.deliver(w, s, prompt, tab, act, prompter);
    }

    /**
     * A message from Discord (H-041): it never goes into a busy run. While the session is busy it waits in a queue and is
     * sent, in order, once that run has ended; while paused at the usage limit it is refused with the pause sentence (only
     * Chris's "go on" in kitt resumes). On an idle session it is sent at once, like {@link #send}.
     */
    public Sent sendQueued(boolean act, Prompter prompter) {
        LookupSession s = sessions.lookupSession();
        Work w = works.computeIfAbsent(s.conversation(), c -> new Work(c, this::changed));
        synchronized (w) {
            if (w.state() == State.PAUSED) {
                return Sent.said(UsagePause.sentence(w));
            }
            if (w.state() == State.BUSY) {
                w.queue.add(new Work.Queued(act, prompter));
                return Sent.waiting();
            }
        }
        return runner.deliver(w, s, prompter.prompt(s), null, act, prompter);
    }

    /** The resume of a paused session (the API): only Chris's call does this, never a timer. False when nothing is paused. */
    public Sent resume(String tab, boolean act) {
        LookupSession s = sessions.lookupSession();
        Work w = works.get(s.conversation());
        if (w == null || w.state() != State.PAUSED) {
            return Sent.said("Nothing is paused.");
        }
        return runner.deliver(w, s, UsagePause.CONTINUE, tab, act, null);
    }

    // --- interrupt ------------------------------------------------------------------------------------------------------

    /** Esc: stops the current step of a busy run; the session stays up and answers the next message. False when nothing is busy. */
    public boolean interrupt() {
        Work w = works.get(sessions.currentId());
        if (w == null) {
            return false;
        }
        synchronized (w) {
            if (w.state() != State.BUSY || w.proc == null) {
                return false;
            }
            w.interrupted = true;
            try {
                w.proc.write(WorkRunner.JSON.writeValueAsString(Map.of("type", "control_request",
                        "request_id", "interrupt-" + requests.incrementAndGet(), "request", Map.of("subtype", "interrupt"))));
                return true;
            } catch (IOException | RuntimeException e) {
                w.interrupted = false;
                LOG.error("kitt work {}: the interrupt could not be sent", w.conv, e);
                return false;
            }
        }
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
            run = w.takeRun();
            w.state(State.IDLE);
            w.queue.clear();
        }
        if (run != null) {
            records.markStopped(w, run);
        }
        if (proc != null) {
            LOG.info("kitt work {}: the conversation ended, ending process {}", conversation, proc.pid());
            runner.kill(proc);
        }
    }

    /** Called every minute: a session that is not busy and whose conversation is quiet or over is ended. */
    public void sweep() {
        long current = sessions.currentId();
        for (Work w : works.values()) {
            if (w.state() != State.IDLE) {
                continue;
            }
            if (w.conv != current || sessions.quiet()) {
                end(w.conv);
            }
        }
    }

    /** The backend stops: every process goes (their stdin would close anyway). */
    public void close() {
        for (Long conv : List.copyOf(works.keySet())) {
            end(conv);
        }
    }

    /** The process of the current conversation, if there is one (tests, the API). */
    public WorkProc processOf(long conversation) {
        Work w = works.get(conversation);
        return w == null ? null : w.proc;
    }
}
