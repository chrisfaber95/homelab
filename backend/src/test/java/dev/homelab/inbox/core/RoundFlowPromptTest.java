package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The read-main-first rule in the prompt of a chained task (H-042). */
class RoundFlowPromptTest {

    private static Task task(Object after) {
        Map<String, Object> row = new HashMap<>();
        row.put("repo", "kitt");
        row.put("text", "Build the thing");
        if (after != null) {
            row.put("after_task", after);
        }
        return new Task(row);
    }

    @Test
    void aChainedTaskGetsTheRule() {
        String prompt = RoundFlow.taskPrompt(task(7L));
        assertThat(prompt).startsWith("Task for the repo kitt:\n\nBuild the thing")
                .contains(RoundFlow.READ_MAIN_FIRST)
                .contains("read the code the earlier tasks merged on main")
                .contains("follow main and say so in the PR description");
    }

    @Test
    void anUnchainedTaskDoesNotGetTheRule() {
        assertThat(RoundFlow.taskPrompt(task(null))).doesNotContain("merged on main");
        assertThat(RoundFlow.taskPrompt(task(0L))).doesNotContain("merged on main");
    }
}
