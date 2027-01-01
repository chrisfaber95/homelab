package dev.homelab.inbox.door;

import dev.homelab.inbox.own.OwnService;
import dev.homelab.inbox.own.OwnSettings;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/**
 * Kitt's own actions (H-036): the switch "Kitt acts on its own", the setup (presence entities and what "after dark" means)
 * and the usage limit. The switch is read live on every call and cannot be set here: only the homelab page turns it on.
 */
class OwnRoutes implements DoorArea {

    private final KittAccess access;
    private volatile OwnService own;

    OwnRoutes(KittAccess access) {
        this.access = access;
    }

    void attach(OwnService o) {
        this.own = o;
    }

    @Override
    public List<Route<Call.Handler>> routes() {
        return List.of(
                Route.get("/api/own", c -> with("read", OwnService::state)),
                Route.get("/api/own/limit", c -> with("read", OwnService::limit)),
                // one tiny Claude call to find out
                Route.post("/api/own/limit/check", c -> with("write", OwnService::checkLimit)),
                Route.post("/api/own/setup", c -> own == null ? null : setUp(own, c.body())),
                Route.get("/api/kitt/acts-on-its-own", c -> with("read", o -> Map.of("enabled", o.settings().enabled()))),
                Route.get("/api/kitt/own-setup", c -> with("read", o -> setup(o.settings()))));
    }

    private Result with(String action, Function<OwnService, Map<String, Object>> body) {
        OwnService o = own;
        return o == null ? null : access.with(action, () -> body.apply(o));
    }

    private static Map<String, Object> setup(OwnSettings s) {
        Map<String, Object> dark = new LinkedHashMap<>();
        dark.put("mode", s.darkMode());
        dark.put("time", s.darkTime().toString());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("presence_entities", s.presenceEntities());
        m.put("after_dark", s.setupDone() ? dark : null);
        return m;
    }

    private Result setUp(OwnService o, JsonNode body) {
        Result r = access.need("write");
        if (r != null) {
            return r;
        }
        if (body.has("enabled") || body.has("switch")) {
            return Result.error(403, "the switch \"Kitt acts on its own\" is turned on and off on the homelab page only");
        }
        try {
            return new Result(200, o.apply(body));
        } catch (OwnSettings.Invalid e) {
            return Result.error(400, e.getMessage());
        }
    }
}
