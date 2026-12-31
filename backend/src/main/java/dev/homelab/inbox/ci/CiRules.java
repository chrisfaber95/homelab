package dev.homelab.inbox.ci;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * What the CI runs of a commit mean (HL-8), the only place in Java that decides it. {@code python/homelab_shared/ci_rules.py}
 * is the same rule for the root programs; both run every case of {@code tests/ci_cases.json}, so change them together.
 */
public final class CiRules {

    /** CI that has not finished this long after the commit counts as {@link CiState#TIMEOUT}. */
    public static final Duration LIMIT = Duration.ofMinutes(30);
    private static final Set<String> FINE = Set.of("success", "neutral", "skipped");

    /** One run or check of a commit, in GitHub's words; {@code id} is 0 and {@code url} empty when it has none. */
    public record Run(long id, String name, String status, String conclusion, String url) {
        boolean ended() {
            return "completed".equals(status);
        }

        boolean cancelled() {
            return ended() && "cancelled".equals(conclusion);
        }

        public boolean red() {
            return ended() && !cancelled() && (conclusion == null || !FINE.contains(conclusion));
        }
    }

    /** The state, and the run that decided it (null when no single run did). */
    public record Verdict(CiState state, Run run) {}

    private CiRules() {}

    /**
     * A bad run is red at once, since it can't get better. Then a busy run, or none yet in a repo with workflows, is
     * pending until {@link #LIMIT}. A cancelled run judged nothing, so it is neither green nor red.
     */
    public static Verdict judge(List<Run> runs, boolean hasWorkflows, Duration age) {
        Run red = first(runs, Run::red);
        if (red != null) {
            return new Verdict(CiState.RED, red);
        }
        if (runs.isEmpty() && !hasWorkflows) {
            return new Verdict(CiState.NONE, null);
        }
        Run busy = first(runs, r -> !r.ended());
        if (busy != null || runs.isEmpty()) {
            return new Verdict(age.compareTo(LIMIT) > 0 ? CiState.TIMEOUT : CiState.PENDING, busy);
        }
        Run cancelled = first(runs, Run::cancelled);
        return cancelled != null ? new Verdict(CiState.CANCELLED, cancelled) : new Verdict(CiState.GREEN, null);
    }

    private static Run first(List<Run> runs, Predicate<Run> wanted) {
        return runs.stream().filter(wanted).findFirst().orElse(null);
    }
}
