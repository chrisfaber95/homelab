package dev.homelab.inbox.core;

import dev.homelab.inbox.ci.CiJobs;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;

/**
 * The real effects the loops of the core run on ({@code core.effects=live}, H-028 W1): the rounds, what follows a round,
 * the repos and GitHub. The other effects have a class of their own ({@link LiveConfig} wires them all): the working copies
 * ({@link LiveCopies}), the Claude calls ({@link LiveSessions}, {@link LiveClaude}), the briefs ({@link LiveBriefs}), jobs
 * ({@link LiveJobIo}), memory ({@link LiveMemory}), the task log ({@link LiveTaskLog}) and ntfy ({@link NtfyPush}).
 */
public final class LiveEffects implements Effects.RoundRunner, Effects.AfterEffects, Effects.Repos, Effects.GitHubReads,
        Effects.GitHubWrites, Effects.PrLookup, Effects.PullRequests, CiJobs {

    private final InboxTaskCli cli;
    private final ServiceGit git;
    private final Gh gh;
    private final TaskStore store;
    private final LiveSkills skills;
    private final Supplier<RoundFlow> flow;
    private final Supplier<BriefRounds> briefRounds;

    /** {@code flow} and {@code briefRounds} are looked up when used: they depend on these effects themselves. */
    LiveEffects(InboxTaskCli cli, ServiceGit git, Gh gh, TaskStore store, LiveSkills skills, Supplier<RoundFlow> flow,
                Supplier<BriefRounds> briefRounds) {
        this.cli = cli;
        this.git = git;
        this.gh = gh;
        this.store = store;
        this.skills = skills;
        this.flow = flow;
        this.briefRounds = briefRounds;
    }

    // ---- Rounds ----------------------------------------------------------------------------------------------------

    @Override
    public void runRound(long taskId) {
        flow.get().run(taskId);
    }

    @Override
    public void stop(long taskId) {
        cli.kill(taskId);
    }

    @Override
    public void reviewAgain(long taskId) {
        String repo = store.get(taskId).orElseThrow().repo();
        reviewPr(taskId, refresh(repo, git.repos().get(repo)));
    }

    @Override
    public void reviewPr(long taskId, String cache) {
        briefRounds.get().reviewPr(taskId, cache);
    }

    @Override
    public void proposeSkill(Task task, String name, String description, String body) {
        skills.propose(task, name, description, body);
    }

    // ---- Repos -----------------------------------------------------------------------------------------------------

    @Override
    public Map<String, String> list() {
        return git.repos();
    }

    @Override
    public String refresh(String repo, String slug) {
        return git.refresh(repo, slug).toString();
    }

    // ---- GitHub through gh -----------------------------------------------------------------------------------------

    /** {@code gh api <path>}: read only; a failure is a {@link Effects.GitHubHttpException} with the status gh reports. */
    @Override
    public JsonNode get(String path) {
        return gh.get(path);
    }

    @Override
    public Optional<Effects.PrState> get(String repoSlug, int number) {
        JsonNode pr = gh.get("/repos/" + repoSlug + "/pulls/" + number);
        if (!pr.isObject()) {
            return Optional.empty();
        }
        return Optional.of(new Effects.PrState(pr.path("state").asString(""), pr.path("merged").asBoolean(false)));
    }

    @Override
    public void merge(String repoSlug, int prNumber, String sha, String commitTitle) {
        gh.merge(repoSlug, prNumber, sha, commitTitle);
    }

    @Override
    public Opened open(String repoSlug, String title, String head, String base, String body) {
        return gh.createPr(repoSlug, title, head, base, body);
    }

    @Override
    public String log(String slug, long jobId) {
        return gh.text("/repos/" + slug + "/actions/jobs/" + jobId + "/logs");
    }

    @Override
    public void rerun(String slug, long runId) {
        gh.post("/repos/" + slug + "/actions/runs/" + runId + "/rerun", null);
    }
}
