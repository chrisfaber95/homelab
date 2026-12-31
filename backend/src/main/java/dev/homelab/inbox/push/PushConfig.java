package dev.homelab.inbox.push;

import dev.homelab.inbox.core.BriefPages;
import dev.homelab.inbox.core.JobPages;
import dev.homelab.inbox.core.TaskPages;
import dev.homelab.inbox.home.HomeFeed;
import dev.homelab.inbox.limit.ClaudeLimit;
import dev.homelab.inbox.push.ChangeBus.Kind;
import dev.homelab.inbox.read.Jobs;
import dev.homelab.inbox.read.LogReader;
import dev.homelab.inbox.read.OverviewService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/** Wires the push streams (H-031) to the data of the pages they feed: the same calls the pages' JSON routes make. */
@Configuration
public class PushConfig {

    @Bean
    ChangeBus changeBus() {
        return new ChangeBus();
    }

    @Bean(destroyMethod = "close")
    PushStreams pushStreams(ChangeBus bus, LogReader logReader, OverviewService overview, TaskPages tasks, JobPages jobPages,
                            BriefPages briefs, Jobs jobs, HomeFeed home, ClaudeLimit limit, JsonMapper json,
                            @Value("${push.keep-alive-seconds:10}") int keepAliveSeconds) {
        PushStreams.Logs logs = new PushStreams.Logs() {
            @Override
            public Map<String, Object> read(char kind, String id, long start) {
                return logReader.read(kind, id, start);
            }

            @Override
            public Optional<Map<String, Object>> detail(char kind, String id) {
                try {
                    long n = Long.parseLong(id);
                    return kind == 't' ? tasks.detail(n) : jobPages.runDetail(n);
                } catch (NumberFormatException e) {
                    return Optional.empty();
                }
            }
        };
        List<PushStreams.Page> pages = List.of(
                new PushStreams.Page("overview", PushStreams.kinds(Kind.TASK, Kind.RUN, Kind.JOB, Kind.LIMIT),
                        () -> withLimit(overview.liveBody(), limit)),
                new PushStreams.Page("tasks", PushStreams.kinds(Kind.TASK), () -> tasks.list(new ArrayList<>(jobs.repoNames()))),
                new PushStreams.Page("jobs", PushStreams.kinds(Kind.RUN, Kind.DRAFT, Kind.JOB, Kind.TASK), jobPages::jobsData),
                new PushStreams.Page("briefs", PushStreams.kinds(Kind.BRIEF, Kind.TASK), briefs::briefsData));
        return new PushStreams(bus, logs, pages, home, json, keepAliveSeconds);
    }

    /** The live list plus {@code usage_limit}: the overview shows it too, and a tab holds only one stream. */
    static Map<String, Object> withLimit(Map<String, Object> live, ClaudeLimit limit) {
        Map<String, Object> body = new LinkedHashMap<>(live);
        body.put("usage_limit", limit.now().toMap());
        return body;
    }
}
