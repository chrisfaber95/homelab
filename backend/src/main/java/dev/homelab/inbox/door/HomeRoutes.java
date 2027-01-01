package dev.homelab.inbox.door;

import dev.homelab.inbox.home.HomeService;
import java.util.List;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/**
 * Home through the door (H-019, H-032). Every call is made as client {@code kitt}: a {@code client} in the query or body is
 * ignored. The home service decides: state is returned with the switch off (marked {@code home_control: false}), an action
 * is refused then, and an action on an unticked item is refused and logged as from kitt. The ticks are the home service's
 * own stored choice, the one the homelab page uses.
 */
class HomeRoutes implements DoorArea {

    private static final String CLIENT = KittAccess.CLIENT;

    /** Null without a home service: these calls are not answered then. */
    private final HomeService home;

    HomeRoutes(HomeService home) {
        this.home = home;
    }

    @Override
    public List<Route<Call.Handler>> routes() {
        return List.of(
                Route.get("/api/home/state", c -> ask(h -> h.state(CLIENT))),
                Route.get("/api/home/items", c -> ask(h -> h.items(CLIENT))),
                Route.post("/api/home/pick", c -> ask(h -> h.pick(CLIENT, c.text("item"), flag(c.body(), "shown"),
                        flag(c.body(), "card")))),
                Route.post("/api/home/action", c -> ask(h -> h.act(CLIENT, c.text("item"), c.text("action"), c.body()))));
    }

    private static boolean flag(JsonNode body, String key) {
        return body.path(key).asBoolean(false);
    }

    private Result ask(Function<HomeService, HomeService.Result> call) {
        if (home == null) {
            return null;
        }
        HomeService.Result r = call.apply(home);
        return new Result(r.status(), r.body());
    }
}
