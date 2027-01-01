package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.conversation.ConversationStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** H-041: the two switches, the refusal with no task started, the task link, and the merge confirmation. */
class WorkGateTest {

    static final String CLIENTS = "{\"clients\": {"
            + "\"kitt\": {\"permissions\": [\"read\", \"write\", \"ask\", \"start_task\", \"approve\"], \"tasks_per_day\": 5},"
            + "\"kitt-assist\": {\"permissions\": [\"read\", \"write\", \"ask\", \"start_task\", \"merge\"], \"tasks_per_day\": 5}}}";

    DoorFixture f;
    WorkGate gate;
    final List<String> merged = new ArrayList<>();
    long conversationId = 7;

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(CLIENTS);
        gate = new WorkGate(f.db, f.notes, (repo, pr, sha, title) -> merged.add(repo + "#" + pr), () -> conversationId,
                () -> Set.of("chrisfaber95/homelab", "chrisfaber95/homelab-data"), f.clock);
        f.chat.attachGate(gate);
    }

    @Test
    void startingATaskLinksItToItsConversation() {
        Result r = f.chat.startTask("kitt-assist", "auto", "add a thing");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.get("task")).isNotNull(); // the id kitt replies with
        long id = ((Number) r.get("task")).longValue();
        assertThat(gate.conversationOfTask(id)).hasValue(7);
    }

    @Test
    void withRunWorkOffNoTaskIsStartedAndTheReasonIsShort() {
        f.store.setSwitch(ConversationStore.KITT_RUN_WORK, false);
        Result r = f.chat.startTask("kitt-assist", "auto", "add a thing");
        assertThat(r.status()).isEqualTo(403);
        assertThat(r.error()).contains("Kitt may run work").contains("no task is started");
        assertThat(f.tasks.tasks(10)).isEmpty();
        f.store.setSwitch(ConversationStore.KITT_RUN_WORK, true);
        assertThat(f.chat.startTask("kitt-assist", "auto", "add a thing").status()).isEqualTo(200);
        assertThat(f.tasks.tasks(10)).hasSize(1);
    }

    @Test
    void theRunWorkSwitchIsOnByDefaultAndKnown() {
        assertThat(f.store.switchOn(ConversationStore.KITT_RUN_WORK)).isTrue();
        assertThat(ConversationStore.SWITCHES).contains("kitt_run_work");
    }

    @Test
    void withTheActSwitchOffNothingIsMerged() {
        f.store.setSwitch(ConversationStore.KITT_ASSIST_ACTS, false);
        Result r = f.chat.mergePr("kitt-assist", "chrisfaber95/pixel-quest", "11");
        assertThat(r.status()).isEqualTo(403);
        assertThat(merged).isEmpty();
        assertThat(gate.pending()).isEmpty();
    }

    @Test
    void aMergeOnAProductRepoDoesNotWait() {
        Result r = f.chat.mergePr("kitt-assist", "chrisfaber95/pixel-quest", "11");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.get("waiting")).isEqualTo(false);
        assertThat(merged).containsExactly("chrisfaber95/pixel-quest#11");
    }

    @Test
    void aMergeOnHomelabWaitsAndConfirmMergesOnce() {
        Result r = f.chat.mergePr("kitt-assist", "homelab", "300");
        assertThat(r.get("waiting")).isEqualTo(true);
        assertThat(merged).isEmpty();
        assertThat(gate.pending()).hasSize(1);
        // the pending confirmation is on the conversation (and so on the chat stream)
        Map<String, Object> entry = f.kitt.entry(f.store.read(0, 10).stream().filter(e -> "merge:1".equals(e.get("ref"))).findFirst().orElseThrow());
        assertThat(entry.get("kind")).isEqualTo("approval_request");
        assertThat(entry.get("merge")).isEqualTo(gate.find(1));
        long id = ((Number) r.get("confirmation")).longValue();
        assertThat(f.kitt.mergeDecide(id, true).status()).isEqualTo(200);
        assertThat(merged).containsExactly("chrisfaber95/homelab#300");
        assertThat(f.kitt.mergeDecide(id, true).status()).isEqualTo(409); // not twice
        assertThat(merged).hasSize(1);
    }

    @Test
    void aMergeOnTheDataRepoWaitsAndNothingMergesOnCancel() {
        Result r = f.chat.mergePr("kitt-assist", "chrisfaber95/homelab-data", "5");
        assertThat(r.get("waiting")).isEqualTo(true);
        long id = ((Number) r.get("confirmation")).longValue();
        assertThat(f.kitt.mergeDecide(id, false).status()).isEqualTo(200);
        assertThat(merged).isEmpty();
        assertThat(f.kitt.mergeDecide(id, true).status()).isEqualTo(409); // a cancelled merge can't be confirmed
        assertThat(merged).isEmpty();
        assertThat(gate.find(id).get("status")).isEqualTo("cancelled");
    }

    @Test
    void aTypedYesConfirmsTheWaitingMerge() {
        f.chat.mergePr("kitt-assist", "homelab", "301");
        assertThat(gate.typedYes("what is the weather")).isFalse();
        assertThat(merged).isEmpty();
        assertThat(gate.typedYes("Yes")).isTrue();
        assertThat(merged).containsExactly("chrisfaber95/homelab#301");
        assertThat(gate.typedYes("yes")).isFalse(); // nothing waits any more
    }

    @Test
    void aTypedYesInAnotherConversationConfirmsNothing() {
        f.chat.mergePr("kitt-assist", "homelab", "302");
        conversationId = 8;
        assertThat(gate.typedYes("yes")).isFalse();
        assertThat(merged).isEmpty();
    }

    @Test
    void aPrKittOpenedIsLinkedAndATasksPrFollowsItsTask() {
        assertThat(f.chat.linkPr("kitt-assist", "chrisfaber95/pixel-quest", "11").status()).isEqualTo(200);
        assertThat(gate.conversationOfPr("pixel-quest", 11)).hasValue(7);
        assertThat(gate.conversationOfPr("pixel-quest", 12)).isEmpty();
    }

    @Test
    void theSlugAlwaysCarriesTheOwner() {
        assertThat(WorkGate.slug("homelab")).isEqualTo("chrisfaber95/homelab");
        assertThat(WorkGate.slug("a/b")).isEqualTo("a/b");
        assertThat(WorkGate.slug("a b; rm")).isNull();
    }

    @Test
    void kittListsAndDecidesTheWaitingMergesThroughItsDoor() {
        var none = DoorFixture.JSON.createObjectNode();
        f.chat.mergePr("kitt-assist", "homelab", "300");
        Result waiting = f.kitt.route("GET", "/api/merges", Map.of(), none);
        assertThat((List<?>) waiting.get("pending")).hasSize(1);
        assertThat(f.kitt.route("POST", "/api/merges/1/confirm", Map.of(), none).get("status")).isEqualTo("confirmed");
        assertThat(f.kitt.route("POST", "/api/merges/1/cancel", Map.of(), none).status()).isEqualTo(409);
        assertThat(f.kitt.route("POST", "/api/merges/99/cancel", Map.of(), none).status()).isEqualTo(404);
        assertThat(f.kitt.route("POST", "/api/merges/1/later", Map.of(), none)).as("not a route").isNull();
    }
}
