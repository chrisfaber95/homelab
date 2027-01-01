package dev.homelab.inbox.door;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** The idea run in kitt (H-038): the running one or the last that ended, and its stop. */
class IdeaRoutes implements DoorArea {

    private final KittAccess access;
    private volatile IdeaControl ideas;

    IdeaRoutes(KittAccess access) {
        this.access = access;
    }

    void attach(IdeaControl c) {
        this.ideas = c;
    }

    @Override
    public List<Route<Call.Handler>> routes() {
        return List.of(
                Route.get("/api/idea", c -> withIdeas("read", IdeaControl::state)),
                Route.post("/api/idea/stop", c -> withIdeas("write", IdeaControl::stop)));
    }

    /** The answer of {@code GET /api/idea} as the chat stream carries it, {@code idea}; null when idea runs are not wired. */
    Map<String, Object> state() {
        IdeaControl c = ideas;
        return c == null ? null : c.state();
    }

    private Result withIdeas(String action, Function<IdeaControl, Map<String, Object>> then) {
        Result r = access.need(action);
        if (r != null) {
            return r;
        }
        IdeaControl c = ideas;
        return c == null ? Result.error(503, "idea runs are not wired") : new Result(200, then.apply(c));
    }
}
