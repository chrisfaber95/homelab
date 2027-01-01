package dev.homelab.inbox.read;

import static dev.homelab.inbox.read.JsonFiles.asMap;
import static dev.homelab.inbox.read.JsonFiles.map;

import dev.homelab.inbox.read.Jobs.Job;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** A week of use: local model calls, Claude jobs and inbox tasks per day, and the minutes the jobs saved. */
@Component
class UsageCard {

    private final Settings settings;
    private final InboxDb db;
    private final RunViews views;
    private final JsonMapper json;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    UsageCard(Settings settings, InboxDb db, RunViews views, JsonMapper json, Clock clock) {
        this.settings = settings;
        this.db = db;
        this.views = views;
        this.json = json;
        this.clock = clock;
    }

    Map<String, Object> card(Map<String, Job> jobFiles, Map<Long, Map<String, Object>> taskCache) {
        ZoneId tz = settings.tz();
        LocalDate today = clock.instant().atZone(tz).toLocalDate();
        List<LocalDate> days = new ArrayList<>();
        for (int i = 6; i >= 0; i--) {
            days.add(today.minusDays(i));
        }
        String since = Text.isoUtc(days.get(0).atStartOfDay(tz).toInstant());
        List<Integer> llm = llmPerDay(days, tz);
        List<String> claudeJobs = db.query("SELECT dispatched FROM job_runs WHERE task_id IS NOT NULL AND dispatched >= ?", since)
                .stream().map(r -> InboxDb.str(r, "dispatched")).toList();
        List<String> inbox = db.query("SELECT created FROM tasks WHERE job IS NULL AND created >= ?", since)
                .stream().map(r -> InboxDb.str(r, "created")).toList();
        return map("days", days.stream().map(LocalDate::toString).toList(), "llm", llm,
                "claude_jobs", perDay(claudeJobs, days, tz), "inbox", perDay(inbox, days, tz),
                "cap", settings.confInt("JOB_CLAUDE_CAP", 10), "saved_minutes", savedMinutes(since, jobFiles, taskCache));
    }

    private Map<String, Long> savedMinutes(String since, Map<String, Job> jobFiles, Map<Long, Map<String, Object>> taskCache) {
        List<Map<String, Object>> runs = db.query("SELECT * FROM job_runs WHERE COALESCE(started, created) >= ?", since);
        Map<String, Long> saved = new LinkedHashMap<>();
        for (Map<String, Object> r : runs) {
            Long mins = InboxDb.num(r, "minutes");
            if (mins == null) {
                Job job = jobFiles.get(InboxDb.str(r, "job"));
                mins = job != null ? job.minutes() : null;
            }
            String status = views.of(r, taskCache).status();
            if (mins != null && mins != 0 && (status.equals("ok") || status.equals("pr"))) {
                String kind = InboxDb.str(r, "kind");
                saved.merge(Jobs.KINDS.getOrDefault(kind, String.valueOf(kind)), mins, Long::sum);
            }
        }
        return saved;
    }

    private static List<Integer> perDay(List<String> isos, List<LocalDate> days, ZoneId tz) {
        Map<LocalDate, Integer> counts = new HashMap<>();
        days.forEach(d -> counts.put(d, 0));
        for (String iso : isos) {
            LocalDate d = Text.ts(iso).atZone(tz).toLocalDate();
            counts.computeIfPresent(d, (k, v) -> v + 1);
        }
        return days.stream().map(counts::get).toList();
    }

    /** From the LLM helper; null when it does not answer. */
    private List<Integer> llmPerDay(List<LocalDate> days, ZoneId tz) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(settings.llmUrl() + "/usage/hourly?days=8"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return null;
            }
            Object hours = asMap(json.readValue(response.body(), Object.class)).get("hours");
            if (!(hours instanceof List<?> list)) {
                return null;
            }
            Map<LocalDate, Integer> counts = new HashMap<>();
            days.forEach(d -> counts.put(d, 0));
            for (Object h : list) {
                Map<String, Object> hour = asMap(h);
                LocalDate d = OffsetDateTime.parse(hour.get("hour") + ":00:00+00:00").toInstant().atZone(tz).toLocalDate();
                int count = ((Number) hour.get("count")).intValue();
                counts.computeIfPresent(d, (k, v) -> v + count);
            }
            return days.stream().map(counts::get).toList();
        } catch (IOException | RuntimeException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
