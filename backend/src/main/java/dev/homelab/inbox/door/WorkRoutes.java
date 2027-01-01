package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.work.WorkingSessions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/** The working session of the current conversation, and the merges that wait for Chris's tap (H-041). */
class WorkRoutes implements DoorArea {

    private final KittAccess access;
    private final DoorTalk talk;
    private volatile WorkingSessions work;
    /** Where {@link #working} reads the session state: the working sessions once attached (tests set their own). */
    private volatile Supplier<Map<String, Object>> state;

    WorkRoutes(KittAccess access, DoorTalk talk) {
        this.access = access;
        this.talk = talk;
    }

    void attach(WorkingSessions w) {
        this.work = w;
        this.state = w::state;
    }

    void stateFrom(Supplier<Map<String, Object>> source) {
        this.state = source;
    }

    @Override
    public List<Route<Call.Handler>> routes() {
        return List.of(
                Route.get("/api/work", c -> withWork("read", w -> new Result(200, w.state()))),
                Route.post("/api/work/interrupt", c -> withWork("ask", w -> w.interrupt()
                        ? Result.of(200, "interrupted", true) : Result.error(409, "nothing is running to interrupt"))),
                Route.post("/api/work/resume", c -> withWork("ask", w -> resume(w, c.text("tab")))),
                Route.get("/api/merges", c -> withGate("read", g -> Result.of(200, "pending", new ArrayList<Object>(g.pending())))),
                Route.post("/api/merges/{id}/{decision}", c -> decide(Long.parseLong(c.part(0)), c.part(1).equals("confirm")),
                        "[0-9]{1,18}", "confirm|cancel"));
    }

    private Result withWork(String action, Function<WorkingSessions, Result> then) {
        Result r = access.need(action);
        if (r != null) {
            return r;
        }
        WorkingSessions w = work;
        return w == null ? Result.error(503, "working sessions are not wired") : then.apply(w);
    }

    private Result withGate(String action, Function<WorkGate, Result> then) {
        Result r = access.need(action);
        if (r != null) {
            return r;
        }
        WorkGate g = talk.chat().gate();
        return g == null ? Result.error(503, "merge confirmation is not wired") : then.apply(g);
    }

    /** Goes on after the usage limit; only this call or Chris's "go on" in chat does. */
    private Result resume(WorkingSessions w, String tab) {
        boolean act = talk.conversation().switchOn(ConversationStore.KITT_ASSIST_ACTS);
        WorkingSessions.Sent sent = w.resume(tab, act);
        return sent.handed() ? Result.of(200, "resumed", true) : Result.error(409, sent.say());
    }

    /** Chris's tap. Confirm merges the PR once; Cancel merges nothing. */
    Result decide(long id, boolean confirm) {
        return withGate("approve", g -> confirm ? g.confirm(id) : g.cancel(id));
    }

    /**
     * The run state as the chat stream carries it (H-041), {@code working}: {@code {state: none|idle|busy|paused, busy,
     * paused, resets_at}}; null when working sessions are not wired.
     */
    Map<String, Object> working() {
        Supplier<Map<String, Object>> source = state;
        if (source == null) {
            return null;
        }
        Map<String, Object> st = source.get();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", st.get("state"));
        out.put("busy", "busy".equals(st.get("state")));
        out.put("paused", "paused".equals(st.get("state")));
        out.put("resets_at", st.get("resets_at"));
        return out;
    }
}
