package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.Effects.Notifier;
import dev.homelab.inbox.core.Effects.TaskLog;

/** Where the core tells what it does: a notification, a note in the conversation, a line in a task's log; with links to the page. */
public record Telling(Notifier notifier, ConversationNotes notes, TaskLog log, String pageBase) {

    String taskUrl(long id) {
        return pageBase + "/task/" + id;
    }
}
