package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.BriefParsing.Brief;
import dev.homelab.inbox.core.Effects.ClaudeAnswer;
import dev.homelab.inbox.core.Effects.SetupPr;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The planner turns a brief into tasks, asks, or fails with a reason. */
class BriefPlannerTest extends BriefsFixture {

    // ---- planner (new: plan_task has no Python test; parse_plan only through TaskLimit)

    /** new: the planner turns a plan into queued child tasks with criteria and order, and the build becomes routed */
    @Test
    void thePlannerMakesChildTasks() throws Exception {
        long id = planTask();
        fx.setup = List.of(new SetupPr(3, "chrisfaber95/homelab", List.of("CLAUDE.md")));
        fx.planAnswer = new ClaudeAnswer(true, plan(TWO_TASKS), "");
        rounds.planTask(id);
        Task p = task(id);
        assertThat(p.status()).isEqualTo("routed");
        assertThat(p.num("rounds")).isEqualTo(1);
        assertThat(p.str("note")).isEqualTo("Needs you (no task covers it): check on the hardware");
        List<Task> kids = store.children(id);
        assertThat(kids).hasSize(2);
        assertThat(kids.get(0).repo()).isEqualTo("homelab");
        assertThat(kids.get(0).status()).isEqualTo("queued");
        assertThat(kids.get(0).has("after_task")).isFalse();
        assertThat(kids.get(1).num("after_task")).isEqualTo((int) kids.get(0).id());
        assertThat(kids.get(1).str("reason")).isEqualTo("planned from " + BID);
        assertThat(kids.get(1).str("brief")).isEqualTo(BID);
        assertThat(kids.get(1).str("criteria")).isEqualTo("[\"c2\",\"c3\"]");
        assertThat(kids.get(1).str("text")).startsWith("second\n\nAcceptance criteria for this task:\n- c2\n- c3\n\n"
                + "This task is part of brief " + BID + " (First playable), build #7. Touch only this repo. "
                + "Do only this task: the other tasks of this build do the rest of the brief.")
                .contains("The other tasks:\n- (homelab) first\n\nThe full brief, for context only (not a to-do list):\n\n")
                .doesNotContain("- (other) second")
                .endsWith("Body of the brief.");
        assertThat(kids.get(0).str("text")).contains("The other tasks:\n- (other) second\n\n").doesNotContain("- (homelab) first");
        assertThat(fx.merged).containsExactly("chrisfaber95/homelab#3");
        assertThat(fx.systems.get(0)).contains("at most 6 tasks").contains("- homelab [CI: none yet]")
                .contains("within\n80 turns or 30 minutes").doesNotContain("{cap}", "{repos}")
                .contains("tasks don't overlap: no two tasks change the\nsame file unless one comes \"after\" the other")
                .contains("the docs of a change go in the task that makes the change");
        assertThat(fx.prompts.get(0)).startsWith("The brief (" + PATH + " in the product repo):\n\n---\nid: " + BID);
        assertThat(fx.notifications).isEmpty();
        assertThat(fx.logs).contains("t7 planner started for " + BID, "t7 planned: #" + kids.get(0).id() + " (homelab), #"
                + kids.get(1).id() + " (other)");
    }

    /** new (H-029 follow-up): each task is told about every other task of its build, by repo and title */
    @Test
    void eachTaskIsToldAboutTheOtherTasks() {
        List<BriefParsing.PlannedTask> three = List.of(
                new BriefParsing.PlannedTask("a", "homelab", "Move the styles", "Move the styles. Then more detail.", List.of("c1"), null),
                new BriefParsing.PlannedTask("b", "homelab", "Remove the old route", "Remove the old route.\nSecond line.", List.of("c2"), "a"),
                new BriefParsing.PlannedTask("c", "other", "Update the docs", "Update the docs. " + "x".repeat(300), List.of("c3"), "b"));
        String forB = BriefPlanner.siblings(three, three.get(1));
        assertThat(forB).startsWith("Do only this task:").contains("Don't do their work")
                .contains("- (homelab) Move the styles\n- (other) Update the docs\n\n")
                .doesNotContain("Remove the old route", "more detail", "xxx");
        assertThat(BriefPlanner.siblings(three, three.get(0))).contains("- (homelab) Remove the old route\n")
                .doesNotContain("Move the styles");
        assertThat(BriefPlanner.siblings(List.of(three.get(0)), three.get(0))).isEmpty();
    }

    /** new (H-030): every text began with the same reference to the brief; the titles keep the names apart */
    @Test
    void theTitleIsTheNameOfEachTaskEvenWhenTheTextsBeginAlike() throws Exception {
        long id = planTask();
        String same = "Brief H-014 (product repo, homelab/briefs/H-014-first-playable.md): ";
        fx.planAnswer = new ClaudeAnswer(true, plan("{\"tasks\":["
                + "{\"id\":\"a\",\"repo\":\"homelab\",\"title\":\"Add the webhook receiver\",\"text\":\"" + same + "add it.\",\"criteria\":[\"c1\"]},"
                + "{\"id\":\"b\",\"repo\":\"homelab\",\"title\":\"Gate the deploy on green CI\",\"text\":\"" + same + "gate it.\",\"criteria\":[\"c2\"]}]}"), "");
        rounds.planTask(id);
        List<Task> kids = store.children(id);
        assertThat(kids.get(0).str("text")).startsWith("Add the webhook receiver\n\n" + same + "add it.")
                .contains("The other tasks:\n- (homelab) Gate the deploy on green CI\n\n");
        assertThat(kids.get(1).str("text")).startsWith("Gate the deploy on green CI\n\n")
                .contains("- (homelab) Add the webhook receiver\n");
        assertThat(fx.systems.get(0)).contains("\"title\": \"what this task does, at most 70 characters")
                .contains("neither title nor text starts with the brief's id");
    }

