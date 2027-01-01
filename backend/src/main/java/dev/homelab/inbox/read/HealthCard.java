package dev.homelab.inbox.read;

import static dev.homelab.inbox.read.JsonFiles.asMap;
import static dev.homelab.inbox.read.JsonFiles.map;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** What the monitor, the deploys, the backup and the change log say: the status sentence, the health card, the last changes. */
@Component
class HealthCard {

    private static final Duration STALE_CHECK = Duration.ofMinutes(10); // the monitor runs every 2 minutes

    private final Settings settings;
    private final JsonMapper json;
    private final Clock clock;

    HealthCard(Settings settings, JsonMapper json, Clock clock) {
        this.settings = settings;
        this.json = json;
        this.clock = clock;
    }

    /** One reading of the files, so that every part of the page shows the same moment. */
    record Health(Map<String, Object> checks, String last, List<Map<String, Object>> deploys,
                  Map<String, Object> backup, List<Map<String, Object>> changes) {}

    Health read() {
        Map<String, Object> checks = asMap(readJson(settings.monitorDir().resolve("checks.json")));
        Object last = asMap(readJson(settings.monitorDir().resolve("last.json"))).get("at");
        Map<String, Object> backup = asMap(readJson(settings.backupStatus()));
        return new Health(checks, last == null ? null : last.toString(), deploys(), backup, changes());
    }

    private List<Map<String, Object>> deploys() {
        List<Map<String, Object>> deploys = new ArrayList<>();
        Path state = settings.deployState();
        if (Files.isDirectory(state)) {
            try (Stream<Path> s = Files.list(state)) {
                for (Path f : s.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().toList()) {
                    String file = f.getFileName().toString();
                    String stem = file.substring(0, file.length() - 5);
                    if (stem.startsWith("_")) {
                        continue;
                    }
                    Map<String, Object> d = new LinkedHashMap<>(asMap(readJson(f)));
                    d.put("name", stem);
                    deploys.add(d);
                }
            } catch (IOException e) {
                throw new IllegalStateException("cannot list " + state, e);
            }
        }
        return deploys;
    }

    /** The last five, newest first; none when the log is missing or broken. */
    private List<Map<String, Object>> changes() {
        List<Map<String, Object>> changes = new ArrayList<>();
        try {
            List<String> lines = Files.readString(settings.changesLog()).lines().toList();
            for (String line : lines.subList(Math.max(0, lines.size() - 5), lines.size())) {
                changes.add(asMap(json.readValue(line, Object.class)));
            }
            Collections.reverse(changes);
        } catch (IOException | JacksonException e) {
            changes.clear();
        }
        return changes;
    }

    private Object readJson(Path file) {
        return JsonFiles.readJson(json, file);
    }

    /** The sentence at the top; {@code activity} is the one about what runs. */
    Map<String, Object> status(Health h, String activity) {
        String[] sentence = statusSentence(h);
        return map("sentence", sentence[0], "class", sentence[1], "at", Text.iso(clock.instant().atZone(settings.tz())),
                "timezone", settings.tz().getId(), "activity", activity);
    }

    private String[] statusSentence(Health h) {
        List<String> fail = h.checks().entrySet().stream().filter(e -> "FAIL".equals(asMap(e.getValue()).get("status")))
                .map(Map.Entry::getKey).sorted().toList();
        List<String> warn = h.checks().entrySet().stream().filter(e -> "WARN".equals(asMap(e.getValue()).get("status")))
                .map(Map.Entry::getKey).sorted().toList();
        if (h.checks().isEmpty()) {
            return new String[] {"No health check has run yet.", "attention"};
        }
        if (!fail.isEmpty()) {
            return new String[] {fail.size() == 1 ? "One check fails: " + fail.get(0) + "."
                    : fail.size() + " checks fail: " + Text.joinNl(fail) + ".", "bad"};
        }
        Instant now = clock.instant();
        if (h.last() != null && !h.last().isEmpty() && Duration.between(Text.ts(h.last()), now).compareTo(STALE_CHECK) > 0) {
            return new String[] {"The monitor hasn't checked since " + Text.dayTime(Text.ts(h.last()), settings.tz(), now)
                    + ".", "attention"};
        }
        if (!warn.isEmpty()) {
            return new String[] {warn.size() == 1 ? "One check needs attention: " + warn.get(0) + "."
                    : warn.size() + " checks need attention: " + Text.joinNl(warn) + ".", "attention"};
        }
        return new String[] {"All fine.", "ok"};
    }

    Map<String, Object> card(Health h) {
        Map<String, Object> checks = new LinkedHashMap<>();
        h.checks().forEach((n, c) -> {
            Map<String, Object> cm = asMap(c);
            checks.put(n, map("status", cm.containsKey("status") ? cm.get("status") : "?",
                    "text", cm.containsKey("text") ? cm.get("text") : "", "since", cm.get("since")));
        });
        List<Map<String, Object>> deploys = new ArrayList<>();
        for (Map<String, Object> d : h.deploys()) {
            Map<String, Object> last = Text.truthy(d.get("last_deploy")) ? asMap(d.get("last_deploy")) : null;
            deploys.add(map("name", d.get("name"), "ok", last == null ? null : last.get("ok"),
                    "at", last == null ? null : last.get("at"), "sha", d.get("deployed_sha"),
                    "sync_error", d.get("sync_error")));
        }
        Map<String, Object> b = h.backup();
        Object backup = b.isEmpty() ? null : map("ok", Text.truthy(b.get("ok")), "at", b.get("at"),
                "free_bytes", b.containsKey("free_bytes") ? b.get("free_bytes") : 0, "free_pct", b.get("free_pct"));
        return map("checks", checks, "last", h.last(), "deploys", deploys, "backup", backup);
    }

    List<Map<String, Object>> changeRows(Health h) {
        List<Map<String, Object>> changes = new ArrayList<>();
        for (Map<String, Object> c : h.changes()) {
            Object reason = Text.truthy(c.get("reason")) ? c.get("reason") : "";
            changes.add(map("ok", Text.truthy(c.get("ok")), "text", changeText(c), "at", c.get("at"),
                    "user", c.containsKey("user") ? c.get("user") : "", "reason", Text.cut(Text.pyStr(reason), 80)));
        }
        return changes;
    }

    private static String changeText(Map<String, Object> c) {
        String what;
        Object kind = c.get("kind");
        if ("instant".equals(kind) || "refused".equals(kind)) {
            Object args = c.get("args");
            String joined = args instanceof List<?> l ? String.join(" ", l.stream().map(Text::pyStr).toList()) : "";
            what = Text.pyStr(c.get("action")) + " " + joined;
        } else {
            Object change = c.containsKey("change") ? c.get("change") : "machine.conf";
            Object summary = Text.truthy(c.get("summary")) ? c.get("summary") : c.containsKey("result") ? c.get("result") : "";
            what = Text.pyStr(change) + ": " + Text.pyStr(summary);
        }
        return Text.cut(what.strip(), 90);
    }
}
