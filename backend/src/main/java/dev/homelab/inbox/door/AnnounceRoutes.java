package dev.homelab.inbox.door;

import dev.homelab.inbox.announce.Announcer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** What kitt says by itself (H-035): announcements, their settings, the greeting and the one-tap offers. */
class AnnounceRoutes implements DoorArea {

    private final KittAccess access;
    private final ChatActions chat;
    private volatile Announcer announcer;

    AnnounceRoutes(KittAccess access, ChatActions chat) {
        this.access = access;
        this.chat = chat;
    }

    void attach(Announcer a) {
        this.announcer = a;
    }

    @Override
    public List<Route<Call.Handler>> routes() {
        return List.of(
                Route.get("/api/announcements", wired("read", (a, c) -> new Result(200, a.snapshot()))),
                Route.get("/api/announcements/state", wired("read", (a, c) -> new Result(200, a.rulesNow()))),
                Route.post("/api/announcements/own", wired("write", AnnounceRoutes::own)),
                Route.post("/api/announcements/settings", wired("write", AnnounceRoutes::settings)),
                Route.get("/api/greeting",
                        wired("read", (a, c) -> new Result(200, a.greeting(c.query().get("language"))))),
                Route.post("/api/offers", wired("read", this::offer)));
    }

    private interface Answer {
        Result give(Announcer announcer, Call call);
    }

    private Call.Handler wired(String action, Answer answer) {
        return call -> {
            Announcer a = announcer;
            if (a == null) {
                return null;
            }
            Result refused = access.need(action);
            return refused != null ? refused : answer.give(a, call);
        };
    }

    /** An announcement of kitt's own work, on the channel it asks for. */
    private static Result own(Announcer announcer, Call call) {
        JsonNode body = call.body();
        Map<String, String> text = new LinkedHashMap<>();
        body.path("text").properties().forEach(e -> text.put(e.getKey(), e.getValue().asString("")));
        String channel = call.text("channel");
        if (text.values().stream().allMatch(String::isBlank) || !("kitt".equals(channel) || "discord".equals(channel))) {
            return Result.error(400, "give text {en, nl} and a channel: kitt or discord");
        }
        List<Map<String, Object>> offers = new ArrayList<>();
        body.path("offers").forEach(o -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", o.path("id").asString(""));
            m.put("label", o.path("label").asString(""));
            offers.add(m);
        });
        return new Result(200, new LinkedHashMap<>(announcer.deliverOwn(text, body.path("spoken").asBoolean(false), channel,
                offers, call.text("entry"), body.path("test").asBoolean(false))));
    }

    private static Result settings(Announcer announcer, Call call) {
        JsonNode body = call.body();
        var s = announcer.settings();
        if (body.has("quiet") && !s.setQuiet(call.text("quiet"))) {
            return Result.error(400, "quiet is 1h, tomorrow or off");
        }
        if ((body.has("quiet_start") || body.has("quiet_end")) && !s.setQuietHours(call.text("quiet_start"), call.text("quiet_end"))) {
            return Result.error(400, "quiet_start and quiet_end are both needed, as HH:mm");
        }
        if (body.has("briefing_time") && !s.setBriefingTime(call.text("briefing_time"))) {
            return Result.error(400, "briefing_time is HH:mm");
        }
        if (body.has("language") && !s.setLanguage(call.text("language"))) {
            return Result.error(400, "language is auto, en or nl");
        }
        if (body.has("heard")) {
            s.setHeard(call.text("heard"));
        }
        return new Result(200, new LinkedHashMap<>(s.state()));
    }

    /** A tap on an offer; opening something for approval takes that permission too. */
    private Result offer(Announcer announcer, Call call) {
        String offer = call.text("offer");
        Result refused = offer != null && offer.startsWith("open_it:") ? access.need("approve") : null;
        if (refused != null) {
            return refused;
        }
        Announcer.Outcome out = announcer.offer(call.text("announcement"), offer, call.text("confirm"), call.text("answer"),
                new ChatOffers(chat));
        return new Result(out.status(), new LinkedHashMap<>(out.body()));
    }

    /** What an offer may do, as kitt. */
    private record ChatOffers(ChatActions chat) implements Announcer.OfferPorts {

        @Override
        public Announcer.Outcome retry(long task) {
            return outcome(chat.retryTask(KittAccess.CLIENT, task));
        }

        @Override
        public Announcer.Outcome startTask(String text) {
            return outcome(chat.startTask(KittAccess.CLIENT, "auto", text));
        }

        private static Announcer.Outcome outcome(Result r) {
            return new Announcer.Outcome(r.status(), r.body());
        }
    }
}
