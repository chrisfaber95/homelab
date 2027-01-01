package dev.homelab.inbox.limit;

import java.time.Instant;

/** Where everything that runs Claude says what it saw of the usage limit. {@code source} names the kind of run. */
public interface LimitReports {

    /** Claude answered, so the limit is not reached. */
    void answered(String source);

    /** A run failed with this text. True when the text says that the usage limit is reached; it is then recorded. */
    boolean failed(String source, String text);

    /** Claude refused a run at the limit. {@code resetsAt} is null when it gave no time. */
    void reached(String source, Instant resetsAt);

    /** Recognises a limit and keeps nothing (tests, and code that runs without the box's state). */
    LimitReports NONE = new LimitReports() {
        @Override
        public void answered(String source) {
        }

        @Override
        public boolean failed(String source, String text) {
            return LimitMessage.isLimit(text);
        }

        @Override
        public void reached(String source, Instant resetsAt) {
        }
    };
}
