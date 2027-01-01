package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.homelab.inbox.core.BriefParsing.Brief;
import dev.homelab.inbox.core.Effects.ClaudeAnswer;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The review of a PR against the criteria of its brief, and what happens with the answer. */
class BriefPrReviewTest extends BriefsFixture {

    // ---- brief review: tests/test_runner_review.py, test_review_pr_reads_the_runner_result

    private static String review(String... rows) {
        return "```review\n{\"summary\":\"all fine\",\"criteria\":[" + String.join(",", rows) + "]}\n```";
    }

    private static String row(String criterion, String verdict) {
        return "{\"criterion\":\"" + criterion + "\",\"verdict\":\"" + verdict + "\",\"note\":\"n\"}";
    }

    private long prTask(String... columns) throws Exception {
        long id = 5;
        String[] cols = new String[columns.length + 12];
        String[] base = {"brief", BID, "criteria", "[\"c\"]", "pr_number", "3", "pr_url", "https://github.com/o/r/pull/3",
                "summary", "did it"};
        System.arraycopy(base, 0, cols, 0, base.length);
        System.arraycopy(columns, 0, cols, base.length, columns.length);
        String[] used = java.util.Arrays.copyOf(cols, base.length + columns.length);
        CoreFixture.insert(db, id, "homelab", "pr_open", used);
        return id;
    }

    /** test_review_pr_reads_the_runner_result: a passing result gives review_ok 1, a failed runner gives review_ok 0 */
    @Test
    void theReviewReadsTheRunnersResult() throws Exception {
        long id = prTask();
        fx.reviewAnswer = new ClaudeAnswer(true, review(row("c", "pass")), "");
        rounds.reviewPr(id, "cache");
        assertThat(task(id).num("review_ok")).isEqualTo(1);
        assertThat(task(id).str("review")).isEqualTo("1 of 1 criteria met. all fine");
        fx.reviewAnswer = new ClaudeAnswer(false, "", "boom");
        rounds.reviewPr(id, "cache");
        assertThat(task(id).num("review_ok")).isZero();
        assertThat(task(id).str("review")).isEqualTo("brief review failed: Claude: boom");
    }

    /** new: a review is posted as a PR comment and the user is notified when the inbox does not merge it itself */
    @Test
    void aPassedReviewIsCommentedAndNotified() throws Exception {
        long id = prTask();
        fx.reviewAnswer = new ClaudeAnswer(true, review(row("c1", "pass"), row("c2", "ci")), "");
        rounds.reviewPr(id, "cache");
        assertThat(task(id).num("review_ok")).isEqualTo(2);
        assertThat(fx.comments).containsExactly("**Brief review** (" + BID + ", round 1): all fine\n\n- ✅ c1: n\n- 🧪 c2: n"
                + "\n\n<!-- homelab-inbox review -->");
        assertThat(fx.notifications).containsExactly("Inbox 5: PR #3|did it\n2 of 2 criteria met. all fine|https://github.com/o/r/pull/3|true");
        assertThat(fx.calls()).noneMatch(c -> c.startsWith("merge "));
    }

    /** new: a miss sends the task back once (queued again with what was missed), the second miss waits for the user */
    @Test
    void aMissSendsTheTaskBackOnce() throws Exception {
        long id = prTask("ended", "2026-11-18T09:00:00+00:00");
        fx.reviewAnswer = new ClaudeAnswer(true, review(row("c1", "pass"), row("c2", "miss"), row("c3", "unclear")), "");
        rounds.reviewPr(id, "cache");
        Task t = task(id);
        assertThat(t.status()).isEqualTo("queued");
        assertThat(t.num("reviews")).isEqualTo(1);
        assertThat(t.has("ended")).isFalse();
        assertThat(t.has("review_ok")).isFalse();
        assertThat(t.str("review")).isEqualTo("1 of 3 criteria met, missed: c2, can't be judged from the diff: c3. all fine");
        assertThat(t.str("pending_input")).startsWith("The brief reviewer found these acceptance criteria not met:\n\n- c2: n\n\n")
                .contains("end with DONE: again");
        assertThat(fx.notifications).isEmpty();
        // the rework round ends with a PR again: no second rework, the user decides
        store.update(id, TaskStore.fields("status", "pr_open"));
        rounds.reviewPr(id, "cache");
        assertThat(task(id).num("review_ok")).isZero();
        assertThat(task(id).num("reviews")).isEqualTo(1);
        assertThat(fx.notifications).hasSize(1);
        assertThat(fx.comments.get(1)).contains("round 2");
    }

