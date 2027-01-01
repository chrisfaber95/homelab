package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.meal.DishMarks;
import dev.homelab.inbox.meal.PlanFlow;
import dev.homelab.inbox.own.OwnService;
import dev.homelab.inbox.read.Cron;
import dev.homelab.inbox.sessions.SessionControl;
import dev.homelab.inbox.sessions.Sessions;
import dev.homelab.inbox.stock.Stock;
import dev.homelab.inbox.work.WorkingSessions;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Which permission each of kitt's routes asks for, all in one table; a route that is not in it fails the test. */
class KittPermissionsTest {

    private static final String SESSION = "/api/sessions/01234567-89ab-cdef-0123-456789abcdef/";
    private static final String NONE = "";

    /** A call and the permission it takes; {@link #NONE} when the door asks for none. */
    private record Row(String permission, String method, String path, String body) {}

    private static final List<Row> TABLE = List.of(
            new Row(NONE, "GET", "/api/clients/kitt", null),
            new Row("read", "GET", "/api/health", null),
            new Row("read", "GET", "/api/conversation", null),
            new Row("ask", "POST", "/api/conversation", "{\"kind\":\"question\",\"text\":\"hi\"}"),
            new Row("start_task", "POST", "/api/conversation", "{\"kind\":\"task\",\"text\":\"do a thing\"}"),
            new Row("read", "GET", "/api/conversations", null),
            new Row("write", "POST", "/api/conversations/new", "{}"),
            new Row("read", "GET", "/api/conversations/3", null),
            new Row("read", "GET", "/api/work", null),
            new Row("ask", "POST", "/api/work/message", "{\"text\":\"hi\"}"),
            new Row("ask", "POST", "/api/work/interrupt", "{}"),
            new Row("ask", "POST", "/api/work/resume", "{}"),
            new Row("read", "GET", "/api/merges", null),
            new Row("approve", "POST", "/api/merges/3/confirm", "{}"),
            new Row("approve", "POST", "/api/merges/3/cancel", "{}"),
            new Row("read", "GET", "/api/idea", null),
            new Row("write", "POST", "/api/idea/stop", "{}"),
            new Row("read", "GET", "/api/logs", null),
            new Row("read", "GET", "/api/logs/t1", null),
            new Row("read", "GET", "/api/approvals", null),
            new Row("approve", "POST", "/api/approvals/" + DoorFixture.BID, "{\"decision\":\"approve\"}"),
            new Row("control_sessions", "POST", SESSION + "stop", "{}"),
            new Row("control_sessions", "POST", SESSION + "resume", "{}"),
            new Row("read", "GET", SESSION + "transcript", null),
            new Row("read", "GET", "/api/stock", null),
            new Row("read", "GET", "/api/meals/marks", null),
            new Row("write", "POST", "/api/meals/marks", "{\"name\":\"Soup\",\"mark\":\"none\"}"),
            new Row("read", "GET", "/api/meals/plan", null),
            new Row("run_job", "POST", "/api/meals/plan/now", "{}"),
            new Row("write", "POST", "/api/meals/plan/approve", "{}"),
            new Row("write", "POST", "/api/meals/plan/swap", "{\"day\":\"Tuesday\"}"),
            new Row("write", "POST", "/api/meals/shopping/tick", "{\"item\":\"1\",\"ticked\":true}"),
            new Row("read", "GET", "/api/announcements", null),
            new Row("read", "GET", "/api/announcements/state", null),
            new Row("write", "POST", "/api/announcements/own", "{\"text\":{\"en\":\"hi\"},\"channel\":\"kitt\"}"),
            new Row("write", "POST", "/api/announcements/settings", "{}"),
            new Row("read", "GET", "/api/greeting", null),
            new Row("read", "POST", "/api/offers", "{\"offer\":\"retry:1\"}"),
            new Row("read", "GET", "/api/own", null),
            new Row("read", "GET", "/api/own/limit", null),
            new Row("write", "POST", "/api/own/limit/check", "{}"),
            new Row("write", "POST", "/api/own/setup", "{}"),
            new Row("read", "GET", "/api/kitt/acts-on-its-own", null),
            new Row("read", "GET", "/api/kitt/own-setup", null),
            new Row("read", "GET", "/api/jobs", null),
            new Row("run_job", "POST", "/api/jobs/news/run", "{}"),
            new Row("run_job", "POST", "/api/jobs/news/pause", "{}"),
            new Row("run_job", "POST", "/api/jobs/news/resume", "{}"));

