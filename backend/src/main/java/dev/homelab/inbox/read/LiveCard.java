package dev.homelab.inbox.read;

import static dev.homelab.inbox.read.JsonFiles.map;

import dev.homelab.inbox.read.Jobs.Job;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** What runs now, and the sentence about it. */
@Component
class LiveCard {

    private static final Map<String, String> WHO = Map.of("t", "Claude", "r", "The local model", "f", "Forge");

    private final Settings settings;
    private final InboxDb db;
    private final Forge forge;
    private final Clock clock;

    LiveCard(Settings settings, InboxDb db, Forge forge, Clock clock) {
        this.settings = settings;
        this.db = db;
        this.forge = forge;
        this.clock = clock;
    }

    record Live(List<Map<String, Object>> items, int queued) {}

    private static String label(Map<String, Object> t) {
        return InboxDb.has(t, "job") ? "Job " + t.get("job") : "Inbox " + t.get("id");
    }

    private static String modelName(String model) {
        return model != null && !model.isEmpty() ? "Claude (" + (model.startsWith("claude-") ? model.substring(7) : model) + ")" : "Claude";
    }

    /** What runs now: inbox tasks and Claude jobs (as tasks), local job runs and forge (H-015). */
    Live live(Map<String, Job> jobFiles) {
        List<Map<String, Object>> items = new ArrayList<>();
        List<Map<String, Object>> recent = db.query("SELECT * FROM tasks ORDER BY id DESC LIMIT 100");
        for (Map<String, Object> t : recent) {
            if (!"running".equals(t.get("status"))) {
                continue;
            }
            String what;
            if (InboxDb.has(t, "job")) {
                Job job = jobFiles.get(InboxDb.str(t, "job"));
                what = job != null && job.kind() != null ? Jobs.KINDS.getOrDefault(job.kind(), "job") : "job";
            } else {
                what = Text.firstLine(InboxDb.str(t, "text"));
            }
            items.add(map("key", "t" + t.get("id"), "title", label(t), "what", what, "repo", t.get("repo"),
                    "model", modelName(InboxDb.str(t, "model")), "url", "/task/" + t.get("id"),
                    "cancel", "/task/" + t.get("id") + "/cancel",
                    "started", Text.first(InboxDb.str(t, "started"), InboxDb.str(t, "created"), null)));
        }
        for (Map<String, Object> r : db.query("SELECT * FROM job_runs WHERE status='running' ORDER BY id")) {
            String kind = InboxDb.str(r, "kind");
            items.add(map("key", "r" + r.get("id"), "title", "Job " + r.get("job"), "what", Jobs.KINDS.getOrDefault(kind, kind),
                    "repo", "box", "model", "local model (" + settings.conf("LLM_MODEL", "?") + ")",
                    "url", "/run/" + r.get("id"), "cancel", "/run/" + r.get("id") + "/cancel",
                    "started", Text.first(InboxDb.str(r, "started"), InboxDb.str(r, "created"), null)));
        }
        forge.liveItem().ifPresent(items::add);
        int queued = (int) recent.stream().filter(t -> "queued".equals(t.get("status"))).count();
        return new Live(items, queued);
    }

    private Optional<Map.Entry<Instant, String>> nextJob(Map<String, Job> jobFiles) {
        Instant now = clock.instant();
        ZoneId tz = settings.tz();
        Map.Entry<Instant, String> best = null;
        for (Job job : jobFiles.values()) {
            if (!job.active()) {
                continue;
            }
            Instant next = job.cron().nextAfter(now, tz).toInstant();
            if (best == null || next.isBefore(best.getKey()) || (next.equals(best.getKey()) && job.name().compareTo(best.getValue()) < 0)) {
                best = Map.entry(next, job.name());
            }
        }
        return Optional.ofNullable(best);
    }

    String activity(Live live, Map<String, Job> jobFiles) {
        List<Map<String, Object>> items = live.items();
        String nowPart;
        if (items.isEmpty()) {
            nowPart = "Nothing running.";
        } else if (items.size() == 1 && items.get(0).get("key").toString().startsWith("f")) {
            Map<String, Object> it = items.get(0);
            String where = Text.truthy(it.get("repo")) ? " on " + it.get("repo") : "";
            nowPart = "Forge is building" + where + ": " + it.get("what") + ".";
        } else if (items.size() == 1) {
            Map<String, Object> it = items.get(0);
            String who = WHO.getOrDefault(it.get("key").toString().substring(0, 1), "Claude");
            nowPart = who + " is working on " + Text.lowerFirst(it.get("title").toString()) + ".";
        } else {
            nowPart = "Running: " + Text.joinNl(items.stream().map(i -> Text.lowerFirst(i.get("title").toString())).toList()) + ".";
        }
        if (live.queued() > 0) {
            nowPart += " " + live.queued() + " queued.";
        }
        Optional<Map.Entry<Instant, String>> next = nextJob(jobFiles);
        return nowPart + next.map(n -> " Next job: " + n.getValue() + ", "
                + Text.dayTime(n.getKey(), settings.tz(), clock.instant()) + ".").orElse("");
    }
}
