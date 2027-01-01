package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Approving a brief by voice (H-033); {@code voice/phrases.json} holds the recorded dialogs. */
class VoiceApprovalTest extends VoiceTurnSetup {

    @Test
    void everyApprovalDialogEndsWhereTheRailsSay() throws Exception {
        JsonNode dialogs = phrases().get("dialogs");
        assertThat(dialogs.size()).isGreaterThanOrEqualTo(10);
        for (JsonNode d : dialogs) {
            String id = d.get("id").asString();
            setUp();
            f.reset(CLIENTS);
            f.briefs.briefs.put("H-016", new Ports.Brief("H-016", "Chat", "draft"));
            settings.setApproveByVoice(d.get("approveByVoice").asBoolean());
            for (JsonNode step : d.get("steps")) {
                String label = id + " / " + step;
                if (step.has("approveByVoice")) {
                    settings.setApproveByVoice(step.get("approveByVoice").asBoolean());  // read per turn, no restart
                    continue;
                }
                if (step.has("waitSeconds")) {
                    f.clock.advance(Duration.ofSeconds(step.get("waitSeconds").asInt()));
                    if (!step.path("late").asBoolean(false)) {
                        turns.expireIfDue();  // the scheduled timer, driven by the test clock
                        assertThat(last("cancelled").get("reason")).as(label).isEqualTo(step.get("cancelledBy").asString());
                        assertThat(answerText()).as(label).contains(step.get("answerHas").asString());
                        assertThat(turns.waitingForAnswer()).as(label).isFalse();
                    }
                    continue;
                }
                settle(step);
                assertThat(say(step.get("say").asString()).status()).as(label).isEqualTo(202);
                assertThat(outcome()).as(label).isEqualTo(step.get("outcome").asString());
                if (step.get("say").asString().toLowerCase().startsWith("approve")) {
                    // the approval request goes to Claude as text, with the drafts waiting in its notes
                    assertThat(claudePrompts.get(claudePrompts.size() - 1)).as(label)
                            .startsWith("Chris asked: " + step.get("say").asString() + "\n").contains("H-016 Chat");
                }
                if (step.has("answerHas")) {
                    assertThat(answerText()).as(label).contains(step.get("answerHas").asString());
                }
                if (step.has("spokenHas")) {
                    assertThat(String.join(" ", timeline.stream().filter(t -> t.startsWith("speak:")).toList()))
                            .as(label).contains(step.get("spokenHas").asString());
                }
                if (step.has("waiting")) {
                    assertThat(turns.waitingForAnswer()).as(label).isEqualTo(step.get("waiting").asBoolean());
                }
            }
            JsonNode expect = d.get("expect");
            assertThat(f.briefs.commits).as(id + " commits").containsExactlyElementsOf(
                    expect.get("commits").valueStream().map(JsonNode::asString).toList());
            if (expect.has("brief")) {
                assertThat(f.briefs.briefs.get("H-016").status()).as(id + " brief").isEqualTo(expect.get("brief").asString());
            }
            if (expect.has("approvals")) {
                assertThat(f.count("SELECT count(*) FROM approvals")).as(id + " approvals").isEqualTo(expect.get("approvals").asInt());
            }
            if (expect.has("unattended")) {
                assertThat(f.count("SELECT count(*) FROM tasks WHERE unattended = " + expect.get("unattended").asInt()))
                        .as(id + " plain Approve & build, never without me").isEqualTo(1);
            }
            if (expect.has("ntfy")) {
                if (expect.get("ntfy").isNull()) {
                    assertThat(f.notified.calls()).as(id + " no ntfy").isEmpty();
                } else {
                    assertThat(f.notified.calls()).as(id + " ntfy").hasSize(1);
                    assertThat(f.notified.calls().get(0)).contains(expect.get("ntfy").asString());
                }
            }
            if (expect.has("waiting")) {
                assertThat(turns.waitingForAnswer()).as(id + " waiting").isEqualTo(expect.get("waiting").asBoolean());
            }
            if (expect.has("calls")) {
                assertThat(homeCalls).as(id + " home calls").isEmpty();
            }
            tearDown();
        }
    }

    @Test
    void aVoiceApprovalIsLoggedInTheConversationAsApprovedByVoice() throws Exception {
        settings.setApproveByVoice(true);
        sayApprove();
        say("yes");
        Map<String, Object> approval = entries().stream().filter(e -> "approval".equals(e.get("kind"))).findFirst().orElseThrow();
        assertThat(approval.get("text").toString()).isEqualTo("Approved H-016 from Kitt by voice and started the build");
        assertThat(approval.get("client")).isEqualTo("kitt");
        assertThat(entries().stream().map(e -> e.get("kind"))).contains("approval_request", "approval");
        assertThat(f.briefs.commits).containsExactly("approved by voice from kitt by Chris");
        assertThat(f.count("SELECT count(*) FROM approvals WHERE status = 'used'")).isEqualTo(1);
    }

    @Test
    void theApproveSettingIsReadOnEveryTurnWithoutARestart() {
        sayApprove();
        assertThat(outcome()).isEqualTo("approval_off");
        settings.setApproveByVoice(true);
        sayApprove();
        assertThat(outcome()).isEqualTo("approval_read_back");
        say("no");
        settings.setApproveByVoice(false);
        sayApprove();
        assertThat(outcome()).isEqualTo("approval_off");
        assertThat(f.briefs.commits).isEmpty();
    }

    @Test
    void theReadBackSaysTheIdAndTheTitleAndTheTurnTellsKittToWait() {
        settings.setApproveByVoice(true);
        sayApprove();
        Map<String, Object> confirming = last("confirming");
        assertThat(confirming).containsEntry("brief", "H-016").containsEntry("title", "Chat").containsEntry("expires_in", 30);
        assertThat(answerText()).startsWith("Approve and build H-016, Chat? Say yes to confirm.");
        assertThat(turns.waitingForAnswer()).isTrue();
    }

    @Test
    void anApprovalNeedsKittsOwnApprovePermissionToo() throws Exception {
        f.setClients("{\"clients\": {\"kitt\": {\"permissions\": [\"read\",\"write\",\"ask\"], \"home\": true}}}");
        settings.setApproveByVoice(true);
        sayApprove();
        assertThat(outcome()).isEqualTo("approval_refused");
        assertThat(turns.waitingForAnswer()).isFalse();
        assertThat(f.briefs.commits).isEmpty();
    }
}
