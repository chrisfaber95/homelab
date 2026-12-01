package dev.homelab.inbox.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.homelab.inbox.frontdoor.Csrf;
import dev.homelab.inbox.frontdoor.FrontDoorFilter;
import dev.homelab.inbox.frontdoor.TailnetAccess;
import dev.homelab.inbox.frontdoor.Tailscale;
import dev.homelab.inbox.push.ChangeBus.Kind;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

/**
 * The push streams (H-031): the current state on connect, a change pushed from the point where it is written, a log that
 * resumes without gaps or duplicates, the keep-alive, and a stream refused to a caller who may not open the page.
 */
class PushStreamsTest {

    static final String OWNER = "chris@example.com";
    static final String PHONE = "100.64.0.9";
    static final String STRANGER = "192.168.1.50";

    final JsonMapper json = JsonMapper.builder().build();
    final ChangeBus bus = new ChangeBus();
    /** The log of task 12: one JSON object per line, as the log file has them. */
    final List<String> log = new CopyOnWriteArrayList<>();
    volatile boolean taskDone;
    final AtomicInteger tasksRead = new AtomicInteger();
    volatile String tasksState = "one";
    PushStreams streams;
    MockMvc mvc;

    @BeforeEach
    void setUp() throws IOException {
        PushStreams.Logs logs = new PushStreams.Logs() {
            @Override
            public Map<String, Object> read(char kind, String id, long start) {
                int from = (int) Math.min(start, log.size());
                int to = Math.min(log.size(), from + 2);  // small chunks: the stream must keep reading until it is level
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("lines", new ArrayList<Object>(log.subList(from, to)));
                m.put("next", to);
                m.put("done", taskDone && to == log.size());
                return m;
            }

            @Override
            public Optional<Map<String, Object>> detail(char kind, String id) {
                return Optional.of(Map.of("id", Long.parseLong(id), "status", "done"));
            }
        };
        List<PushStreams.Page> pages = List.of(
                new PushStreams.Page("overview", Set.of(Kind.TASK), () -> Map.of("items", List.of(), "activity", "idle")),
                new PushStreams.Page("tasks", Set.of(Kind.TASK), () -> {
                    tasksRead.incrementAndGet();
                    return Map.of("queue", tasksState);
                }),
                new PushStreams.Page("jobs", Set.of(Kind.DRAFT), () -> Map.of("drafts", 0)),
                new PushStreams.Page("briefs", Set.of(Kind.BRIEF), () -> Map.of("briefs", 0)));
        streams = new PushStreams(bus, logs, pages, json, 0);

        Tailscale tailscale = new Tailscale() {
            @Override
            public String status() throws IOException {
                throw new IOException("no tailscale in tests");
            }

            @Override
            public String whois(String ip) throws IOException {
                if (ip.equals(PHONE)) {
                    return "{\"UserProfile\": {\"LoginName\": \"" + OWNER + "\"}, \"Node\": {\"ComputedName\": \"phone\"}}";
                }
                return "{\"UserProfile\": {\"LoginName\": \"someone@else.example\"}, \"Node\": {\"ComputedName\": \"x\"}}";
            }
        };
        TailnetAccess access = new TailnetAccess(tailscale, json, System::nanoTime, false);
        access.setIdentity(OWNER, Set.of("100.85.70.34"));
        Csrf csrf = new Csrf(Files.createTempDirectory("push-csrf").resolve("secret"));
        mvc = MockMvcBuilders.standaloneSetup(new PushController(streams, json))
                .addFilters(new FrontDoorFilter(access, csrf, json)).build();
    }

    @AfterEach
    void tearDown() {
        streams.close();
    }

    MvcResult open(String path, String lastEventId, String from) throws Exception {
        var req = get(path).with(r -> {
            r.setRemoteAddr(from);
            return r;
        });
        if (lastEventId != null) {
            req = req.header("Last-Event-ID", lastEventId);
        }
        MvcResult result = mvc.perform(req).andExpect(request().asyncStarted()).andReturn();
        streams.drain();
        return result;
    }

    MvcResult open(String path) throws Exception {
        return open(path, null, PHONE);
    }

    static String body(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString();
    }

