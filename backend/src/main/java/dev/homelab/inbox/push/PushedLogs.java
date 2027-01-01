package dev.homelab.inbox.push;

import dev.homelab.inbox.core.JobPages;
import dev.homelab.inbox.core.TaskPages;
import dev.homelab.inbox.read.Forge;
import dev.homelab.inbox.read.LogReader;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** The logs that are pushed: of a task ({@code t}), a job run ({@code r}) and forge ({@code f1}). */
@Component
class PushedLogs implements PushStreams.Logs {

    private final LogReader files;
    private final Forge forge;
    private final TaskPages tasks;
    private final JobPages jobs;

    PushedLogs(LogReader files, Forge forge, TaskPages tasks, JobPages jobs) {
        this.files = files;
        this.forge = forge;
        this.tasks = tasks;
        this.jobs = jobs;
    }

    @Override
    public Map<String, Object> read(char kind, String id, long start) {
        return kind == 'f' ? forge.log(start).orElseThrow(() -> new IllegalStateException(Forge.UNREACHABLE))
                : files.read(kind, id, start);
    }

    @Override
    public Optional<Map<String, Object>> detail(char kind, String id) {
        try {
            long n = Long.parseLong(id);
            return switch (kind) {
                case 't' -> tasks.detail(n);
                case 'r' -> jobs.runDetail(n);
                default -> Optional.empty();
            };
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
