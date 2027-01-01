package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.homelab.inbox.core.BriefParsing.Brief;
import dev.homelab.inbox.core.Effects.ClaudeAnswer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The data of the Briefs page, and how brief files are read. */
class BriefListTest extends BriefsFixture {

    // ---- tests/test_inbox_builds.py, class ClaudeResult
    // The two tests of helpers.claude_result (a warning line after the JSON, no JSON) stay Python: Java never parses
    // Claude's JSON (Q7), the runner does (runner/review.py, tests/test_runner_review.py; RunnerServiceTest on the Java
    // side). Here the planner and reviewer only get the runner's result as ClaudeAnswer: see the Claude failure tests below.

    // ---- tests/test_inbox_briefs_api.py (the data of the page; the routes stay in Python)

    private BriefPages pages() {
        return new BriefPages(briefs, store, "UTC", s -> "label-" + s);
    }

    private void listing() throws Exception {
        fx.product.clear();
        fx.product.put("homelab/briefs/H-001.md", "---\nid: H-001\ntitle: Title H-001\nstatus: draft\npriority: should\nrepos: [homelab]\n---\nBody of the brief.");
        fx.product.put("homelab/briefs/H-002.md", "---\nid: H-002\ntitle: Title H-002\nstatus: approved\nrepos: [homelab]\n---\nb");
        fx.product.put("homelab/briefs/H-003.md", "---\nid: H-003\ntitle: Title H-003\nstatus: approved\nrepos: [homelab]\n---\nb");
        fx.product.put("homelab/briefs/H-004.md", "---\nid: H-004\ntitle: Title H-004\nstatus: needs-design\nrepos: [homelab]\n---\nb");
        fx.product.put("homelab/briefs/notes.md", "---\nid: nope\n---\nnot a brief");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> m, String key) {
        return (List<Map<String, Object>>) m.get(key);
    }

    /** test_list */
    @Test
    @SuppressWarnings("unchecked")
    void theListGroupsBriefsByStatusWithTheirActions() throws Exception {
        listing();
        long b = store.newBuild("H-003", "Build H-003\nmore", false, "web");
        store.update(b, TaskStore.fields("status", "routed"));
        Map<String, Object> d = pages().briefsData();
        assertThat(list(d, "drafts")).extracting(m -> m.get("id")).containsExactly("H-001");
        assertThat(list(d, "approved")).extracting(m -> m.get("id")).containsExactly("H-002", "H-003");
        assertThat(list(d, "needs_design")).extracting(m -> m.get("id")).containsExactly("H-004");
        assertThat(list(d, "drafts").get(0).get("actions")).isEqualTo(List.of("build", "build-without-me", "park"));
        assertThat(list(d, "approved").get(0).get("actions")).isEqualTo(List.of("build", "build-without-me"));
        assertThat(list(d, "approved").get(1).get("actions")).isEqualTo(List.of());
        assertThat(list(d, "approved").get(1).get("build")).isEqualTo(Map.of("id", b, "url", "/task/" + b));
        assertThat(list(d, "approved").get(0).get("build")).isNull();
        assertThat(list(d, "drafts").get(0)).doesNotContainKey("text");
        Map<String, Object> row = list(d, "builds").get(0);
        assertThat(row).containsEntry("id", b).containsEntry("label", "Inbox " + b).containsEntry("status", "routed")
                .containsEntry("status_label", "label-routed").containsEntry("what", "Build H-003");
        assertThat(list(d, "counts")).containsExactly(Map.of("status", "approved", "count", 2),
                Map.of("status", "draft", "count", 1), Map.of("status", "needs-design", "count", 1));
        assertThat(d.get("without_me")).isEqualTo(BriefPages.WITHOUT_ME);
        assertThat(d.get("error")).isNull();
        assertThat(d.get("refresh")).isEqualTo(false);
    }

    /** new: the page refreshes while a build is queued or running (overview.briefs_data "refresh") */
    @Test
    void thePageRefreshesWhileABuildIsActive() throws Exception {
        listing();
        store.newBuild("H-003", "Build H-003", false, null);
        assertThat(pages().briefsData().get("refresh")).isEqualTo(true);
    }

    /** test_unreadable_product_repo */
    @Test
    void anUnreadableProductRepoGivesAnErrorAndEmptyLists() {
        fx.productFails = new IllegalStateException("no clone");
        Map<String, Object> d = pages().briefsData();
        assertThat((String) d.get("error")).contains("no clone");
        assertThat(list(d, "drafts")).isEmpty();
        assertThat(list(d, "approved")).isEmpty();
        assertThat(list(d, "needs_design")).isEmpty();
        assertThat(list(d, "counts")).isEmpty();
    }

    /** test_one_brief and test_times_come_with_their_zone */
    @Test
    @SuppressWarnings("unchecked")
    void oneBriefComesWithItsBodyPathAndZone() throws Exception {
        listing();
        Brief b = briefs.byId("H-001", Duration.ZERO).orElseThrow();
        Map<String, Object> d = pages().briefData(b);
        Map<String, Object> view = (Map<String, Object>) d.get("brief");
        assertThat(view.get("text")).isEqualTo("Body of the brief.");
        assertThat(view.get("path")).isEqualTo("homelab/briefs/H-001.md");
        assertThat(d.get("error")).isNull();
        assertThat(d.get("timezone")).isEqualTo("UTC");
        assertThat(pages().briefsData().get("timezone")).isEqualTo("UTC");
    }

    /** test_unknown_brief (the 404 is the route's; here the lookup finds nothing) */
    @Test
    void anUnknownBriefIsNotFound() throws Exception {
        listing();
        assertThat(briefs.byId("H-999", Duration.ZERO)).isEmpty();
    }

    /** test_a_failed_build_is_400_with_the_reason (the reason is the exception text the route turns into a 400) */
    @Test
    void aBuildThatCannotStartSaysWhy() throws Exception {
        long live = build("queued", null);
        assertThat(live).isPositive();
        assertThatThrownBy(() -> briefs.startBuild(BID, true, "me", null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage(BID + " is already being built");
        fx.product.put(PATH, briefFile("parked", ""));
        CoreFixture.clearBuilds(db);
        assertThatThrownBy(() -> briefs.startBuild(BID, false, "me", null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage(BID + " is not an approved brief on main of the product repo");
    }

    /** test_park_redirects_to_the_briefs_page (the redirect is the route's; here: parking commits the new status) */
    @Test
    void parkingADraftCommitsTheNewStatusAndKeepsTheComment() {
        fx.product.put(PATH, briefFile("draft", ""));
        briefs.setStatus(BID, "parked", "parked on the homelab page by me");
        assertThat(fx.product.get(PATH)).contains("status: parked   # draft | approved");
        assertThat(fx.commits).containsExactly(BID + ": parked (parked on the homelab page by me)");
        assertThat(briefs.byId(BID, Duration.ofSeconds(60)).orElseThrow().status()).isEqualTo("parked");
    }

    /** new: only a draft can be parked or approved from the page */
    @Test
    void onlyADraftCanChangeStatus() {
        assertThatThrownBy(() -> briefs.setStatus(BID, "parked", "x")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage(BID + " is not a draft on main of the product repo");
        assertThat(fx.commits).isEmpty();
    }
}
