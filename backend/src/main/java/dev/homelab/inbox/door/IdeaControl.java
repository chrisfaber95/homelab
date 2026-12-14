package dev.homelab.inbox.door;

import java.util.Map;

/**
 * What the doors may do with idea runs (H-038): look at the current one and stop it. The runs themselves are
 * {@code voice.IdeaRuns}; this keeps the doors from depending on them.
 */
public interface IdeaControl {

    /** {@code {running: bool, idea: {...status of the running or last run} or null}}. */
    Map<String, Object> state();

    /** {@code {stopped: bool, say: text, idea: {...}}}: {@code stopped} is false when no run was running. A stopped run delivers no result. */
    Map<String, Object> stop();
}