    /** new: in a build without me a passing product-repo PR is left to the merger (no notification); homelab always waits */
    @Test
    void aBuildWithoutMeMergesProductRepoPrsItself() throws Exception {
        long parent = build("routed", null);
        store.update(parent, TaskStore.fields("unattended", 1));
        long id = 20;
        CoreFixture.insert(db, id, "other", "pr_open", "brief", BID, "criteria", "[\"c\"]", "pr_number", "4", "parent", "" + parent);
        fx.reviewAnswer = new ClaudeAnswer(true, review(row("c", "pass")), "");
        rounds.reviewPr(id, "cache");
        assertThat(task(id).num("review_ok")).isEqualTo(1);
        assertThat(briefs.mergesItself(task(id))).isTrue();
        assertThat(fx.notifications).isEmpty();
        long home = 21;
        CoreFixture.insert(db, home, "homelab", "pr_open", "brief", BID, "criteria", "[\"c\"]", "pr_number", "5", "parent", "" + parent);
        rounds.reviewPr(home, "cache");
        assertThat(briefs.mergesItself(task(home))).isFalse();
        assertThat(fx.notifications).hasSize(1);
        assertThat(fx.notifications.get(0)).contains("Build without me: this PR waits for you (homelab)");
        long failed = 22;
        CoreFixture.insert(db, failed, "other", "pr_open", "brief", BID, "criteria", "[\"c\"]", "pr_number", "6", "parent", "" + parent);
        fx.reviewAnswer = new ClaudeAnswer(true, review(row("c", "miss")), "");
        store.update(failed, TaskStore.fields("reviews", 1));
        rounds.reviewPr(failed, "cache");
        assertThat(fx.notifications.get(1)).contains("missed: c. all fine. Build without me: this PR waits for you")
                .doesNotContain("(homelab)");
    }

    /** new: merges_itself needs a brief task with a parent, a product repo and a passed review (review_ok 1 or 2) */
    @Test
    void mergesItselfNeedsEveryCondition() throws Exception {
        long parent = build("routed", null);
        store.update(parent, TaskStore.fields("unattended", 1));
        long plain = 30;
        CoreFixture.insert(db, plain, "other", "pr_open", "brief", BID, "parent", "" + parent, "review_ok", "0");
        assertThat(briefs.mergesItself(task(plain))).isFalse();
        store.update(plain, TaskStore.fields("review_ok", 2));
        assertThat(briefs.mergesItself(task(plain))).isTrue();
        store.update(parent, TaskStore.fields("unattended", 0));
        assertThat(briefs.mergesItself(task(plain))).isFalse();
        long loose = 31;
        CoreFixture.insert(db, loose, "other", "pr_open", "review_ok", "1");
        assertThat(briefs.mergesItself(task(loose))).isFalse();
        assertThat(briefs.mergesItself(null)).isFalse();
    }

    /** new: the reviewer gets code, then docs, without lockfiles; a long diff is cut; left-out files are named */
    @Test
    void theReviewerDiffLeavesOutLockfilesAndPutsDocsLast() throws Exception {
        long id = prTask();
        fx.changed = List.of("README.md", "src/a.ts", "package-lock.json", "web/dist/app.js", "docs/x.txt", "tests/fixtures/a.json",
                "go.sum", "src/app.min.js");
        fx.diffText = "x".repeat(100);
        fx.reviewAnswer = new ClaudeAnswer(true, review(row("c", "pass")), "");
        rounds.reviewPr(id, "cache");
        assertThat(fx.diffGroups).containsExactly(List.of("src/a.ts"), List.of("README.md", "docs/x.txt"));
        assertThat(fx.prompts.get(0)).contains("Acceptance criteria of this task:\n- c\n\nThe task as given:\n\ntext 5\n\n"
                + "Provided by the tasks this task waits for:\n(none)\n\nThe diff of PR #3:\n\n" + "x".repeat(200) + "\n\nLeft out of this diff (lockfiles and generated files): "
                + "package-lock.json, web/dist/app.js, tests/fixtures/a.json, go.sum, src/app.min.js");
        Briefs small = new Briefs(store, fx, fx, fx, fx, fx, new Briefs.Settings("o/p", "o", 6, 80, 30, 150, 1), clock);
        BriefRounds cutting = new BriefRounds(store, small, fx, fx, fx, fx, fx, fx, fx, fx, fx, cancellations, BASE);
        fx.prompts.clear();
        fx.diffText = "y".repeat(100);
        cutting.reviewPr(id, "cache");
        assertThat(fx.prompts.get(0)).contains("y".repeat(150) + "\n[diff cut off at 150 characters]");
    }

