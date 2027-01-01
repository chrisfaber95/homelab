package dev.homelab.inbox.read;

import static dev.homelab.inbox.read.JsonFiles.asMap;
import static dev.homelab.inbox.read.JsonFiles.map;

import dev.homelab.inbox.conversation.ConversationDb;
import dev.homelab.inbox.conversation.ConversationSessions;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.conversation.ConversationSummaries;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** The switches of Discord and kitt, and what kitt remembers of earlier conversations. */
@Component
class KittCard {

    private static final List<String> PERMISSIONS =
            List.of("read", "write", "ask", "start_task", "answer", "approve", "run_job", "research");

    private final Settings settings;
    private final JsonMapper json;
    private final ConversationStore conversation;
    private final ConversationSummaries summaries;
    private final ConversationSessions sessions;

    KittCard(Settings settings, JsonMapper json, ConversationStore conversation, ConversationSummaries summaries,
             ConversationSessions sessions) {
        this.settings = settings;
        this.json = json;
        this.conversation = conversation;
        this.summaries = summaries;
        this.sessions = sessions;
    }

    Map<String, Object> switches() {
        boolean discord = switchOn("discord");
        return map("discord", discord, "discord_approvals", switchOn("discord_approvals"), "discord_on", discord,
                "kitt", switchOn("kitt"), "kitt_voice", voiceOn("enabled", true), "kitt_voice_approve", voiceOn("approve", false),
                "kitt_speaks", switchOn("kitt_speaks"), "kitt_claude", switchOn("kitt_claude"),
                "kitt_assist_acts", switchOn("kitt_assist_acts"), "kitt_run_work", switchOn("kitt_run_work"),
                "kitt_acts", ownOn(), "kitt_may", clientMay("kitt"));
    }

    /** The Kitt section's conversation part (H-037): the idle period and the summaries kitt saved. */
    Map<String, Object> memory() {
        try {
            return map("idle_minutes", sessions.idleMinutes(), "summaries", summaries.list());
        } catch (RuntimeException e) {  // the store may be unavailable: the rest of the page still shows
            return map("idle_minutes", ConversationSessions.DEFAULT_IDLE_MINUTES,
                    "summaries", new ArrayList<Object>());
        }
    }

    private boolean switchOn(String name) {
        try {
            return conversation.switchOn(name);
        } catch (ConversationDb.Unavailable e) {
            return true;  // a switch counts as on unless it was turned off
        }
    }

    /** "Kitt acts on its own" (H-036): off unless {@code on} is stored; also off when the store cannot be read. */
    private boolean ownOn() {
        try {
            return "on".equals(conversation.ownSetting("enabled"));
        } catch (ConversationDb.Unavailable e) {
            return false;
        }
    }

    /** A voice setting of kitt (H-033): on unless set to off, or (for {@code dflt} false) off unless set to on. */
    private boolean voiceOn(String name, boolean dflt) {
        try {
            String v = conversation.voiceSetting(name);
            return dflt ? !"off".equals(v) : "on".equals(v);
        } catch (ConversationDb.Unavailable e) {
            return dflt;
        }
    }

    private List<String> clientMay(String client) {
        String text = settings.clientsJson();
        if (text == null) {
            return List.of();
        }
        try {
            Object clients = asMap(json.readValue(text, Object.class)).get("clients");
            Object entry = asMap(clients).get(client);
            if (!(entry instanceof Map<?, ?> e) || !(e.get("permissions") instanceof List<?> perms)) {
                return List.of();
            }
            return perms.stream().filter(p -> p instanceof String s && PERMISSIONS.contains(s)).map(Object::toString)
                    .distinct().sorted().toList();
        } catch (JacksonException e) {
            return List.of();
        }
    }
}
