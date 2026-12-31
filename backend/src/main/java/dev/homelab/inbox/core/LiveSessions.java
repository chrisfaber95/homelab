package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.Research;
import java.nio.file.Path;

/** The Claude part of a round: its prompt files, the run itself, and the pseudo-repos that the router and planner take. */
final class LiveSessions implements Effects.Sessions {

    private final Path runnerHome;
    private final TaskStore store;
    private final LiveMemory memory;
    private final Research research;
    private final ClaudeRound round;
    private final Router router;
    private final BriefRounds planner;

    LiveSessions(Path runnerHome, TaskStore store, LiveMemory memory, Research research, ClaudeRound round, Router router,
                 BriefRounds planner) {
        this.runnerHome = runnerHome;
        this.store = store;
        this.memory = memory;
        this.research = research;
        this.round = round;
        this.router = router;
        this.planner = planner;
    }

    @Override
    public void writePrompt(Task task, String prompt) {
        Path dir = runnerHome.resolve("share").resolve(String.valueOf(task.id()));
        Share.write(dir, prompt, RoundPrompts.system(task, research.runOf(task).isPresent()) + memory.memoryFor(task));
    }

    @Override
    public Outcome stream(long taskId, String mode) {
        Task t = store.get(taskId).orElseThrow(() -> new IllegalStateException("task " + taskId + " doesn't exist"));
        return round.run(t, mode, research.runOf(t));
    }

    @Override
    public void route(long taskId) {
        router.routeTask(taskId);
    }

    @Override
    public void plan(long taskId) {
        planner.planTask(taskId);
    }
}
