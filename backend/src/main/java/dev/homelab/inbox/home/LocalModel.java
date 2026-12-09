package dev.homelab.inbox.home;

import java.io.IOException;

/**
 * The model that reads chat messages for home commands (H-019): the local model ({@link OllamaModel}) or, while "Kitt
 * uses Claude" is on, Claude without tools ({@link ClaudeIntentModel}); {@link HomeConfig} picks one per message. Either
 * way {@link HomeIntent} validates the answer before anything is called. An implementation that cannot answer throws
 * {@link IOException}.
 */
public interface LocalModel {

    /** One reply as JSON text, for a system prompt and one user message. */
    String completeJson(String system, String user) throws IOException;
}