    static List<String> ids(String sse) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("(?m)^id:(.*)$").matcher(sse);
        while (m.find()) {
            out.add(m.group(1).strip());
        }
        return out;
    }

    List<String> linesIn(String sse) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("(?m)^data:(\\{\"lines\".*)$").matcher(sse);
        while (m.find()) {
            json.readTree(m.group(1)).get("lines").forEach(n -> out.add(n.asString()));
        }
        return out;
    }

    // ---- current state on connect ----------------------------------------------------------------------------------

    @Test
    void everyPageStreamSendsTheCurrentStateOnConnect() throws Exception {
        for (String page : List.of("overview", "tasks", "jobs", "briefs")) {
            String sse = body(open("/api/stream/" + page));
            assertThat(sse).as(page).contains("event:state").contains("data:{");
        }
        assertThat(body(open("/api/stream/tasks"))).contains("data:{\"queue\":\"one\"}");
    }

    @Test
    void aPageOpenedAfterAChangeShowsIt() throws Exception {
        tasksState = "two";
        bus.publish(Kind.TASK, 5);  // nobody listens yet
        assertThat(body(open("/api/stream/tasks"))).contains("data:{\"queue\":\"two\"}");
    }

    @Test
    void aChangeIsPushedOnceAndAnUnchangedStateIsNot() throws Exception {
        MvcResult tasks = open("/api/stream/tasks");
        MvcResult other = open("/api/stream/tasks");
        tasksState = "two";
        bus.publish(Kind.TASK, 5);
        streams.drain();
        bus.publish(Kind.TASK, 6);  // the data is the same again: no second event
        streams.drain();
        for (MvcResult r : List.of(tasks, other)) {
            assertThat(body(r).split("event:state", -1)).hasSize(3);  // "one" and "two"
            assertThat(body(r)).endsWith("data:{\"queue\":\"two\"}\n\n");
        }
    }

    @Test
    void aChangeOfAnotherKindDoesNotReadThePage() throws Exception {
        open("/api/stream/tasks");
        int before = tasksRead.get();
        bus.publish(Kind.BRIEF, "H-031");
        streams.drain();
        assertThat(tasksRead.get()).isEqualTo(before);
    }

    // ---- the log: resume without gaps or duplicates --------------------------------------------------------------------

    @Test
    void theLogSendsEveryLineOnceAcrossAReconnect() throws Exception {
        for (int i = 1; i <= 5; i++) {
            log.add("line " + i);
        }
        MvcResult first = open("/api/stream/log/t12");
        assertThat(linesIn(body(first))).containsExactly("line 1", "line 2", "line 3", "line 4", "line 5");
        List<String> ids = ids(body(first));
        assertThat(ids.get(ids.size() - 1)).isEqualTo("5");

        // the connection drops; lines are written while the client is away
        for (int i = 6; i <= 8; i++) {
            log.add("line " + i);
        }
        MvcResult second = open("/api/stream/log/t12", "5", PHONE);
        assertThat(linesIn(body(second))).containsExactly("line 6", "line 7", "line 8");

        // a line written while the second stream is open arrives on it, once
        log.add("line 9");
        bus.publish(Kind.LOG, "t12");
        streams.drain();
        bus.publish(Kind.LOG, "t12");  // a second signal for the same line must not repeat it
        streams.drain();
        assertThat(linesIn(body(second))).containsExactly("line 6", "line 7", "line 8", "line 9");
        assertThat(ids(body(second)).get(ids(body(second)).size() - 1)).isEqualTo("9");
    }

    @Test
    void theLogResumesFromTheQueryWhenTheClientCannotSetTheHeader() throws Exception {
        log.addAll(List.of("a", "b", "c"));
        MvcResult r = open("/api/stream/log/t12?from=2", null, PHONE);
        assertThat(linesIn(body(r))).containsExactly("c");
    }

    @Test
    void theLogEndsWithTheFinalStateWhenTheTaskFinishes() throws Exception {
        log.add("working");
        MvcResult r = open("/api/stream/log/t12");
        assertThat(body(r)).doesNotContain("event:done");
        log.add("finished");
        taskDone = true;
        bus.publish(Kind.TASK, 12);
        streams.drain();
        String sse = body(r);
        assertThat(linesIn(sse)).containsExactly("working", "finished");
        assertThat(sse).contains("event:done").contains("\"done\":true").contains("\"status\":\"done\"");
    }

    @Test
    void aFinishedTaskOpenedAfterwardsGetsTheWholeLogAndTheFinalState() throws Exception {
        log.addAll(List.of("a", "b", "c"));
        taskDone = true;
        String sse = body(open("/api/stream/log/t12"));
        assertThat(linesIn(sse)).containsExactly("a", "b", "c");
        assertThat(sse).contains("event:done");
        // and a reconnect after the last line only gets the final state, no line twice
        String again = body(open("/api/stream/log/t12", "3", PHONE));
        assertThat(linesIn(again)).isEmpty();
        assertThat(again).contains("event:done");
    }

    @Test
    void aLogStreamOnlyFollowsItsOwnKey() throws Exception {
        MvcResult r = open("/api/stream/log/t12");
        log.add("x");
        bus.publish(Kind.LOG, "t99");
        streams.drain();
        assertThat(linesIn(body(r))).isEmpty();
        bus.publish(Kind.LOG, "t12");
        streams.drain();
        assertThat(linesIn(body(r))).containsExactly("x");
    }

    @Test
    void badLogRequestsAreRefusedInTheErrorShape() throws Exception {
        mvc.perform(get("/api/stream/log/forge").with(r -> {
            r.setRemoteAddr(PHONE);
            return r;
        })).andExpect(status().isNotFound());
        mvc.perform(get("/api/stream/log/t12").header("Last-Event-ID", "abc").with(r -> {
            r.setRemoteAddr(PHONE);
            return r;
        })).andExpect(status().isBadRequest());
    }

    // ---- keep-alive -------------------------------------------------------------------------------------------------

    @Test
    void theKeepAliveCommentGoesDownEveryStream() throws Exception {
        MvcResult page = open("/api/stream/overview");
        MvcResult logStream = open("/api/stream/log/t12");
        streams.keepAlive();
        streams.drain();
        assertThat(body(page)).contains(":keep-alive");
        assertThat(body(logStream)).contains(":keep-alive");
    }

    // ---- access -----------------------------------------------------------------------------------------------------

    @Test
    void everyStreamIsRefusedToACallerWhoMayNotOpenThePage() throws Exception {
        for (String path : List.of("/api/stream/log/t12", "/api/stream/overview", "/api/stream/tasks",
                "/api/stream/jobs", "/api/stream/briefs")) {
            MvcResult r = mvc.perform(get(path).with(req -> {
                req.setRemoteAddr(STRANGER);
                return req;
            })).andExpect(status().isForbidden()).andReturn();
            assertThat(r.getResponse().getContentAsString()).as(path).contains("Only from your own devices on the tailnet.");
            assertThat(r.getResponse().getContentType()).as(path).doesNotContain("event-stream");
        }
        assertThat(tasksRead.get()).isZero();  // nothing was read for them
    }
}