    /** new (H-029 follow-up): an "outside" note is shown on the PR but is no miss: no rework, and it still merges itself */
    @Test
    void anOutsideNoteIsShownButIsNoMiss() throws Exception {
        long parent = build("routed", null);
        store.update(parent, TaskStore.fields("unattended", 1));
        long id = 40;
        CoreFixture.insert(db, id, "other", "pr_open", "brief", BID, "criteria", "[\"c\"]", "pr_number", "4", "parent", "" + parent);
        fx.reviewAnswer = new ClaudeAnswer(true, "```review\n{\"summary\":\"all fine\",\"criteria\":[" + row("c", "pass")
                + "],\"outside\":[\"docs/a.md: the docs task does this\"]}\n```", "");
        rounds.reviewPr(id, "cache");
        Task t = task(id);
        assertThat(t.status()).isEqualTo("pr_open");
        assertThat(t.num("reviews")).isZero();
        assertThat(t.num("review_ok")).isEqualTo(1);
        assertThat(briefs.mergesItself(t)).isTrue();
        assertThat(t.str("review")).isEqualTo("1 of 1 criteria met. all fine. Outside this task: docs/a.md: the docs task does this");
        assertThat(fx.comments).containsExactly("**Brief review** (" + BID + ", round 1): all fine\n\n- ✅ c: n"
                + "\n\n⚠️ Outside this task (a note, not a miss):\n- docs/a.md: the docs task does this"
                + "\n\n<!-- homelab-inbox review -->");
        assertThat(BriefReview.SYSTEM).contains("\"outside\" lists changes in the diff that serve none of this task's criteria")
                .contains("It never changes a\ncriterion's verdict");
    }

    /** new: the reviewer's "outside" list is optional, cut per entry, capped at 10 and skips empty entries */
    @Test
    void theOutsideListIsOptional() {
        assertThat(BriefReview.parse(review(row("c", "pass"))).outside()).isEmpty();
        StringBuilder many = new StringBuilder("\"\", \"" + "o".repeat(400) + "\"");
        for (int i = 0; i < 12; i++) {
            many.append(", \"x").append(i).append("\"");
        }
        BriefReview r = BriefReview.parse("```review\n{\"criteria\":[" + row("c", "pass") + "],\"outside\":["
                + many + "]}\n```");
        assertThat(r.outside()).hasSize(10);
        assertThat(r.outside().get(0)).hasSize(300);
        assertThat(r.outside().get(1)).isEqualTo("x0");
        assertThat(BriefReview.parse("```review\n{\"criteria\":[" + row("c", "pass") + "],\"outside\":\"x\"}\n```")
                .outside()).isEmpty();
    }

    /** new: parse_review rules: no block, no criteria, unknown verdicts become unclear, long text is cut */
    @Test
    void theReviewIsChecked() {
        assertThatThrownBy(() -> BriefReview.parse("x")).hasMessage("the reviewer gave no review block");
        assertThatThrownBy(() -> BriefReview.parse("```review\n{\"criteria\":[]}\n```")).hasMessage("the reviewer judged no criteria");
        BriefReview r = BriefReview.parse(review("{\"criterion\":\"c\",\"verdict\":\"PASS\"}",
                "{\"criterion\":\"d\",\"verdict\":\"maybe\",\"note\":\"" + "n".repeat(400) + "\"}", "{\"criterion\":\"e\"}", "\"junk\""));
        assertThat(r.rows()).extracting(BriefReview.Row::verdict).containsExactly("pass", "unclear", "unclear");
        assertThat(r.rows().get(1).note()).hasSize(300);
        assertThat(r.summary()).isEqualTo("all fine");
    }

    // ---- H-042: the reviewer rejects calls to things that are not on main and not provided earlier in the chain

    private static final String CALLS_CRITERION = BriefReview.CALLS_CRITERION;

