package dev.homelab.inbox.door;

import dev.homelab.inbox.sessions.SessionControl;
import dev.homelab.inbox.sessions.Sessions;
import java.util.List;
import java.util.Optional;

/** The Claude sessions on the box (H-040): their list for the stream, a transcript, and stop and resume for Chris. */
class SessionRoutes implements DoorArea {

    private static final String ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    private final Route<Call.Handler> control =
            Route.post("/api/sessions/{id}/{action}", this::control, ID, "stop|resume");
    private final KittAccess access;
    private volatile Sessions sessions;
    private volatile SessionControl controls;

    SessionRoutes(KittAccess access) {
        this.access = access;
    }

    void attach(Sessions s) {
        this.sessions = s;
    }

    void attach(SessionControl c) {
        this.controls = c;
    }

    @Override
    public List<Route<Call.Handler>> routes() {
        return List.of(control, Route.get("/api/sessions/{id}/transcript", c -> transcript(c.part(0)), ID));
    }

    Sessions sessionsOrNull() {
        return sessions;
    }

    /** {@code sessions}: the stream's snapshot body, in the shape every session has (docs/kitt-sessions.md). */
    Result list() {
        return access.with("read", () -> Result.of(200, "sessions", sessions.list()).body());
    }

    /** A stop or resume that did not come from Chris's app is refused by the door; it still gets its audit line. */
    void auditRefused(Req req) {
        SessionControl c = controls;
        Optional<List<String>> asked = control.match(req.method(), req.path());
        if (c != null && asked.isPresent()) {
            act(c, null, asked.get(), null);
        }
    }

    /** Chris, from the Sessions tab. */
    private Result control(Call call) {
        SessionControl c = controls;
        if (c == null) {
            return null;
        }
        Result r = access.need("control_sessions");
        if (r != null) {
            return r;
        }
        SessionControl.Reply reply = act(c, SessionControl.Caller.CHRIS, call.parts(), call.text("prompt"));
        return new Result(reply.status(), reply.body());
    }

    private static SessionControl.Reply act(SessionControl c, SessionControl.Caller caller, List<String> asked, String prompt) {
        return asked.get(1).equals("stop") ? c.stop(caller, asked.get(0), null) : c.resume(caller, asked.get(0), prompt);
    }

    private Result transcript(String id) {
        if (sessions == null) {
            return null;
        }
        Result r = access.need("read");
        if (r != null) {
            return r;
        }
        return sessions.transcript(id).map(e -> Result.of(200, "session", id, "entries", e))
                .orElseGet(() -> Result.error(404, "no transcript for that session"));
    }
}
