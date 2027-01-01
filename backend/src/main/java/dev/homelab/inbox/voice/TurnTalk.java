package dev.homelab.inbox.voice;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.door.ChatActions;

/** The conversation a voice turn is part of: what may be done in it, its entries and its notifications. */
public record TurnTalk(ChatActions chat, ConversationStore conversation, ConversationNotes notes) {}