    /** new (H-030): a missing title falls back to the text's first line; a title is one line of at most 70 characters */
    @Test
    void aMissingTitleIsTheFirstLineAndATitleIsCut() {
        BriefParsing.Plan p = BriefParsing.parsePlan(plan("{\"tasks\":["
                + "{\"id\":\"a\",\"repo\":\"homelab\",\"text\":\"Do this\\nand more\",\"criteria\":[\"c\"]},"
                + "{\"id\":\"b\",\"repo\":\"homelab\",\"title\":\"  two\\n lines " + "t".repeat(80) + "\",\"text\":\"x\",\"criteria\":[\"c\"]}]}"),
                List.of("homelab"), 6);
        assertThat(p.tasks().get(0).title()).isEqualTo("Do this");
        assertThat(p.tasks().get(1).title()).startsWith("two lines ttt").hasSize(70);
    }

    /** new: a brief with max_tasks 0 tells the planner to make as many tasks as it needs */
    @Test
    void aBriefWithoutALimitTellsThePlannerSo() throws Exception {
        fx.product.put(PATH, briefFile("approved", "max_tasks: 0\n"));
        long id = planTask();
        fx.planAnswer = new ClaudeAnswer(true, plan(TWO_TASKS), "");
        rounds.planTask(id);
        assertThat(fx.systems.get(0)).contains("as many tasks as the brief needs, each as small as it can be");
    }

    /** new: a question from the planner waits for the user, goes to the conversation and is notified without storing twice */
    @Test
    void aQuestionFromThePlannerWaits() throws Exception {
        long id = planTask();
        fx.planAnswer = new ClaudeAnswer(true, plan("{\"question\":\"Which repo?\"}"), "");
        rounds.planTask(id);
        assertThat(task(id).status()).isEqualTo("waiting");
        assertThat(task(id).str("question")).isEqualTo("Which repo?");
        assertThat(fx.notes).containsExactly("question|Which repo?|task:7");
        assertThat(fx.notifications).containsExactly("Inbox 7: question about " + BID + "|Which repo?|" + BASE + "/task/7|false");
        assertThat(store.children(id)).isEmpty();
    }

    /** new: after the user's answer the planner gets it with its own question, and the setup PRs are not merged again */
    @Test
    void theAnswerGoesBackToThePlanner() throws Exception {
        long id = planTask("rounds", "1", "question", "Which repo?", "pending_input", "homelab");
        fx.setup = List.of(new SetupPr(3, "chrisfaber95/homelab", List.of("CLAUDE.md")));
        fx.planAnswer = new ClaudeAnswer(true, plan(TWO_TASKS), "");
        rounds.planTask(id);
        assertThat(fx.prompts.get(0)).endsWith("\n\nYou asked earlier: Which repo?\nhomelab");
        assertThat(fx.merged).isEmpty();
        assertThat(task(id).num("rounds")).isEqualTo(2);
        assertThat(task(id).has("question")).isFalse();
    }

    /** new: a bad plan, a Claude error, a brief that is no longer approved and a refused setup PR all fail the build with a notification */
    @Test
    void whatGoesWrongFailsTheBuildWithTheReason() throws Exception {
        long id = planTask();
        fx.planAnswer = new ClaudeAnswer(true, "no block", "");
        rounds.planTask(id);
        assertThat(task(id).status()).isEqualTo("failed");
        assertThat(task(id).str("note")).isEqualTo("the planner gave no plan block");
        assertThat(task(id).has("ended")).isTrue();
        assertThat(fx.notifications).containsExactly("Inbox 7 failed|the planner gave no plan block|" + BASE + "/task/7|true");

        fx.notifications.clear();
        long b = 8;
        CoreFixture.insert(db, b, "brief", "queued", "brief", BID);
        fx.planAnswer = new ClaudeAnswer(false, "model unknown", "boom");
        rounds.planTask(b);
        assertThat(task(b).str("note")).isEqualTo("Claude: model unknown");

        long c = 9;
        CoreFixture.insert(db, c, "brief", "queued", "brief", BID);
        fx.product.put(PATH, briefFile("parked", ""));
        briefs.forget();
        rounds.planTask(c);
        assertThat(task(c).str("note")).isEqualTo(BID + " is no longer an approved brief on main of the product repo");

        long d = 10;
        CoreFixture.insert(db, d, "brief", "queued", "brief", BID);
        fx.product.put(PATH, briefFile("approved", "").replace("[homelab, other]", "[nowhere]"));
        briefs.forget();
        rounds.planTask(d);
        assertThat(task(d).str("note")).isEqualTo("none of the brief's repos (nowhere) is in the inbox's list");

        long e = 11;
        CoreFixture.insert(db, e, "brief", "queued", "brief", BID);
        fx.product.put(PATH, briefFile("approved", ""));
        briefs.forget();
        fx.setup = List.of(new SetupPr(3, "evil/homelab", List.of("CLAUDE.md")));
        rounds.planTask(e);
        assertThat(task(e).str("note")).contains("comes from another repo");
        assertThat(fx.notifications).hasSize(4);
        assertThat(fx.calls()).noneMatch(c2 -> c2.startsWith("merge "));
    }
}
