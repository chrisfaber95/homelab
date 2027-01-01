package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.announce.AnnounceSettings;
import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.core.Task;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.events.EventKind;
import dev.homelab.inbox.events.FakeEventFeed;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The offers of an announcement and the announcer's routes of kitt's door (H-035, H-036); none of it calls Claude. */
class AnnouncerRoutesTest extends AnnouncerSetup {

    // --- offers -------------------------------------------------------------------------------------------------------

    private Map<String, Object> announce(String id, EventKind kind, Map<String, Object> payload) {
        real(id, kind, payload);
        settle();
        return of(id);
    }

    private Result offer(Map<String, Object> a, String confirm, String answer) {
        Map<?, ?> o = (Map<?, ?>) ((List<?>) a.get("offers")).get(0);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("announcement", a.get("id"));
        b.put("offer", o.get("id"));
        if (confirm != null) {
            b.put("confirm", confirm);
        }
        if (answer != null) {
            b.put("answer", answer);
        }
        return f.kitt.route("POST", "/api/offers", Map.of(), DoorFixture.JSON.valueToTree(b));
    }

    @Test
    void aFailedTaskOffersRetryAndItRunsOnlyAfterAnExplicitConfirm() {
        openTab();
        long id = f.tasks.newTask("homelab", "do it", "page");
        f.tasks.update(id, TaskStore.fields("status", "failed"));
        Map<String, Object> a = announce("task:" + id + ":failed", EventKind.TASK_FAILED,
                Map.of("task", id, "repo", "homelab", "build", false, "title", "do it"));
        assertThat(a.get("text").toString()).endsWith("Shall I retry it?");
        assertThat(a.get("remark")).isNull();
        assertThat(((Map<?, ?>) ((List<?>) a.get("offers")).get(0)).get("action")).isEqualTo("retry");

        assertThat(offer(a, null, null).status()).isEqualTo(400);
        assertThat(offer(a, "maybe", null).status()).isEqualTo(400);
        assertThat(offer(a, "voice", "yes").status()).isEqualTo(403);  // the voice switch is off by default
        assertThat(f.tasks.get(id).get().status()).isEqualTo("failed");  // nothing ran

        assertThat(offer(a, "tap", null).status()).isEqualTo(200);
        assertThat(f.tasks.get(id).get().status()).isEqualTo("queued");
        assertThat(offer(a, "tap", null).status()).isEqualTo(409);  // taken once
    }

    @Test
    void aSpokenYesConfirmsOnlyWhenApprovingByVoiceIsOn() {
        openTab();
        long id = f.tasks.newTask("homelab", "do it", "page");
        f.tasks.update(id, TaskStore.fields("status", "failed"));
        Map<String, Object> a = announce("task:" + id + ":failed", EventKind.TASK_FAILED,
                Map.of("task", id, "repo", "homelab", "build", true, "title", "H-035"));
        voice.setApproveByVoice(true);
        assertThat(offer(a, "voice", "maybe").status()).isEqualTo(403);
        assertThat(offer(a, "voice", null).status()).isEqualTo(403);
        assertThat(f.tasks.get(id).get().status()).isEqualTo("failed");
        assertThat(offer(a, "voice", "yes").status()).isEqualTo(200);
        assertThat(f.tasks.get(id).get().status()).isEqualTo("queued");
    }

    @Test
    void aFailedDeployOffersARevertPrThatStartsAnInboxTask() {
        openTab();
        Map<String, Object> a = announce("deploy:kitt:abc:1", EventKind.DEPLOY_FAILED,
                Map.of("repo", "kitt", "slug", "chrisfaber95/kitt", "sha", "abc123", "message", "build failed"));
        assertThat(a.get("text").toString()).contains("I can prepare a revert PR");
        assertThat(((Map<?, ?>) ((List<?>) a.get("offers")).get(0)).get("action")).isEqualTo("revert_pr");
        int before = f.tasks.countFromSince("kitt", "2000-01-01T00:00:00+00:00");
        assertThat(offer(a, null, null).status()).isEqualTo(400);
        assertThat(f.tasks.countFromSince("kitt", "2000-01-01T00:00:00+00:00")).isEqualTo(before);
        Result r = offer(a, "tap", null);
        assertThat(r.status()).isEqualTo(200);
        Task t = f.tasks.get(((Number) r.get("task")).longValue()).get();
        assertThat(t.str("text")).contains("revert", "abc123", "do not merge");
        assertThat(t.str("source")).isEqualTo("kitt");
    }

