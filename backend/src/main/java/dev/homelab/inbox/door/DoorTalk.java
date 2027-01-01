package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import java.util.concurrent.Executor;

/** What kitt's door talks with: the chat actions, the one conversation, the notes put in it, and where an answer is made. */
public record DoorTalk(ChatActions chat, ConversationStore conversation, ConversationNotes notes, Executor background) {}
