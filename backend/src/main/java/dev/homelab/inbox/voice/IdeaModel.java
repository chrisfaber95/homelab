package dev.homelab.inbox.voice;

import java.time.Duration;
import java.util.function.Consumer;

/**
 * The Claude call of an idea run (H-038). Tests pass a fake, so no suite calls the real Claude. The call blocks until
 * the run is over; {@link IdeaRuns} interrupts the calling thread when the run is stopped or cut short, and the
 * implementation must then stop its work (a process is killed).
 */
public interface IdeaModel {

    /**
     * @param prompt      from {@link IdeaRun#prompt}
     * @param model       {@link IdeaRun#MODEL}
     * @param permissions {@link IdeaRun#permissions()}
     * @param budget      the time limit; {@link IdeaRuns} enforces it, the model only has to be killable
     */
    record Request(long id, String prompt, String model, IdeaRun.Permissions permissions, Duration budget,
                   String conversation) {

        /** A request that belongs to no conversation. */
        public Request(long id, String prompt, String model, IdeaRun.Permissions permissions, Duration budget) {
            this(id, prompt, model, permissions, budget, null);
        }
    }

    /** {@code usageLimit}: the failure is Chris's Claude usage limit; {@code why} says what went wrong when {@code error}. */
    record Outcome(String text, boolean error, String why, boolean usageLimit) {

        public static Outcome done(String text) {
            return new Outcome(text, false, null, false);
        }

        public static Outcome failed(String why) {
            return new Outcome("", true, why, false);
        }

        public static Outcome limit(String why) {
            return new Outcome("", true, why, true);
        }
    }

    /** {@code partial} gets the text the run has so far, whenever it grows: what is delivered when the time runs out. */
    Outcome run(Request request, Consumer<String> partial) throws InterruptedException;
}
