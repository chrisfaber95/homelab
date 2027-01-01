package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.homelab.inbox.core.BriefParsing.Brief;
import dev.homelab.inbox.core.Effects.SetupPr;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** When a brief can be built (again), how many tasks it may have, and the setup PR of its designer. */
class BriefBuildsTest extends BriefsFixture {

    // ---- tests/test_inbox_builds.py, class Builds

    /** test_a_cancelled_build_does_not_block_a_new_one */
    @Test
    void aCancelledBuildDoesNotBlockANewOne() throws Exception {
        build("cancelled", T);
        assertThat(briefs.liveBuild(BID)).isEmpty();
        assertThat(briefs.startBuild(BID, false, "me", null)).isPositive();
    }

    /** test_a_planned_build_whose_tasks_were_all_cancelled_can_be_started_again */
    @Test
    void aPlannedBuildWhoseTasksWereAllCancelledCanBeStartedAgain() throws Exception {
        long parent = build("routed", T);
        child(parent, "cancelled", T);
        child(parent, "cancelled", T);
        assertThat(briefs.buildLeftNothing(task(parent))).isTrue();
        assertThat(briefs.liveBuild(BID)).isEmpty();
        long fresh = briefs.startBuild(BID, false, "me", null);
        assertThat(task(fresh).status()).isEqualTo("queued");
        assertThat(task(fresh).repo()).isEqualTo("brief");
    }

