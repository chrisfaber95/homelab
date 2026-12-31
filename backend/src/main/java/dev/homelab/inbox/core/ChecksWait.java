package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.GitHubHttpException;
import java.time.Duration;
import java.util.regex.Pattern;

/**
 * A merge that waits for the required checks (HL-2): homelab's {@code main} refuses a PR whose CI has not finished, and
 * a brief can be approved within a minute after its setup PR was opened. GitHub has nothing that tells the inbox when a
 * refused merge would succeed, so this asks again until it does, or until the time is up.
 */
final class ChecksWait {

    private static final Pattern NOT_YET = Pattern.compile("base branch policy|required status check", Pattern.CASE_INSENSITIVE);
    private static final Pattern RED = Pattern.compile("failing|failed", Pattern.CASE_INSENSITIVE);

    interface Pause {
        void sleep(Duration time) throws InterruptedException;
    }

    private final Pause pause;
    private final Duration between;
    private final int tries;

    ChecksWait() {
        this(Thread::sleep, Duration.ofSeconds(20), 45); // 15 minutes; CI takes about 3
    }

    ChecksWait(Pause pause, Duration between, int tries) {
        this.pause = pause;
        this.between = between;
        this.tries = tries;
    }

    /** Runs the merge; a refusal for anything but unfinished checks is thrown at once, that one after the last try. */
    void merge(Runnable merge) {
        for (int attempt = 1; ; attempt++) {
            try {
                merge.run();
                return;
            } catch (GitHubHttpException e) {
                if (attempt >= tries || !NOT_YET.matcher(e.body()).find() || RED.matcher(e.body()).find()) {
                    throw e;
                }
            }
            try {
                pause.sleep(between);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("stopped while waiting for the checks of a pull request", e);
            }
        }
    }
}
