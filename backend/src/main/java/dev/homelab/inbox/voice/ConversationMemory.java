package dev.homelab.inbox.voice;

import dev.homelab.inbox.conversation.ConversationSessions;
import java.util.function.Function;

/**
 * What was said before, as far as an answer may know it.
 *
 * @param sessions the box's one shared conversation. The quick answer gets every message of it so far, from kitt and
 *                 Discord, and the lookup run resumes the conversation's own Claude session (docs/conversation.md).
 *                 Null makes every question a fresh one
 * @param earlier  gives the summaries of ended conversations that fit a question (none for most); one about them is
 *                 answered from them, and the answer says so
 */
public record ConversationMemory(ConversationSessions sessions, Function<String, String> earlier) {

    static final ConversationMemory NONE = new ConversationMemory(null, q -> "");
}
