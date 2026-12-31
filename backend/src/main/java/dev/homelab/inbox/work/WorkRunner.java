package dev.homelab.inbox.work;

import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationSessions.LookupSession;
import dev.homelab.inbox.core.RunRecords;
import dev.homelab.inbox.limit.LimitMessage;
import dev.homelab.inbox.limit.LimitReports;
import dev.homelab.inbox.work.Work.State;
import dev.homelab.inbox.work.WorkingSessions.Prompter;
import dev.homelab.inbox.work.WorkingSessions.Sent;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The process side of the working sessions: gives a message to a session's process (starting it when there is none) and
 * handles what the process says and how it ends. State changes under the lock of one {@link Work}; the conversation is
 * written to only after the lock is released, because the store calls back into {@link ConversationSessions}.
 */
final class WorkRunner {

    private static final Logger LOG = LoggerFactory.getLogger(WorkingSessions.class);
    static final JsonMapper JSON = JsonMapper.builder().build();

    private final WorkLauncher launcher;
    private final ConversationSessions sessions;
    private final WorkRecords records;
    private final WorkTalk talk;
    private final Executor background;
    private final LimitReports limits;
    private volatile BiConsumer<String, String> answered = (tab, text) -> { };
    private volatile BooleanSupplier runWork = () -> true;

    WorkRunner(WorkLauncher launcher, ConversationSessions sessions, WorkRecords records, WorkTalk talk, Executor background,
               LimitReports limits) {
        this.launcher = launcher;
        this.sessions = sessions;
        this.records = records;
        this.talk = talk;
        this.background = background;
        this.limits = limits;
    }

    void onAnswer(BiConsumer<String, String> hook) {
        this.answered = hook;
    }

    void runWorkSwitch(BooleanSupplier s) {
        this.runWork = s;
    }

    // --- to the process -------------------------------------------------------------------------------------------------

    /** Gives the prompt to the session's process; {@code prompter} builds it again when the Claude session turns out lost. */
    Sent deliver(Work w, LookupSession s, String prompt, String tab, boolean act, Prompter prompter) {
        synchronized (w) {
            try {
                if (!w.up() || w.state() == State.IDLE && (w.act != act || w.runWork != runWork.getAsBoolean())) {
                    start(w, s, act);
                }
                w.proc.write(userMessage(prompt));
                w.outstanding++;
                w.tab = tab;
                w.lastPrompter = prompter;
                if (w.state() != State.BUSY) {
                    w.state(State.BUSY);
                    w.run = records.start(s, act);
                }
            } catch (IOException | RuntimeException e) {
                LOG.error("kitt work {}: the message could not be given to the session", w.conv, e);
                if (!w.up()) {
                    w.proc = null;
                }
                return Sent.said("I could not reach my working session just now; please send that again.");
            }
        }
        sessions.lookupDone(s.session(), sessions.lastId());  // from here on the session knows the conversation so far
        return Sent.ok();
    }

    /** A new process for the session, in place of one that is still up: what it may do is fixed when claude starts. */
    private void start(Work w, LookupSession s, boolean act) throws IOException {
        if (w.up()) {
            w.gen++;
            w.proc.kill();
        }
        int gen = ++w.gen;
        w.session = s.session();
        w.act = act;
        w.runWork = runWork.getAsBoolean();
        w.retried = false;
        w.proc = launcher.start(new WorkLauncher.Launch(s.conversation(), s.session(), s.resume(), act, w.runWork),
                line -> onLine(w, gen, line), code -> onExit(w, gen, code));
        LOG.info("kitt work {}: process {} started ({} session {})", w.conv, w.proc.pid(), s.resume() ? "resumed" : "new",
                s.session());
    }

    private static String userMessage(String prompt) {
        return JSON.writeValueAsString(Map.of("type", "user", "message", Map.of("role", "user", "content", prompt)));
    }

