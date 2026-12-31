package dev.homelab.inbox.ci;

import dev.homelab.inbox.core.Effects.GitHubHttpException;
import dev.homelab.inbox.core.Effects.GitHubReads;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** Reads what GitHub knows about a commit's CI and has {@link CiRules} judge it (HL-8). */
public final class CommitChecks {

    private final GitHubReads github;

    public CommitChecks(GitHubReads github) {
        this.github = github;
    }

    /** The verdict on {@code sha}, a commit that has waited for CI for {@code age}. */
    public CiRules.Verdict of(String slug, String sha, Duration age) {
        if (sha == null || sha.isEmpty()) {
            return new CiRules.Verdict(CiState.NONE, null);
        }
        List<CiRules.Run> runs = runs(slug, sha);
        JsonNode status = github.get("/repos/" + slug + "/commits/" + sha + "/status");
        if (count(status) != 0) {
            runs.add(fromStatus(status.path("state").asString("")));
        }
        boolean hasWorkflows = runs.isEmpty() && count(github.get("/repos/" + slug + "/actions/workflows")) != 0;
        return CiRules.judge(runs, hasWorkflows, age);
    }

    private List<CiRules.Run> runs(String slug, String sha) {
        try {
            return list(github.get("/repos/" + slug + "/commits/" + sha + "/check-runs?per_page=100"), "check_runs");
        } catch (GitHubHttpException e) {
            if (e.code() != 403) {
                throw e;
            }
            // GitHub gives a fine-grained personal token no access to check runs, whatever its permissions. The Actions
            // runs of the commit carry the same status and conclusion (Actions: read); checks of other apps are not seen.
            return list(github.get("/repos/" + slug + "/actions/runs?head_sha=" + sha + "&per_page=100"), "workflow_runs");
        }
    }

    /** The combined commit status (the older kind of check) as one more run. */
    private static CiRules.Run fromStatus(String state) {
        return state.equals("pending") ? new CiRules.Run(0, "commit status", "in_progress", null, "")
                : new CiRules.Run(0, "commit status", "completed", state.equals("success") ? "success" : "failure", "");
    }

    private static List<CiRules.Run> list(JsonNode answer, String field) {
        List<CiRules.Run> out = new ArrayList<>();
        if (answer != null && answer.path(field).isArray()) {
            for (JsonNode r : answer.get(field)) {
                out.add(new CiRules.Run(r.path("id").asLong(0), r.path("name").asString(""), r.path("status").asString(""),
                        r.path("conclusion").asString(null), r.path("html_url").asString("")));
            }
        }
        return out;
    }

    private static long count(JsonNode answer) {
        return answer == null ? 0 : answer.path("total_count").asLong(0);
    }
}