    private static String reviewWithCalls(String calls) {
        return "```review\n{\"summary\":\"all fine\",\"criteria\":[" + row("c", "pass") + "],\"calls\":[" + calls + "]}\n```";
    }

    private static String call(String call, String where) {
        return "{\"call\":\"" + call + "\",\"where\":\"" + where + "\",\"note\":\"n\"}";
    }

    /** A task 4 that provides a route, and the PR task 5 that waits for it. */
    private long chainedPrTask() throws Exception {
        CoreFixture.insert(db, 4, "homelab", "merged", "brief", BID);
        store.update(4, TaskStore.fields("text", "api\n\nContract of this task:\nProvides: GET /api/own-setup\nProvides: sse: setup-changed\n\nrest"));
        return prTask("after_task", "4");
    }

    @Test
    void aCallToAMissingRouteThatNoEarlierTaskProvidesIsAMiss() throws Exception {
        long id = chainedPrTask();
        fx.changed = List.of("src/a.ts");
        fx.diffText = "+ fetch('/api/missing-thing')";
        fx.reviewAnswer = new ClaudeAnswer(true, reviewWithCalls(call("GET /api/missing-thing", "missing")), "");
        rounds.reviewPr(id, "cache");
        Task t = task(id);
        // the usual one automatic round back, with the miss as its reason
        assertThat(t.status()).isEqualTo("queued");
        assertThat(t.num("reviews")).isEqualTo(1);
        assertThat(t.str("pending_input")).contains(CALLS_CRITERION).contains("GET /api/missing-thing");
        assertThat(fx.comments.get(0)).contains("❌ " + CALLS_CRITERION);
        // the reviewer was shown the diff and what the chain provides
        assertThat(fx.prompts.get(0)).contains("fetch('/api/missing-thing')")
                .contains("- GET /api/own-setup (task #4)").contains("- sse: setup-changed (task #4)");
        // after the round back the PR comes again: now the user decides
        store.update(id, TaskStore.fields("status", "pr_open"));
        rounds.reviewPr(id, "cache");
        assertThat(task(id).num("review_ok")).isZero();
        assertThat(task(id).num("reviews")).isEqualTo(1);
    }

    @Test
    void aCallToARouteOnMainOrFromAnEarlierTaskIsFine() throws Exception {
        long id = chainedPrTask();
        fx.changed = List.of("src/a.ts");
        fx.diffText = "+ fetch('/api/own-setup'); fetch('/api/overview')";
        fx.reviewAnswer = new ClaudeAnswer(true, reviewWithCalls(call("GET /api/own-setup", "chain") + ","
                + call("GET /api/overview", "main")), "");
        rounds.reviewPr(id, "cache");
        assertThat(task(id).num("review_ok")).isEqualTo(1);
        assertThat(task(id).str("review")).startsWith("2 of 2 criteria met");
        assertThat(fx.comments.get(0)).contains("✅ " + CALLS_CRITERION);
        assertThat(fx.prompts.get(0)).contains("- GET /api/own-setup (task #4)");
    }

    @Test
    void aReviewWithoutCallsHasNoCallsRow() throws Exception {
        long id = prTask();
        fx.reviewAnswer = new ClaudeAnswer(true, reviewWithCalls(""), "");
        rounds.reviewPr(id, "cache");
        assertThat(task(id).str("review")).startsWith("1 of 1 criteria met");
    }

    @Test
    void theContractIsInTheTaskTextAndReadBack() {
        BriefParsing.PlannedTask a = new BriefParsing.PlannedTask("a", "homelab", "Make the API", "t", List.of("c"), "",
                List.of("GET /api/x", "cli: tool"), List.of());
        BriefParsing.PlannedTask b = new BriefParsing.PlannedTask("b", "kitt", "Use it", "t", List.of("c"), "a", List.of(),
                List.of(new BriefParsing.Need("GET /api/x", "a"), new BriefParsing.Need("GET /api/y", "main")));
        String block = BriefRounds.contract(List.of(a, b), a);
        assertThat(BriefRounds.providesOf("text\n\n" + block + "more")).containsExactly("GET /api/x", "cli: tool");
        assertThat(BriefRounds.contract(List.of(a, b), b))
                .contains("Needs: GET /api/x [provided by task a (Make the API)]").contains("Needs: GET /api/y [on main]");
        assertThat(BriefRounds.providesOf("no contract here")).isEmpty();
    }
}
