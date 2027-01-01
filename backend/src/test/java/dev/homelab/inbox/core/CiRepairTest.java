package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.Effects.GitHubHttpException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** FT-3: red CI of a build without me goes back to its own task, a cancelled run is started again. GitHub is a fake. */
class CiRepairTest {

    private static final String SLUG = "chrisfaber95/f1-dashboard";
    private static final String TOKEN = "gh" + "p_" + "abcdEFGH1234abcdEFGH";

    /** One workflow run with one job on the PR's head commit. */
    static class Hub extends CoreFixture.Fakes {
        String sha = "aaaaaaa1";
        String status = "completed";
        String conclusion = "failure";
        String log = "2026-10-31T13:07:01.1234567Z expected 3 to be 4\n2026-10-31T13:07:02.1234567Z API_TOKEN=" + TOKEN
                + "\n2026-10-31T13:07:03.1234567Z ##[error]Process completed with exit code 1.\nPost job cleanup.\n";
        boolean refuseRerun;

        @Override
        public JsonNode get(String path) {
            super.get(path);
            String p = path.split("\\?")[0];
            String run = "{\"id\":9,\"name\":\"ci\",\"status\":\"" + status + "\",\"conclusion\":\"" + conclusion + "\"}";
            String answer = p.endsWith("/pulls/13") ? "{\"state\":\"open\",\"mergeable\":true,\"head\":{\"sha\":\"" + sha + "\"}}"
                    : p.endsWith("/check-runs") ? "{\"check_runs\":[" + run + "]}"
                    : p.endsWith("/actions/runs") ? "{\"workflow_runs\":[" + run + "]}"
                    : p.endsWith("/jobs") ? "{\"jobs\":[{\"id\":5,\"name\":\"build\",\"conclusion\":\"" + conclusion
                            + "\",\"steps\":[{\"name\":\"npm test\",\"conclusion\":\"" + conclusion + "\"}]}]}"
                    : p.endsWith("comments") || p.endsWith("reviews") ? "[]" : "{}";
            return JsonMapper.builder().build().readTree(answer);
        }

        @Override
        public String log(String slug, long jobId) {
            super.log(slug, jobId);
            return log;
        }

        @Override
        public void rerun(String slug, long runId) {
            super.rerun(slug, runId);
            if (refuseRerun) {
                throw new GitHubHttpException(403, "https://api.github.com/x", "");
            }
        }

        @Override
        public Map<String, String> list() {
            return Map.of("f1-dashboard", SLUG);
        }

        List<String> asked(String prefix) {
            return calls().stream().filter(c -> c.startsWith(prefix)).toList();
        }
    }

    private TaskStore store;
    private CoreFixture.MutableClock clock;
    private final Hub hub = new Hub();
    private boolean limitReached;

    @BeforeEach
    void setUp() throws Exception {
        ConnectionSource db = CoreFixture.db();
        CoreFixture.clear(db);
        clock = new CoreFixture.MutableClock("2026-10-31T13:10:00Z");
        store = new TaskStore(db, clock);
        CoreFixture.insert(db, 41, "brief", "routed", "unattended", "1");
        CoreFixture.insert(db, 42, "f1-dashboard", "pr_open", "ended", "2026-10-31T13:07:09+00:00", "pr_number", "13",
                "pr_url", "u", "parent", "41", "brief", "H-005", "review_ok", "1");
    }

    private Task task() {
        return store.get(42).orElseThrow();
    }

    /** One poll of GitHub, by objects made anew: everything it must remember is in the database. */
    private void poll() {
        CiRepair repair = new CiRepair(store, hub, hub, hub, () -> limitReached, 2);
        AutoMerge merges = new AutoMerge(store, new AutoMerge.GitHub(hub, hub), repair, hub, hub, CoreFixture.telling(hub), clock);
        new GitHubPoller(store, CoreSettings.shadowDefaults().withSchedulerEnabled(true),
                "chris", new GitHubPoller.Outside(hub, hub, hub, hub), null,
                new MainConflicts(store, hub, hub, hub, CoreFixture.telling(hub), 2), merges)
                .checkPr(task(), new HashSet<>());
    }

    /** What the round does: Claude pushed (or not) and the review passed again. */
    private void taskAnswers(String summary, String newSha) {
        store.update(42, TaskStore.fields("status", "pr_open", "summary", summary, "ended", store.now(), "review_ok", 1));
        hub.sha = newSha;
    }

