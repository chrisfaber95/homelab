package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.Clients;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.Effects.Notifier;

/** Where the chat actions talk: the one conversation, who its clients are, the notes put in it, and ntfy. */
public record ChatTalk(ConversationStore conversation, Clients clients, ConversationNotes notes, Notifier notifier) {}
