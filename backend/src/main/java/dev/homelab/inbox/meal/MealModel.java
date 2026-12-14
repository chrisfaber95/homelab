package dev.homelab.inbox.meal;

import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import java.util.concurrent.atomic.AtomicInteger;

/** The model call of the dinner plan (H-039): a system text and a prompt in, the model's text out. Tests stub it. */
@FunctionalInterface
public interface MealModel {

    String ask(String system, String prompt);

    /**
     * The box's existing model access ({@link RouteClaude}, Claude without tools). The runner reads its prompt from
     * {@code share/r<id>}; the ids count up from {@link #FIRST_ID}, clear of tasks and of voice turns (900000+).
     */
    static MealModel via(RouteClaude claude) {
        AtomicInteger next = new AtomicInteger();
        return (system, prompt) -> {
            RouteAnswer a = claude.route(FIRST_ID + Math.floorMod(next.getAndIncrement(), SPAN), system, prompt);
            if (a.error()) {
                throw new IllegalStateException("the model did not answer: " + a.stderr());
            }
            return a.text();
        };
    }

    int FIRST_ID = 700_000;
    int SPAN = 99_999;
}
