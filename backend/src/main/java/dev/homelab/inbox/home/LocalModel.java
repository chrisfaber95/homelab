package dev.homelab.inbox.home;

import java.io.IOException;

/**
 * The local model (Ollama on this box) and nothing else: home commands in the conversation are read by it and by no
 * Claude model (H-019). An implementation that cannot answer throws {@link IOException}.
 */
public interface LocalModel {

    /** One reply as JSON text, for a system prompt and one user message. */
    String completeJson(String system, String user) throws IOException;
}
