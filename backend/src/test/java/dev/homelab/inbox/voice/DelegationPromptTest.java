package dev.homelab.inbox.voice;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.conversation.ConversationSessions.LookupSession;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** H-041: what the working session is told about handing off work, the switch "Kitt may run work" and merges. */
class DelegationPromptTest {

    @Test
    void theSessionIsToldHowToHandOffAndMerge() {
        ClaudeVoiceAnswerer a = new ClaudeVoiceAnswerer(null, () -> Map.of(), null, null, () -> "en", () -> true);
        LookupSession s = new LookupSession("s", false, 0, 1);
        String on = a.assistPrompt("build a thing", "", false, true, s);
        assertThat(on).contains("Kitt may run work\" is on").contains("first reply says whether you make the change yourself")
                .contains("task id within 30 seconds").contains("homelab-kitt-door merge").contains("waits for Chris's tap");
        a.runWorkSwitch(() -> false);
        String off = a.assistPrompt("build a thing", "", false, true, s);
        assertThat(off).contains("You may not start inbox tasks or subagents").contains("start nothing");
    }
}