    DoorFixture f;
    KittDoor door;

    @BeforeEach
    void wireEverything() throws Exception {
        f = new DoorFixture();
        f.reset(KittDoorTest.clients(List.of()));
        f.jobs.jobs.put("news", new Ports.JobInfo("news", null, "digest", "", "0 7 * * *", "local", "page", false,
                new Cron("0 7 * * *")));
        door = new KittDoor(new KittIdentity(f.owner, f.peers), new KittAccess(f.store, f.clients), f.talk(f.chat), f.box(),
                null, DoorFixture.JSON);
        door.attachSessions(mock(ConversationSessions.class));
        door.attachSessions(mock(Sessions.class));
        door.attachControl(mock(SessionControl.class, RETURNS_DEEP_STUBS));
        door.attachWork(mock(WorkingSessions.class, RETURNS_DEEP_STUBS));
        door.attachIdeaControl(mock(IdeaControl.class));
        door.attachStock(mock(Stock.class));
        door.attachMeals(mock(DishMarks.class));
        door.attachPlan(mock(PlanFlow.class));
        door.attachAnnouncer(mock(Announcer.class, RETURNS_DEEP_STUBS));
        door.attachOwn(mock(OwnService.class, RETURNS_DEEP_STUBS));
    }

    private Result answer(Row row) {
        byte[] body = row.body() == null ? new byte[0] : row.body().getBytes(StandardCharsets.UTF_8);
        return door.handle(new Req(row.method(), row.path(), Map.of(),
                Map.of("X-Homelab-Client", "kitt", "Tailscale-User-Login", DoorFixture.OWNER), body, "127.0.0.1", 1, 2))
                .orElseThrow();
    }

    private static String refusal(String permission) {
        return permission.equals("approve") ? "approvals from kitt are off" : "kitt may not " + permission.replace('_', ' ');
    }

    @Test
    void everyRouteAsksForItsOwnPermission() {
        for (Row row : TABLE) {
            Result r = answer(row);
            if (row.permission().equals(NONE)) {
                assertThat(r.status()).as(row.toString()).isEqualTo(200);
            } else {
                assertThat(r.status()).as(row.toString()).isEqualTo(403);
                assertThat(r.error()).as(row.toString()).contains(refusal(row.permission()));
            }
        }
    }

    @Test
    void withOnlyThatPermissionTheCallIsNotRefused() {
        for (Row row : TABLE) {
            f.setClients(KittDoorTest.clients(row.permission().equals(NONE) ? List.of() : List.of(row.permission())));
            assertThat(answer(row).status()).as(row.toString()).isNotEqualTo(403);
        }
    }

    @Test
    void openingABriefFromAnOfferTakesApproveToo() {
        f.setClients(KittDoorTest.clients(List.of("read")));
        Result r = answer(new Row("read", "POST", "/api/offers", "{\"offer\":\"open_it:H-016\"}"));
        assertThat(r.error()).isEqualTo(refusal("approve"));
    }

    /** The home calls ask the home service, which has its own rule per client ({@link KittHomeDoorTest}). */
    @Test
    void theTableHasEveryRoute() {
        assertThat(door.routes()).allSatisfy(route -> assertThat(route.path().startsWith("/api/home/")
                || TABLE.stream().anyMatch(row -> route.match(row.method(), row.path()).isPresent())).as(route.path()).isTrue());
    }
}
