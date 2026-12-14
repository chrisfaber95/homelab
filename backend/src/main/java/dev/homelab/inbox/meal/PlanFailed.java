package dev.homelab.inbox.meal;

import java.util.List;

/** No plan that passes the rules came out of the model within the allowed tries (H-039). */
public class PlanFailed extends RuntimeException {

    private final List<String> problems;

    public PlanFailed(int tries, List<String> problems) {
        super("no valid plan after " + tries + " tries: " + String.join("; ", problems));
        this.problems = List.copyOf(problems);
    }

    public List<String> problems() {
        return problems;
    }
}
