package dev.homelab.inbox.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.homelab.inbox.push.ChangeBus.Kind;
import dev.homelab.inbox.push.ItemStreams.View;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

/** The streams of one job, draft or run, and of Research: the state at once, each change once, and an end when it is gone. */
class ItemStreamsTest {

    /** The data by view and key; a missing entry is an unknown item. */
    final Map<String, Object> items = new ConcurrentHashMap<>(Map.of(
            "job/morning-news", "on", "draft/7", "drafting", "run/3", "queued", "research/", "none"));
    volatile boolean broken;
    final ChangeBus bus = new ChangeBus();
    final ItemStreams streams = new ItemStreams(bus, Map.of(
            "job", new View(Set.of(Kind.JOB, Kind.RUN), read("job")), "draft", new View(Set.of(Kind.DRAFT), read("draft")),
            "run", new View(Set.of(Kind.RUN, Kind.TASK), read("run")), "research", new View(Set.of(Kind.RUN), read("research"))),
            JsonMapper.builder().build(), 0);
    final MockMvc mvc = MockMvcBuilders.standaloneSetup(new ItemStreamController(streams)).build();

    private Function<String, Optional<Map<String, Object>>> read(String view) {
        return key -> {
            if (broken) {
                throw new IllegalStateException("the database is away");
            }
            return Optional.ofNullable(items.get(view + "/" + key)).map(s -> Map.of("status", s));
        };
    }

    @AfterEach
    void close() {
        streams.close();
    }

    private MvcResult open(String path) throws Exception {
        MvcResult r = mvc.perform(get("/api/stream/" + path)).andExpect(request().asyncStarted()).andReturn();
        streams.drain();
        return r;
    }

    private static String body(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString();
    }

    private void change(String item, String state, Kind kind, Object key) {
        items.put(item, state);
        bus.publish(kind, key);
        streams.drain();
    }

    @Test
    void everyItemSendsItsCurrentStateOnConnect() throws Exception {
        for (String path : List.of("job/morning-news", "draft/7", "run/3", "research")) {
            assertThat(body(open(path))).as(path).startsWith("event:state\ndata:{\"status\":");
        }
    }

    @Test
    void aChangeReachesEveryoneWhoHasTheItemOpenOnce() throws Exception {
        MvcResult one = open("draft/7");
        MvcResult two = open("draft/7");
        change("draft/7", "ready", Kind.DRAFT, 7);
        change("draft/7", "ready", Kind.DRAFT, 7); // the same data: nothing to send
        for (MvcResult r : List.of(one, two)) {
            assertThat(body(r)).isEqualTo("event:state\ndata:{\"status\":\"drafting\"}\n\nevent:state\ndata:{\"status\":\"ready\"}\n\n");
        }
    }

    @Test
    void aChangeOfAnotherItemSendsNothing() throws Exception {
        MvcResult r = open("run/3");
        change("run/4", "running", Kind.RUN, 4);
        change("draft/7", "ready", Kind.DRAFT, 7);
        assertThat(body(r)).containsOnlyOnce("event:state");
    }

    @Test
    void aDeletedJobEndsItsStream() throws Exception {
        MvcResult r = open("job/morning-news");
        items.remove("job/morning-news");
        bus.publish(Kind.JOB, "morning-news");
        streams.drain();
        assertThat(body(r)).endsWith("event:gone\ndata:{}\n\n");
        assertThat(r.getAsyncResult(1000)).isNull(); // completed
    }

    @Test
    void anUnknownItemIsA404AndOpensNothing() throws Exception {
        for (String path : List.of("job/no-such-job", "draft/99", "run/99")) {
            MvcResult r = mvc.perform(get("/api/stream/" + path)).andExpect(status().isNotFound()).andReturn();
            assertThat(body(r)).as(path).isEqualTo("{\"error\":\"Not found.\"}");
        }
        assertThat(streams.openItems()).isZero();
    }

    @Test
    void aFailedReadKeepsTheStreamAndTheNextChangeIsSent() throws Exception {
        MvcResult r = open("run/3");
        broken = true;
        change("run/3", "running", Kind.RUN, 3);
        assertThat(body(r)).containsOnlyOnce("event:state");
        broken = false;
        change("run/3", "ok", Kind.TASK, 12);
        assertThat(body(r)).endsWith("data:{\"status\":\"ok\"}\n\n");
    }

    @Test
    void theKeepAliveGoesDownEveryStream() throws Exception {
        MvcResult r = open("research");
        streams.keepAlive();
        streams.drain();
        assertThat(body(r)).contains(":keep-alive");
    }
}
