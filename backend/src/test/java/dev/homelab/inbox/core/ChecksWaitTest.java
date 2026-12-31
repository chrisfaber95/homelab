package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.homelab.inbox.core.Effects.GitHubHttpException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** HL-2: a merge on a protected main waits for the required checks, and for nothing else. */
class ChecksWaitTest {

    private static final String WAITING = "X Pull request #257 is not mergeable: the base branch policy prohibits the merge.";

    private final List<Duration> pauses = new ArrayList<>();
    private final ChecksWait wait = new ChecksWait(pauses::add, Duration.ofSeconds(20), 5);
    private int asked;

    private Runnable refusedTimes(int times, String body) {
        return () -> {
            if (asked++ < times) {
                throw new GitHubHttpException(405, "https://api.github.com/x/merge", body);
            }
        };
    }

    @Test
    void mergesOnceTheChecksAreDone() {
        wait.merge(refusedTimes(2, WAITING));
        assertThat(asked).isEqualTo(3);
        assertThat(pauses).hasSize(2);
    }

    @Test
    void understandsTheApisOwnWords() {
        wait.merge(refusedTimes(1, "GraphQL: 3 of 3 required status checks are expected. (mergePullRequest)"));
        assertThat(asked).isEqualTo(2);
    }

    @Test
    void givesUpWithGitHubsAnswer() {
        assertThatThrownBy(() -> wait.merge(refusedTimes(99, WAITING))).isInstanceOf(GitHubHttpException.class);
        assertThat(asked).isEqualTo(5);
    }

    @Test
    void failedCheckOrAnotherRefusalIsNotWorthWaitingFor() {
        for (String body : List.of("Required status check \"backend\" is failing.", "Pull request has merge conflicts")) {
            asked = 0;
            assertThatThrownBy(() -> wait.merge(refusedTimes(99, body))).isInstanceOf(GitHubHttpException.class);
            assertThat(asked).isEqualTo(1);
        }
        assertThat(pauses).isEmpty();
    }
}