    /** The run is over: the first Discord message that waited goes in now (the next one after that run, and so on). */
    private void drainQueue(Work w) {
        Work.Queued q;
        synchronized (w) {
            if (w.state() != State.IDLE || w.ending) {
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
                sayWhenRefused(w, deliver(w, s, q.prompter().prompt(s), null, q.act(), q.prompter()));
            } catch (RuntimeException e) {
                LOG.error("kitt work {}: a queued Discord message could not be sent", w.conv, e);
                talk.say(w.conv, "I could not send a queued message to my working session; please send it again.");
            }
        });
    }

    private void sayWhenRefused(Work w, Sent sent) {
        if (!sent.handed()) {
            talk.say(w.conv, sent.say());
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
        synchronized (w) {
            if (gen != w.gen) {
                return;  // a process that was replaced
            }
        }
        switch (ev.path("type").asString("")) {
            case "assistant" -> talk.progress(w.conv, ev);
            case "rate_limit_event" -> {
                LimitMessage.Hit hit = UsagePause.inEvent(ev);
                if (hit != null) {
                    synchronized (w) {
                        w.limitSeen = hit;
                    }
                }
            }
            case "result" -> result(w, ev.path("result").asString(""), ev.path("is_error").asBoolean(false));
            default -> { }
        }
    }

    /** How a turn ended: the outcome for its run record, what kitt says, and whether that is Claude's own answer. */
    private record Turn(String outcome, String say, boolean answer, String record) {
        static Turn said(String outcome, String say) {
            return new Turn(outcome, say, false, say);
        }
    }

    private void result(Work w, String text, boolean error) {
        Turn turn;
        RunRecords.Run finish = null;
        String tab;
        synchronized (w) {
            tab = w.tab;
            w.outstanding = Math.max(0, w.outstanding - 1);
            turn = turn(w, text, error);
            if (turn != null && w.outstanding == 0) {
                if (w.state() != State.PAUSED) {
                    w.state(State.IDLE);
                }
                finish = w.takeRun();
            }
        }
        if (turn == null) {
            retryLost(w);
            return;
        }
        if (finish != null) {
            records.finish(w, finish, turn.outcome(), turn.record());
        }
        talk.say(w.conv, turn.say());
        if (turn.answer()) {
            try {
                answered.accept(tab, turn.say());
            } catch (RuntimeException e) {
                LOG.error("kitt work {}: the answer could not be spoken", w.conv, e);
            }
        }
        if (finish != null) {
            drainQueue(w);
        }
    }

    /** With the lock held. Null: the Claude session is gone, and this message was not tried in a new one yet. */
    private Turn turn(Work w, String text, boolean error) {
        LimitMessage.Hit limit = UsagePause.ofTurn(w, error, text);
        if (limit != null) {
            w.state(State.PAUSED);
            w.outstanding = 0;
            w.resets = limit.resetsAt();
            w.limitSeen = null;
            limits.reached(UsagePause.LIMIT_SOURCE, w.resets);
            return Turn.said(RunRecords.FAILED, UsagePause.sentence(w));
        }
        if (w.interrupted) {
            w.interrupted = false;
            w.outstanding = 0;
            return Turn.said(RunRecords.STOPPED, "Interrupted. I am ready for your next message.");
        }
        if (error) {
            if (text.contains("No conversation found") && !w.retried && w.lastPrompter != null) {
                return null;
            }
            LOG.error("kitt work {}: the run ended with an error: {}", w.conv, text,
                    new IllegalStateException("claude reported an error result"));
            return Turn.said(RunRecords.FAILED, "That run ended with an error, so there is no answer. Ask again and I will retry.");
        }
        limits.answered(UsagePause.LIMIT_SOURCE);
        return text.isBlank() ? Turn.said(RunRecords.DONE, "The run finished without an answer.")
                : new Turn(RunRecords.DONE, text, true, text);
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
            w.state(State.IDLE);
            old = w.takeRun();
            w.gen++;
            if (w.proc != null) {
                WorkProc dead = w.proc;
                w.proc = null;
                kill(dead);
            }
        }
        if (old != null) {
            records.finish(w, old, RunRecords.FAILED, "The session was lost; starting a new one.");
        }
        sayWhenRefused(w, deliver(w, s, p.prompt(s), w.tab, act, p));
    }

    // --- its end --------------------------------------------------------------------------------------------------------

    private void onExit(Work w, int gen, int code) {
        RunRecords.Run run;
        synchronized (w) {
            if (gen != w.gen) {
                return;
            }
            w.proc = null;
            run = w.run;
            if (w.ending || w.state() != State.BUSY) {
                if (w.state() == State.BUSY) {
                    w.state(State.IDLE);
                }
                return;
            }
        }
        boolean stopped = records.waitForStop(run);
        synchronized (w) {
            if (gen != w.gen) {
                return;
            }
            w.state(State.IDLE);
            w.outstanding = 0;
            w.run = null;
        }
        if (stopped) {
            records.finish(w, run, RunRecords.STOPPED, "Stopped.");
            talk.say(w.conv, "The run was stopped, so there is no answer.");
        } else {
            LOG.error("kitt work {}: the process ended during a run (exit {})", w.conv, code,
                    new IllegalStateException("claude exited with " + code + " while a run was busy"));
            records.finish(w, run, RunRecords.FAILED, "The session ended during the run.");
            talk.say(w.conv, "My working session ended before it answered, so there is no answer. Send your message again and it "
                    + "carries on from where we were.");
        }
        drainQueue(w);
    }

    /** Takes a process down in the background: that waits until its whole tree is gone. */
    void kill(WorkProc proc) {
        background.execute(() -> {
            try {
                proc.kill();
            } catch (RuntimeException e) {
                LOG.error("kitt work: process {} could not be taken down", proc.pid(), e);
            }
        });
    }
}
