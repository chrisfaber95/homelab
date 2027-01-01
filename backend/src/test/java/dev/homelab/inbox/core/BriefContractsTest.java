package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.homelab.inbox.core.Effects.ClaudeAnswer;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What the planned tasks provide and need (H-042): links that are added, one retry, then a failure. */
class BriefContractsTest extends BriefsFixture {

    // ---- H-042: provides/needs contracts, automatic after links, retry once, then fail

    private static String task(String id, String repo, String extra) {
        return "{\"id\":\"" + id + "\",\"repo\":\"" + repo + "\",\"text\":\"do " + id + "\",\"criteria\":[\"c" + id + "\"]"
                + extra + "}";
    }

    private static String tasks(String... items) {
        return plan("{\"tasks\":[" + String.join(",", items) + "]}");
    }

    private static final String PROVIDES_ROUTE = ",\"provides\":[\"GET /api/things\"]";

    /** new: B needs what A provides and the planner left out the after link: B gets it, in the same repo */
    @Test
    void aNeedAddsTheMissingAfterLinkInTheSameRepo() throws Exception {
        long id = planTask();
        fx.planAnswer = new ClaudeAnswer(true, tasks(task("a", "homelab", PROVIDES_ROUTE),
                task("b", "homelab", ",\"needs\":[{\"item\":\"GET /api/things\",\"from\":\"a\"}]")), "");
        rounds.planTask(id);
        List<Task> kids = store.children(id);
        assertThat(task(id).status()).isEqualTo("routed");
        assertThat(kids.get(1).num("after_task")).isEqualTo((int) kids.get(0).id());
        assertThat(fx.systems).hasSize(1);
    }

    /** new: the same across repos (A in homelab, B in other), and a need matched to a provider by its item text */
    @Test
    void aNeedAddsTheMissingAfterLinkAcrossRepos() throws Exception {
        long id = planTask();
        fx.planAnswer = new ClaudeAnswer(true, tasks(task("a", "homelab", PROVIDES_ROUTE),
                task("b", "other", ",\"needs\":[{\"item\":\"get  /API/things\"}]")), "");
        rounds.planTask(id);
        List<Task> kids = store.children(id);
        assertThat(task(id).status()).isEqualTo("routed");
        assertThat(kids.get(1).repo()).isEqualTo("other");
        assertThat(kids.get(1).num("after_task")).isEqualTo((int) kids.get(0).id());
        assertThat(kids.get(0).has("after_task")).isFalse();
    }

    /** new: a need marked as on main needs no provider and adds no link */
    @Test
    void aNeedOnMainAddsNoLink() throws Exception {
        long id = planTask();
        fx.planAnswer = new ClaudeAnswer(true, tasks(task("a", "homelab", ""),
                task("b", "other", ",\"needs\":[{\"item\":\"GET /api/old\",\"from\":\"main\"}]")), "");
        rounds.planTask(id);
        assertThat(task(id).status()).isEqualTo("routed");
        assertThat(store.children(id).get(1).has("after_task")).isFalse();
    }

    private void retriesOnceThenWorks(String bad, String errorPart) throws Exception {
        long id = planTask();
        fx.planAnswers.add(new ClaudeAnswer(true, bad, ""));
        fx.planAnswers.add(new ClaudeAnswer(true, plan(TWO_TASKS), ""));
        rounds.planTask(id);
        assertThat(fx.systems).hasSize(2);
        assertThat(fx.prompts.get(1)).contains("Your previous plan was invalid: ").contains(errorPart);
        assertThat(task(id).status()).isEqualTo("routed");
        assertThat(store.children(id)).hasSize(2);
    }

    /** new: an after link to an unknown task is not dropped: the planner tries once more with the error */
    @Test
    void anUnknownAfterLinkRetries() throws Exception {
        retriesOnceThenWorks(tasks(task("a", "homelab", ""), task("b", "other", ",\"after\":\"zz\"")),
                "task b (do b)");
    }

    /** new: an after link to a later task also retries */
    @Test
    void aLaterAfterLinkRetries() throws Exception {
        retriesOnceThenWorks(tasks(task("a", "homelab", ",\"after\":\"b\""), task("b", "other", "")),
                "its after link names a later task 'b'");
    }

    /** new: a need with no provider that is not marked as on main retries */
    @Test
    void anUnmetNeedRetries() throws Exception {
        retriesOnceThenWorks(tasks(task("a", "homelab", ""),
                task("b", "other", ",\"needs\":[{\"item\":\"GET /api/nowhere\"}]")),
                "its need 'GET /api/nowhere' has no provider in the plan and is not marked as existing on main");
    }

    /** new: a cycle (A needs what B provides, B needs what A provides) retries */
    @Test
    void aCycleRetries() throws Exception {
        retriesOnceThenWorks(tasks(
                task("a", "homelab", PROVIDES_ROUTE + ",\"needs\":[{\"item\":\"sse: ready\",\"from\":\"b\"}]"),
                task("b", "other", ",\"provides\":[\"sse: ready\"],\"needs\":[{\"item\":\"GET /api/things\",\"from\":\"a\"}]")),
                "a cycle: a waits for b waits for a");
    }