    @Test
    void redCiGoesBackToTheTaskWithTheCheckAndItsLog() {
        poll();
        assertThat(task().status()).isEqualTo("queued");
        assertThat(task().str("pending_input")).contains("PR #13", "build (npm test)", "expected 3 to be 4", "Don't skip or weaken")
                .doesNotContain("Post job cleanup", "2026-10-31T13:07:01");
        assertThat(hub.asked("merge")).isEmpty();
        assertThat(hub.asked("notify")).as("nothing for Chris to do yet").isEmpty();
    }

    @Test
    void secretsInTheLogAreHidden() {
        poll();
        assertThat(task().str("pending_input")).contains("API_TOKEN=[hidden]").doesNotContain(TOKEN);
    }

    @Test
    void afterTwoRoundsItWaitsForChrisWithBothAttempts() {
        poll();
        taskAnswers("Corrected the counter", "bbbbbbb2");
        poll();
        assertThat(task().status()).isEqualTo("queued");
        taskAnswers("Rewrote the lexer", "ccccccc3");
        poll();
        assertThat(task().status()).isEqualTo("pr_open");
        assertThat(task().num("review_ok")).isZero();
        assertThat(task().str("review")).contains("still red after 2 repair round(s)", "Round 1: aaaaaaa failed on build (npm test).",
                "Corrected the counter", "Round 2: bbbbbbb", "Rewrote the lexer");
        assertThat(hub.asked("notify")).hasSize(1);
    }

    @Test
    void theSameCommitIsNeverSentBackTwice() {
        poll();
        taskAnswers("Could not find it", hub.sha);
        poll();
        assertThat(task().status()).isEqualTo("pr_open");
        assertThat(task().num("ci_rounds")).isEqualTo(1);
        assertThat(task().str("review")).contains("changed no code");
    }

    @Test
    void aCancelledRunIsStartedAgainAndIsNoRound() {
        hub.conclusion = "cancelled";
        clock.advance(Duration.ofMinutes(10));
        poll();
        assertThat(hub.asked("ci rerun")).containsExactly("ci rerun " + SLUG + " 9");
        assertThat(task().status()).isEqualTo("pr_open");
        assertThat(task().num("ci_rounds")).isZero();
        assertThat(task().str("ended")).as("its 30 minutes start again").isEqualTo(store.now());
        hub.conclusion = "success";
        poll();
        assertThat(task().status()).isEqualTo("merged");
    }

    @Test
    void cancelledAgainWaitsForChris() {
        hub.conclusion = "cancelled";
        poll();
        poll();
        assertThat(hub.asked("ci rerun")).hasSize(1);
        assertThat(task().str("review")).contains("cancelled, also after it was started again").doesNotContain("CI failed");
        assertThat(hub.asked("notify")).hasSize(1);
    }

    @Test
    void aRefusedRestartSaysSo() {
        hub.conclusion = "cancelled";
        hub.refuseRerun = true;
        poll();
        assertThat(task().str("review")).contains("GitHub refused to start it again (403)");
        assertThat(hub.asked("notify")).hasSize(1);
    }

    @Test
    void aFailedDownloadIsRunAgainFirstAndRepairedAfterThat() {
        hub.log = "wget: Failed to fetch https://repo.maven.apache.org/maven2/apache-maven-3.9.16-bin.zip\n" // PR #315, for real
                + "Maven download failed (try 5), retrying\n##[error]Process completed with exit code 1.\n";
        poll();
        assertThat(hub.asked("ci rerun")).hasSize(1);
        assertThat(task().num("ci_rounds")).isZero();
        poll();
        assertThat(task().num("ci_rounds")).as("still failing: maybe it is the code").isEqualTo(1);
    }

    @Test
    void waitsWhileAnotherRunIsBusy() {
        Hub busy = new Hub() {
            @Override
            public JsonNode get(String path) {
                JsonNode one = super.get(path);
                return path.contains("/actions/runs?") ? JsonMapper.builder().build().readTree(
                        "{\"workflow_runs\":[" + one.get("workflow_runs").get(0) + ",{\"id\":10,\"status\":\"in_progress\"}]}") : one;
            }
        };
        CiRepair repair = new CiRepair(store, busy, busy, busy, () -> false, 2);
        assertThat(repair.handle(task(), SLUG, "aaaaaaa1", dev.homelab.inbox.ci.CiState.RED)).isEmpty();
        assertThat(task().status()).isEqualTo("pr_open");
    }

    @Test
    void theRoundsPauseWhileTheClaudeLimitIsReached() {
        limitReached = true;
        poll();
        poll();
        assertThat(task().status()).isEqualTo("pr_open");
        assertThat(task().num("ci_rounds")).isZero();
        assertThat(hub.asked("notify")).isEmpty();
        limitReached = false;
        poll();
        assertThat(task().status()).isEqualTo("queued");
    }
}
