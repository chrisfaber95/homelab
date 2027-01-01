package dev.homelab.inbox.push;

import dev.homelab.inbox.core.JobPages;
import dev.homelab.inbox.push.ChangeBus.Kind;
import dev.homelab.inbox.push.ItemStreams.View;
import dev.homelab.inbox.read.Jobs;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/** Wires the item streams to the calls the JSON routes of those pages make. A run by Claude takes its state from its task. */
@Configuration
public class ItemStreamConfig {

    @Bean(destroyMethod = "close")
    ItemStreams itemStreams(ChangeBus bus, JobPages pages, Jobs jobs, JsonMapper json,
                            @Value("${push.keep-alive-seconds:10}") int keepAliveSeconds) {
        return new ItemStreams(bus, Map.of(
                "job", new View(Set.of(Kind.JOB, Kind.RUN, Kind.TASK), name -> pages.jobDetail(name, jobs.fileText(name).orElse(""))),
                "draft", new View(Set.of(Kind.DRAFT), id -> pages.draftDetail(Long.parseLong(id))),
                "run", new View(Set.of(Kind.RUN, Kind.TASK), id -> pages.runDetail(Long.parseLong(id))),
                "research", new View(Set.of(Kind.RUN, Kind.TASK), none -> Optional.of(pages.researchData()))),
                json, keepAliveSeconds);
    }
}
