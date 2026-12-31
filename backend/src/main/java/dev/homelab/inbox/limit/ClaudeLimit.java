package dev.homelab.inbox.limit;

/**
 * Whether Chris's own Claude usage limit is reached (H-036, HL-7). The one place to ask: every part of the box that runs
 * Claude tells {@link LimitReports} what it saw. Only the subscription is involved: no API key is read or sent.
 */
public interface ClaudeLimit {

    /** What is known now. Costs nothing. */
    LimitState now();

    /** The same, after asking Claude with one tiny call when no recent answer says how it is. It can take a minute. */
    LimitState check();
}
