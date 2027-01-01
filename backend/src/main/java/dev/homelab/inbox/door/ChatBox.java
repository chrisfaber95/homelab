package dev.homelab.inbox.door;

import dev.homelab.inbox.core.TaskActions;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.door.Ports.Briefs;
import dev.homelab.inbox.door.Ports.JobsPort;
import java.util.Set;
import java.util.function.Supplier;

/** What the chat actions act on: the tasks, the briefs, the jobs and the repos a task may name. */
public record ChatBox(TaskStore tasks, TaskActions taskActions, Briefs briefs, JobsPort jobs, Supplier<Set<String>> repos) {}
