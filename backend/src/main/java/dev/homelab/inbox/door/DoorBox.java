package dev.homelab.inbox.door;

import dev.homelab.inbox.core.TaskStore;

/** What kitt's door shows of the box: tasks, briefs, jobs and their cards, the private search, the checks and the logs. */
public record DoorBox(TaskStore tasks, Ports.Briefs briefs, Ports.JobsPort jobs, JobCards cards, Ports.Search search,
                      Ports.Health health, Ports.Logs logs) {}
