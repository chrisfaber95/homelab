package dev.homelab.inbox.home;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.homelab.inbox.home.HomeAssistant.Entity;
import dev.homelab.inbox.home.HomeIntent.Kind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The recorded test phrases of the home chat intent (H-019): English and Dutch commands that must produce the right Home
 * Assistant call, ambiguous ones that must ask, and questions that only mention the home and must change nothing.
 *
 * <p>{@link #recordedPhrasesDoTheRightThing} replays what the local model answered when the set was recorded through the
 * validation and the real {@link HomeService}, against a fake Home Assistant. {@link #theLocalModelPassesThePhrases}
 * asks the real local model; it runs only with {@code HOME_INTENT_LIVE=1} (and Ollama up), prints the delay per message and,
 * with {@code HOME_INTENT_RECORD=<file>}, rewrites the recorded answers in that file.
 */
class HomeIntentPhrasesTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final Path FIXTURE = Path.of("src/test/resources/home/intent-phrases.json");

    static class FakeHa implements HomeAssistant {
        final List<Entity> entities = new ArrayList<>();
        final List<JsonNode> calls = new ArrayList<>();

        @Override
        public List<Entity> states() {
            return entities;
        }

        @Override
        public Map<String, String> areas() {
            return Map.of();
        }

        @Override
        public void call(String domain, String service, Map<String, Object> data) {
            ObjectNode n = JSON.createObjectNode();
            n.put("call", domain + "." + service);
            n.set("data", JSON.valueToTree(data));
            calls.add(n);
        }
    }

    record Run(HomeIntent intent, FakeHa ha, HomeStore store) {}

    Run build(Path dir, JsonNode items, LocalModel model) {
        FakeHa ha = new FakeHa();
        HomeStore store = new HomeStore(dir, JSON);
        for (JsonNode i : items) {
            ObjectNode attrs = (ObjectNode) i.get("attrs").deepCopy();
            attrs.put("friendly_name", i.get("name").asString());
            ha.entities.add(new Entity(i.get("id").asString(), i.get("state").asString(), attrs));
            store.setPick(i.get("id").asString(), new HomeStore.Pick(true, false));
        }
        HomePolicy policy = new HomePolicy() {
            public boolean known(String c) {
                return Set.of("kitt", "homelab", "discord").contains(c);
            }

            public boolean homeControl(String c) {
                return known(c);
            }
        };
        HomeService service = new HomeService(ha, store, policy, Clock.systemUTC());
        return new Run(new HomeIntent(service, model), ha, store);
    }

    /** Checks one phrase's outcome against its expectation; returns an empty string when it holds. */
    static String check(JsonNode phrase, HomeIntent.Outcome o, FakeHa ha) {
        JsonNode expect = phrase.get("expect");
        String kind = expect.get("kind").asString();
        String text = phrase.get("text").asString();
        switch (kind) {
            case "act" -> {
                if (o.kind() != Kind.DONE || ha.calls.size() != 1) {
                    return text + ": expected one action, got " + o + " with " + ha.calls;
                }
                JsonNode got = ha.calls.get(0);
                if (!got.get("call").asString().equals(expect.get("call").asString())) {
                    return text + ": expected " + expect.get("call") + ", got " + got;
                }
                for (var e : expect.get("data").properties()) {
                    if (!got.get("data").path(e.getKey()).equals(e.getValue())) {
                        return text + ": expected " + e.getKey() + "=" + e.getValue() + ", got " + got;
                    }
                }
            }
            case "ask" -> {
                if (o.kind() != Kind.ASK || !ha.calls.isEmpty() || !o.reply().contains("Nothing was changed")) {
                    return text + ": expected a question and no change, got " + o + " with " + ha.calls;
                }
            }
            default -> {
                if (o.kind() != Kind.NOT_HOME || !ha.calls.isEmpty()) {
                    return text + ": expected no home command, got " + o + " with " + ha.calls;
                }
            }
        }
        return "";
    }

    @Test
    void recordedPhrasesDoTheRightThing(@TempDir Path tmp) throws Exception {
        JsonNode fixture = JSON.readTree(Files.readString(FIXTURE));
        List<String> failures = new ArrayList<>();
        int n = 0;
        for (JsonNode p : fixture.get("phrases")) {
            assertThat(p.get("model").isNull()).as("recorded answer for %s", p.get("text")).isFalse();
            String recorded = p.get("model").asString();
            Run run = build(tmp.resolve("p" + n++), fixture.get("sets").get(p.get("set").asString()), (s, u) -> recorded);
            String bad = check(p, run.intent().interpret("kitt", p.get("text").asString()), run.ha());
            if (!bad.isEmpty()) {
                failures.add(bad);
            }
        }
        assertThat(failures).isEmpty();
        assertThat(n).isGreaterThanOrEqualTo(30);
    }

    @Test
    void theSetCoversEnglishDutchAskAndQuestions() throws Exception {
        JsonNode fixture = JSON.readTree(Files.readString(FIXTURE));
        Map<String, Integer> kinds = new HashMap<>();
        for (JsonNode p : fixture.get("phrases")) {
            kinds.merge(p.get("expect").get("kind").asString(), 1, Integer::sum);
        }
        assertThat(kinds).containsKeys("act", "ask", "none");
        String all = fixture.get("phrases").toString();
        assertThat(all).contains("lights red", "movie scene", "lampen rood", "why did the lights brief get parked?");
    }

    /** Only the real local model; slow on the laptop, so opt in. */
    @Test
    void theLocalModelPassesThePhrases(@TempDir Path tmp) throws Exception {
        assumeTrue("1".equals(System.getenv("HOME_INTENT_LIVE")), "set HOME_INTENT_LIVE=1 to ask the real local model");
        String url = System.getenv().getOrDefault("OLLAMA_URL", "http://127.0.0.1:11434");
        String name = System.getenv().getOrDefault("HOME_INTENT_MODEL", "llama3.1:8b");
        LocalModel real = new OllamaModel(url, name, 4096, Duration.ofSeconds(180));
        JsonNode fixture = JSON.readTree(Files.readString(FIXTURE));
        List<String> failures = new ArrayList<>();
        List<Long> millis = new ArrayList<>();
        int n = 0;
        for (JsonNode p : fixture.get("phrases")) {
            String[] answer = new String[1];
            LocalModel recording = (s, u) -> {
                long t = System.nanoTime();
                try {
                    answer[0] = real.completeJson(s, u);
                } catch (IOException e) {
                    throw e;
                } finally {
                    millis.add((System.nanoTime() - t) / 1_000_000);
                }
                return answer[0];
            };
            Run run = build(tmp.resolve("p" + n++), fixture.get("sets").get(p.get("set").asString()), recording);
            String bad = check(p, run.intent().interpret("kitt", p.get("text").asString()), run.ha());
            ((ObjectNode) p).put("model", answer[0]);
            System.out.println("home-intent " + (bad.isEmpty() ? "ok  " : "FAIL") + " " + millis.get(millis.size() - 1) + " ms  "
                    + p.get("text").asString() + "  <- " + answer[0]);
            if (!bad.isEmpty()) {
                failures.add(bad);
            }
        }
        List<Long> sorted = new ArrayList<>(millis);
        sorted.sort(null);
        System.out.println("home-intent delay per message: median " + sorted.get(sorted.size() / 2) + " ms, p90 "
                + sorted.get((int) (sorted.size() * 0.9)) + " ms, max " + sorted.get(sorted.size() - 1) + " ms, n=" + sorted.size());
        String record = System.getenv("HOME_INTENT_RECORD");
        if (record != null) {
            Files.writeString(Path.of(record), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(fixture) + "\n");
        }
        assertThat(failures).isEmpty();
    }
}