    /** test_a_build_with_a_merged_task_stays_live */
    @Test
    void aBuildWithAMergedTaskStaysLive() throws Exception {
        long parent = build("routed", T);
        child(parent, "merged", T);
        child(parent, "cancelled", T);
        assertThat(briefs.buildLeftNothing(task(parent))).isFalse();
        assertThat(briefs.liveBuild(BID).orElseThrow().id()).isEqualTo(parent);
        assertThatThrownBy(() -> briefs.startBuild(BID, false, "me", null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage(BID + " is already being built");
    }

    /** test_a_build_that_is_still_running_stays_live */
    @Test
    void aBuildThatIsStillRunningStaysLive() throws Exception {
        long parent = build("routed", null);
        child(parent, "queued", null);
        assertThat(briefs.buildLeftNothing(task(parent))).isFalse();
        assertThat(briefs.liveBuild(BID).orElseThrow().id()).isEqualTo(parent);
        assertThatThrownBy(() -> briefs.startBuild(BID, false, "me", null)).isInstanceOf(IllegalArgumentException.class);
    }

    /** test_a_build_without_tasks_yet_stays_live */
    @Test
    void aBuildWithoutTasksYetStaysLive() throws Exception {
        long parent = build("queued", null);
        assertThat(briefs.buildLeftNothing(task(parent))).isFalse();
        assertThat(briefs.liveBuild(BID).orElseThrow().id()).isEqualTo(parent);
    }

    /** test_a_cancelled_build_does_not_hide_an_earlier_one_with_merged_work */
    @Test
    void aCancelledBuildDoesNotHideAnEarlierOneWithMergedWork() throws Exception {
        long old = build("routed", T);
        child(old, "merged", T);
        long fresh = build("cancelled", T);
        assertThat(briefs.liveBuild(BID).orElseThrow().id()).isEqualTo(old);
        assertThat(store.builds(BID).stream().map(Task::id)).containsExactly(fresh, old);
    }

    /** new: every status the page treats as "ended badly" counts, a build with a merged-and-failed mix does not (ACCEPTABLE) */
    @Test
    void everyBadEndingCountsAsNothingLeft() throws Exception {
        long parent = build("routed", T);
        for (String s : List.of("failed", "capped", "refused", "closed")) {
            child(parent, s, T);
        }
        assertThat(briefs.buildLeftNothing(task(parent))).isTrue();
        child(parent, "pr_open", null);
        assertThat(briefs.buildLeftNothing(task(parent))).isFalse();
    }

    // ---- tests/test_inbox_builds.py, class TaskLimit

    private static Brief limited(Object maxTasks) {
        return new Brief(BID, "t", "approved", "", List.of(), Map.of(), maxTasks, "p", "p/briefs/x.md", "");
    }

    /** test_the_setting_applies_when_the_brief_says_nothing */
    @Test
    void theSettingAppliesWhenTheBriefSaysNothing() {
        for (Object own : new Object[] {null, "many", -1, true}) {
            assertThat(BriefParsing.taskLimit(limited(own), 6)).isEqualTo(6);
        }
    }

    /** test_the_brief_sets_its_own_limit (also through the front matter of a file) */
    @Test
    void theBriefSetsItsOwnLimit() {
        assertThat(BriefParsing.taskLimit(limited(20), 6)).isEqualTo(20);
        assertThat(BriefParsing.taskLimit(limited(0), 6)).isZero();
        Brief parsed = BriefParsing.parseBrief(PATH, briefFile("approved", "max_tasks: 0\n"));
        assertThat(BriefParsing.taskLimit(parsed, 6)).isZero();
    }

    private static String planOf(int n) {
        StringBuilder tasks = new StringBuilder();
        for (int i = 0; i < n; i++) {
            tasks.append(i == 0 ? "" : ",").append("{\"id\":\"").append(i)
                    .append("\",\"repo\":\"homelab\",\"text\":\"do it\",\"criteria\":[\"done\"]}");
        }
        return "```plan\n{\"tasks\":[" + tasks + "]}\n```";
    }

    /** test_a_plan_over_the_limit_is_refused */
    @Test
    void aPlanOverTheLimitIsRefused() {
        assertThatThrownBy(() -> BriefParsing.parsePlan(planOf(7), List.of("homelab"), 6))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("the planner gave 7 tasks, at most 6");
    }

    /** test_limit_zero_takes_any_number_of_tasks */
    @Test
    void limitZeroTakesAnyNumberOfTasks() {
        BriefParsing.Plan plan = BriefParsing.parsePlan(planOf(25), List.of("homelab"), 0);
        assertThat(plan.isQuestion()).isFalse();
        assertThat(plan.tasks()).hasSize(25);
    }

    // ---- start_build (new: no Python test)

    /** new: start_build approves a draft first, with who and how in the commit, and marks "build without me" */
    @Test
    void startingADraftApprovesItFirst() {
        fx.product.put(PATH, briefFile("draft", ""));
        long id = briefs.startBuild(BID, true, "chris", null);
        assertThat(fx.commits).containsExactly(BID + ": approved (approved on the homelab page by chris, build without me)");
        assertThat(task(id).num("unattended")).isEqualTo(1);
        assertThat(task(id).str("text")).isEqualTo("Build " + BID + ": First playable");
        fx.product.put(PATH, briefFile("draft", ""));
        briefs.forget();
        store.update(id, TaskStore.fields("status", "cancelled"));
        briefs.startBuild(BID, false, "chris", "discord");
        assertThat(fx.commits.get(1)).isEqualTo(BID + ": approved (approved from discord by chris)");
    }

    /** new: a brief for a new project adds its repo to the inbox's list, once, only under the owner's account */
    @Test
    void aNewProjectAddsItsRepo() {
        fx.product.put(PATH, briefFile("approved", "build: {new_repo: chrisfaber95/pixel-quest}\n").replace("[homelab, other]", "[pixel-quest]"));
        briefs.startBuild(BID, false, "me", null);
        assertThat(fx.newRepos).containsExactly("pixel-quest=chrisfaber95/pixel-quest");
        Brief foreign = BriefParsing.parseBrief(PATH, briefFile("approved", "build: {new_repo: someone/other}\n"));
        assertThat(BriefParsing.newRepo(foreign, "chrisfaber95")).isNull();
        Brief unlisted = BriefParsing.parseBrief(PATH, briefFile("approved", "build: {new_repo: chrisfaber95/zzz}\n"));
        assertThat(BriefParsing.newRepo(unlisted, "chrisfaber95")).isNull();
    }

    /** new: front matter, ids and titles of load_briefs */
    @Test
    void briefFilesAreReadLikeLoadBriefs() {
        Brief b = BriefParsing.parseBrief(PATH, briefFile("approved", "priority: must\n"));
        assertThat(b.id()).isEqualTo(BID);
        assertThat(b.title()).isEqualTo("First playable");
        assertThat(b.status()).isEqualTo("approved");
        assertThat(b.priority()).isEqualTo("must");
        assertThat(b.repos()).containsExactly("homelab", "other");
        assertThat(b.project()).isEqualTo("pixel-quest");
        assertThat(BriefParsing.parseBrief("p/briefs/x.md", "---\nid: nope\n---\n")).isNull();
        assertThat(BriefParsing.parseBrief("p/briefs/x.md", "no front matter")).isNull();
        assertThat(BriefParsing.parseBrief("p/briefs/untitled.md", "---\nid: H-1234\n---\n").title()).isEqualTo("untitled");
        assertThat(BriefParsing.splitFrontmatter("---\n: : [\n---\nbody").meta()).isEmpty();
        assertThat(BriefParsing.asList("a, b,,c")).containsExactly("a", "b", "c");
    }

    // ---- setup PR (new)

    private void approvedWithSetup(SetupPr pr) {
        fx.setup = List.of(pr);
    }

    /** new: merge_setup_pr merges the designer's PR when it only changes the kit */
    @Test
    void aSetupPrThatOnlyChangesTheKitIsMerged() throws Exception {
        approvedWithSetup(new SetupPr(3, "chrisfaber95/homelab", List.of("CLAUDE.md", ".claude/agents/a.md", ".claude/skills/s/SKILL.md")));
        briefs.mergeSetupPr(BID, "chrisfaber95/homelab");
        assertThat(fx.merged).containsExactly("chrisfaber95/homelab#3");
    }

    /** new: a setup PR from a fork, or touching other files, stops the build */
    @Test
    void aSetupPrFromAForkOrWithOtherFilesIsRefused() {
        approvedWithSetup(new SetupPr(3, "evil/homelab", List.of("CLAUDE.md")));
        assertThatThrownBy(() -> briefs.mergeSetupPr(BID, "chrisfaber95/homelab")).hasMessageContaining("comes from another repo");
        approvedWithSetup(new SetupPr(4, "chrisfaber95/homelab", List.of("CLAUDE.md", "scripts/x.sh", ".github/workflows/a.yml")));
        assertThatThrownBy(() -> briefs.mergeSetupPr(BID, "chrisfaber95/homelab"))
                .hasMessageContaining("scripts/x.sh, .github/workflows/a.yml");
        approvedWithSetup(new SetupPr(5, "chrisfaber95/homelab", java.util.Collections.nCopies(100, "CLAUDE.md")));
        assertThatThrownBy(() -> briefs.mergeSetupPr(BID, "chrisfaber95/homelab")).hasMessageContaining("too many files");
        assertThat(fx.merged).isEmpty();
    }
}
