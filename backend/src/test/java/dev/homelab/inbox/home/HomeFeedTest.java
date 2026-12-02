package dev.homelab.inbox.home;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.push.PushController;
import dev.homelab.inbox.push.PushStreams;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Home card's state on the overview stream (H-031): a {@code home} event at once and on every push of
 * {@link HomeController}, the Home Assistant websocket open only while someone listens, and the permission of client
 * {@code homelab}. Home Assistant is a fake, and so is the websocket ({@link HaEvents}).
 */
class HomeFeedTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    /** A websocket source that only counts: {@code changed} is the callback the real one runs when Home Assistant reports. */
    static class FakeEvents extends HaEvents {
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger stops = new AtomicInteger();
        boolean running;

        FakeEvents() {
            super(null, JSON, id -> true, () -> { });
        }

        @Override
        public synchronized void start() {
            running = true;
            starts.incrementAndGet();
        }

        @Override
        public synchronized void stop() {
            running = false;
            stops.incrementAndGet();
        }
    }

    final HomeServiceTest.FakeHa ha = new HomeServiceTest.FakeHa();
    final FakeEvents events = new FakeEvents();
    final AtomicReference<Runnable> reported = new AtomicReference<>();
    final Set<String> known = new java.util.HashSet<>(Set.of("kitt", "homelab", "discord"));
    final Set<String> off = new java.util.HashSet<>();
    HomeStore store;
    HomeController home;
    PushStreams streams;
    MockMvc mvc;

    @BeforeEach
    void setUp(@TempDir Path tmp) {
        ha.add("light.desk", "on", "{\"friendly_name\":\"Desk\",\"brightness\":128,\"supported_color_modes\":[\"rgb\"]}");
        store = new HomeStore(tmp, JSON);
        HomePolicy policy = new HomePolicy() {
            public boolean known(String c) {
                return known.contains(c);
            }

            public boolean homeControl(String c) {
                return known(c) && !off.contains(c) && store.switchOn(c);
            }
        };
        HomeService service = new HomeService(ha, store, policy, Clock.systemUTC());
        service.pick("homelab", "light.desk", true, true);
        home = new HomeController(service, JSON, onChange -> {
            reported.set(onChange);
            return events;
        });
        streams = new PushStreams(new ChangeBus(), new PushStreams.Logs() {
            public Map<String, Object> read(char kind, String id, long start) {
                return Map.of("lines", List.of(), "next", 0, "done", false);
            }

            public java.util.Optional<Map<String, Object>> detail(char kind, String id) {
                return java.util.Optional.empty();
            }
        }, List.of(new PushStreams.Page("overview", Set.of(ChangeBus.Kind.TASK), () -> Map.of("items", List.of(), "activity", "idle")),
                new PushStreams.Page("tasks", Set.of(), () -> Map.of()), new PushStreams.Page("jobs", Set.of(), () -> Map.of()),
                new PushStreams.Page("briefs", Set.of(), () -> Map.of())), home, JSON, 0);
        mvc = MockMvcBuilders.standaloneSetup(new PushController(streams, JSON), home).build();
    }

    @AfterEach
    void tearDown() {
        streams.close();
    }

    MvcResult overview() throws Exception {
        MvcResult r = mvc.perform(get("/api/stream/overview")).andExpect(request().asyncStarted()).andReturn();
        streams.drain();
        return r;
    }

    /** The data of every event of that name, in order. */
    static List<String> data(MvcResult r, String event) throws Exception {
        Matcher m = Pattern.compile("(?m)^event:" + event + "\\ndata:(.*)$").matcher(r.getResponse().getContentAsString());
        List<String> out = new java.util.ArrayList<>();
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    JsonNode stateBody() {
        return JSON.valueToTree(home.state("homelab").getBody());
    }

    @Test
    void aHomeEventComesAtOnceWithTheBodyOfTheStateEndpoint() throws Exception {
        MvcResult r = overview();
        List<String> homes = data(r, "home");
        assertThat(homes).hasSize(1);
        assertThat(JSON.readTree(homes.get(0))).isEqualTo(stateBody());
        assertThat(JSON.readTree(homes.get(0)).path("items").get(0).path("id").asString()).isEqualTo("light.desk");
        assertThat(data(r, "state")).hasSize(1);  // the live list is untouched
        assertThat(r.getResponse().getContentAsString().indexOf("event:home"))
                .isLessThan(r.getResponse().getContentAsString().indexOf("event:state"));
    }

    @Test
    void aChangeReportedByHomeAssistantSendsAnotherHomeEvent() throws Exception {
        MvcResult r = overview();
        ha.entities.set(0, new HomeAssistant.Entity("light.desk", "off", JSON.readTree("{\"friendly_name\":\"Desk\"}")));
        reported.get().run();  // what the websocket does on a state_changed of a ticked item
        streams.drain();
        List<String> homes = data(r, "home");
        assertThat(homes).hasSize(2);
        assertThat(JSON.readTree(homes.get(1)).path("lights_on").asInt()).isZero();
        reported.get().run();  // nothing changed: no event
        streams.drain();
        assertThat(data(r, "home")).hasSize(2);
    }

    @Test
    void anActionSendsAnotherHomeEvent() throws Exception {
        MvcResult r = overview();
        mvc.perform(post("/api/home/action").contentType(MediaType.APPLICATION_JSON)
                .content("{\"client\":\"homelab\",\"item\":\"light.desk\",\"action\":\"off\"}"));
        streams.drain();
        assertThat(data(r, "home")).hasSize(2);
        assertThat(ha.calls).hasSize(1);
    }

    @Test
    void theWebsocketIsOpenOnlyWhileSomeoneListens() throws Exception {
        assertThat(events.running).isFalse();
        MvcResult one = overview();
        MvcResult two = overview();
        assertThat(events.running).isTrue();
        one.getRequest().getAsyncContext().complete();
        assertThat(events.running).isTrue();
        // an /api/home/events listener counts too
        MvcResult plain = mvc.perform(get("/api/home/events").param("client", "kitt")).andExpect(request().asyncStarted()).andReturn();
        two.getRequest().getAsyncContext().complete();
        assertThat(events.running).isTrue();
        plain.getRequest().getAsyncContext().complete();
        assertThat(events.running).isFalse();
    }

    @Test
    void whenHomelabMayNotUseHomeTheStateStillComesAndTheHomeEventSaysSo() throws Exception {
        off.add("homelab");
        MvcResult r = overview();
        JsonNode body = JSON.readTree(data(r, "home").get(0));
        assertThat(body.path("home_control").asBoolean()).isFalse();
        assertThat(body.path("home_control_message").asString()).isEqualTo(HomeService.CONTROL_OFF);
        assertThat(data(r, "state")).hasSize(1);
    }

    @Test
    void anUnknownClientGetsTheErrorBodyAndNoListener() throws Exception {
        known.remove("homelab");
        MvcResult r = overview();
        assertThat(JSON.readTree(data(r, "home").get(0)).path("error").asString()).isEqualTo("unknown client");
        assertThat(data(r, "state")).hasSize(1);
        assertThat(events.running).isFalse();
    }

    @Test
    void theEventsEndpointKeepsItsStateEventsAndErrorOnAnUnknownClient() throws Exception {
        MvcResult ok = mvc.perform(get("/api/home/events").param("client", "kitt")).andExpect(request().asyncStarted()).andReturn();
        assertThat(data(ok, "state")).hasSize(1);
        MvcResult bad = mvc.perform(get("/api/home/events").param("client", "nobody")).andReturn();
        assertThat(bad.getResponse().getContentAsString()).contains("event:error");
    }
}
