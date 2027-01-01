package dev.homelab.inbox.read;

import static dev.homelab.inbox.read.JsonFiles.map;

import dev.homelab.inbox.read.HealthCard.Health;
import dev.homelab.inbox.read.Jobs.Job;
import dev.homelab.inbox.read.LiveCard.Live;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * The data behind {@code GET /api/overview} and {@code GET /api/live} (H-024 M1): the page's cards, each made by its own
 * class. Nothing is written. A task in its second round or later shows the start of the task itself in {@code started}
 * (docs/inbox-backend.md, "Overview, live and log reads (M1)").
 */
@Service
public class OverviewService {

    private final Settings settings;
    private final Jobs jobs;
    private final LiveCard liveCard;
    private final HealthCard healthCard;
    private final TimelineCard timelineCard;
    private final UsageCard usageCard;
    private final KittCard kittCard;

    OverviewService(Settings settings, Jobs jobs, LiveCard liveCard, HealthCard healthCard, TimelineCard timelineCard,
                    UsageCard usageCard, KittCard kittCard) {
        this.settings = settings;
        this.jobs = jobs;
        this.liveCard = liveCard;
        this.healthCard = healthCard;
        this.timelineCard = timelineCard;
        this.usageCard = usageCard;
        this.kittCard = kittCard;
    }

    /** The body of {@code GET /api/live}. */
    public Map<String, Object> liveBody() {
        Map<String, Job> jobFiles = jobs.load();
        Live live = liveCard.live(jobFiles);
        return map("items", live.items(), "queued", live.queued(), "activity", liveCard.activity(live, jobFiles));
    }

    /** The body of {@code GET /api/overview}. */
    public Map<String, Object> overview() {
        Map<String, Job> jobFiles = jobs.load();
        Map<Long, Map<String, Object>> taskCache = new HashMap<>();
        Health health = healthCard.read();
        Live live = liveCard.live(jobFiles);
        Map<String, Object> timeline = timelineCard.card(jobFiles, taskCache);
        Map<String, Object> usage = usageCard.card(jobFiles, taskCache);
        List<Map<String, Object>> services = new ArrayList<>();
        settings.services().forEach(s -> services.add(map("name", s.name(), "address", s.address(), "note", s.note())));
        String forgeLink = settings.services().stream().filter(s -> s.name().equals("Forge")).map(Settings.Service::address)
                .findFirst().orElse("");
        return map("status", healthCard.status(health, liveCard.activity(live, jobFiles)),
                "live", map("items", live.items(), "queued", live.queued()),
                "timeline", timeline,
                "changes", healthCard.changeRows(health),
                "services", services,
                "forge_link", forgeLink,
                "switches", kittCard.switches(),
                "kitt_memory", kittCard.memory(),
                "usage", usage,
                "health", healthCard.card(health));
    }
}