    /** new: A waits for B and B waits for A through after links is a cycle too */
    @Test
    void aCycleOfAfterLinksIsNamed() {
        assertThatThrownBy(() -> BriefParsing.validatePlan(BriefParsing.parsePlan(tasks(
                task("a", "homelab", ",\"after\":\"b\""), task("b", "other", ",\"after\":\"a\"")),
                List.of("homelab", "other"), 6)))
                .isInstanceOf(BriefParsing.InvalidPlanException.class).hasMessageContaining("a cycle: a waits for b waits for a");
    }

    /** new: still invalid after the retry: the build fails and its note names the task and the need */
    @Test
    void aSecondInvalidPlanFailsTheBuildWithTheReason() throws Exception {
        long id = planTask();
        String bad = tasks(task("a", "homelab", ""),
                task("b", "other", ",\"needs\":[{\"item\":\"GET /api/nowhere\"}]"));
        fx.planAnswers.add(new ClaudeAnswer(true, bad, ""));
        fx.planAnswers.add(new ClaudeAnswer(true, bad, ""));
        rounds.planTask(id);
        assertThat(fx.systems).hasSize(2);
        assertThat(task(id).status()).isEqualTo("failed");
        assertThat(task(id).str("note")).contains("task b (do b)", "GET /api/nowhere", "not marked as existing on main");
        assertThat(store.children(id)).isEmpty();
        assertThat(fx.notifications).hasSize(1);
    }

    /** new: a build cancelled while the planner ran ends cancelled and makes no tasks */
    @Test
    void aCancelledPlannerMakesNoTasks() throws Exception {
        long id = planTask();
        fx.planAnswer = new ClaudeAnswer(true, plan(TWO_TASKS), "");
        cancellations.request(id);
        rounds.planTask(id);
        assertThat(task(id).status()).isEqualTo("cancelled");
        assertThat(store.children(id)).isEmpty();
    }

    /** new: parse_plan rules: repo outside the brief, empty text or criteria, duplicate ids, unknown "after", limits */
    @Test
    void thePlanIsChecked() {
        List<String> repos = List.of("homelab");
        assertThatThrownBy(() -> BriefParsing.parsePlan("x", repos, 6)).hasMessage("the planner gave no plan block");
        assertThatThrownBy(() -> BriefParsing.parsePlan(plan("{oops"), repos, 6)).hasMessage("the planner gave no valid JSON");
        assertThatThrownBy(() -> BriefParsing.parsePlan(plan("{\"tasks\":[]}"), repos, 6)).hasMessage("the planner gave no tasks");
        assertThatThrownBy(() -> BriefParsing.parsePlan(plan("{\"tasks\":[{\"repo\":\"evil\",\"text\":\"x\",\"criteria\":[\"c\"]}]}"), repos, 6))
                .hasMessage("the planner chose a repo outside the brief: evil");
        assertThatThrownBy(() -> BriefParsing.parsePlan(plan("{\"tasks\":[{\"repo\":\"homelab\",\"text\":\"x\",\"criteria\":[]}]}"), repos, 6))
                .hasMessage("the planner gave a task without text or criteria");
        assertThatThrownBy(() -> BriefParsing.parsePlan(plan("{\"tasks\":[\"x\"]}"), repos, 6)).hasMessage("invalid task from the planner");
        String dup = "{\"tasks\":[{\"id\":\"a\",\"repo\":\"homelab\",\"text\":\"x\",\"criteria\":[\"c\"]},"
                + "{\"id\":\"a\",\"repo\":\"homelab\",\"text\":\"y\",\"criteria\":[\"c\"]}]}";
        assertThatThrownBy(() -> BriefParsing.parsePlan(plan(dup), repos, 6)).hasMessage("the planner gave two tasks with the same id");
        String later = "{\"tasks\":[{\"id\":\"a\",\"repo\":\"homelab\",\"text\":\"x\",\"criteria\":[\"c\"],\"after\":\"b\"},"
                + "{\"id\":\"b\",\"repo\":\"homelab\",\"text\":\"y\",\"criteria\":[\"c\"],\"after\":\"a\"}]}";
        BriefParsing.Plan p = BriefParsing.parsePlan(plan(later), repos, 6);
        // H-042: the link is kept as the planner wrote it; validatePlan rejects it instead of dropping it
        assertThat(p.tasks().get(0).after()).isEqualTo("b");
        assertThat(p.tasks().get(1).after()).isEqualTo("a");
        assertThatThrownBy(() -> BriefParsing.validatePlan(p)).isInstanceOf(BriefParsing.InvalidPlanException.class)
                .hasMessageContaining("names a later task 'b'");
        String cut = "{\"tasks\":[{\"repo\":\"homelab\",\"text\":\"" + "t".repeat(7000) + "\",\"criteria\":[\"" + "c".repeat(600) + "\"]}]}";
        BriefParsing.Plan big = BriefParsing.parsePlan(plan(cut), repos, 6);
        assertThat(big.tasks().get(0).text()).hasSize(6000);
        assertThat(big.tasks().get(0).criteria().get(0)).hasSize(500);
        assertThat(big.tasks().get(0).key()).isEqualTo("0");
    }
}