    @Test
    void aWaitingBriefOffersOpenItAndNeverApprovesByItself() {
        openTab();
        Map<String, Object> a = announce("brief:H-018:waiting", EventKind.BRIEF_WAITING, Map.of("brief", "H-018", "title", "Kitt"));
        assertThat(a.get("text").toString()).isEqualTo("H-018 is waiting for your approval. Shall I open it?");
        assertThat(offer(a, null, null).status()).isEqualTo(400);
        Result r = offer(a, "tap", null);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.get("brief")).isEqualTo("H-018");
        assertThat(f.briefs.commits).isEmpty();  // the approval and its confirm are the existing ones
    }

    @Test
    void anUnknownOfferRunsNothing() {
        Map<String, Object> a = announce("deploy:kitt:abc:1", EventKind.DEPLOY_FAILED, Map.of("repo", "kitt"));
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("announcement", a.get("id"));
        b.put("offer", "retry:task:1:failed");
        b.put("confirm", "tap");
        assertThat(f.kitt.route("POST", "/api/offers", Map.of(), DoorFixture.JSON.valueToTree(b)).status()).isEqualTo(404);
    }

    // --- no Claude, and the routes --------------------------------------------------------------------------------------

    @Test
    void announcementsAndTheGreetingMakeNoCall() {
        long before = f.shadow.calls().size() + f.notified.calls().size();
        openTab();
        for (EventKind k : EventKind.values()) {
            feed.inject(k, null, null);
            real("real:" + k, k, FakeEventFeed.sample(k));
            settle();
        }
        announcer.greeting("nl");
        assertThat(f.shadow.calls().size() + f.notified.calls().size()).isEqualTo(before);
    }

    @Test
    void theRoutesAreKittsOwnAndFollowItsPermissions() {
        JsonNode none = DoorFixture.JSON.createObjectNode();
        assertThat(f.kitt.route("GET", "/api/greeting", Map.of(), none).status()).isEqualTo(200);
        Result list = f.kitt.route("GET", "/api/announcements", Map.of(), none);
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.get("settings")).isNotNull();
        f.setClients(KittDoorTest.clients(List.of("read")));
        assertThat(f.kitt.route("POST", "/api/announcements/settings", Map.of(), none).status()).isEqualTo(403);
        assertThat(KittStreams.PATHS).containsEntry("/api/announcements/stream", "announce");
    }

    // --- kitt's own actions (H-036): the routes kitt calls ------------------------------------------------------------

    JsonNode json(String text) throws Exception {
        return DoorFixture.JSON.readTree(text);
    }

    @Test
    void theRulesNowAreReadForKitt() {
        Result r = f.kitt.route("GET", "/api/announcements/state", Map.of(), DoorFixture.JSON.createObjectNode());
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.get("speaks_up")).isEqualTo(true);
        assertThat(r.get("daily_cap")).isEqualTo(Announcer.CAP);
        assertThat(r.get("spoken_today")).isEqualTo(0);
        assertThat(r.get("quiet_active")).isEqualTo(false);
        assertThat(settings.setQuiet("1h")).isTrue();
        assertThat(f.kitt.route("GET", "/api/announcements/state", Map.of(), DoorFixture.JSON.createObjectNode()).get("quiet_active")).isEqualTo(true);
    }

    @Test
    void anOwnMessageForKittGoesDownTheStreamAndIsSpokenWithinTheRules() throws Exception {
        KittStreamsTest.Capture tab = openTab();
        Result r = f.kitt.route("POST", "/api/announcements/own", Map.of(), json(
                "{\"text\":{\"en\":\"I turned on the hall light.\",\"nl\":\"Ik heb het licht aangezet.\"},\"spoken\":true,"
                        + "\"channel\":\"kitt\",\"offers\":[{\"id\":\"acting-undo:e1\",\"label\":\"Undo\"}],\"entry\":\"e1\"}"));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.get("target")).isEqualTo("kitt");
        assertThat(updates(tab)).hasSize(1);
        assertThat(store.spoken(settings.day())).isEqualTo(((Boolean) r.get("spoken")) ? 1 : 0);
        assertThat(conversationOf("own:")).hasSize(1);
    }

    @Test
    void anOwnMessageWithQuietOnIsShownNotSpokenAndWithSpeaksUpOffItGoesToDiscord() throws Exception {
        openTab();
        voice.setEnabled(true);
        settings.setQuiet("1h");
        Result r = f.kitt.route("POST", "/api/announcements/own", Map.of(), json(
                "{\"text\":{\"en\":\"Done.\"},\"spoken\":true,\"channel\":\"kitt\"}"));
        assertThat(r.get("spoken")).isEqualTo(false);
        f.store.setSwitch(AnnounceSettings.SWITCH, false);
        Result d = f.kitt.route("POST", "/api/announcements/own", Map.of(), json(
                "{\"text\":{\"en\":\"Done.\"},\"spoken\":true,\"channel\":\"discord\",\"entry\":\"e2\"}"));
        assertThat(d.get("target")).isEqualTo("discord");
        assertThat(d.get("spoken")).isEqualTo(false);
        assertThat(conversationOf("own:").get(1).get("ref").toString()).endsWith(":discord");
    }

    @Test
    void aTestOwnMessageIsOnlyShownOnTheStream() throws Exception {
        KittStreamsTest.Capture tab = openTab();
        Result r = f.kitt.route("POST", "/api/announcements/own", Map.of(), json(
                "{\"text\":{\"en\":\"Test.\"},\"spoken\":true,\"channel\":\"discord\",\"test\":true}"));
        assertThat(r.get("spoken")).isEqualTo(false);
        assertThat(r.get("target")).isEqualTo("kitt");
        assertThat(updates(tab)).hasSize(1);
        assertThat(conversationOf("own:")).isEmpty();
        assertThat(store.spoken(settings.day())).isZero();
    }

    @Test
    void anOwnMessageNeedsTextAndAChannelAndWriteRights() throws Exception {
        assertThat(f.kitt.route("POST", "/api/announcements/own", Map.of(), json("{\"text\":{\"en\":\"x\"},\"channel\":\"mail\"}")).status()).isEqualTo(400);
        assertThat(f.kitt.route("POST", "/api/announcements/own", Map.of(), json("{\"text\":{},\"channel\":\"kitt\"}")).status()).isEqualTo(400);
        f.setClients(KittDoorTest.clients(List.of("read")));
        assertThat(f.kitt.route("POST", "/api/announcements/own", Map.of(), json("{\"text\":{\"en\":\"x\"},\"channel\":\"kitt\"}")).status()).isEqualTo(403);
    }
}
