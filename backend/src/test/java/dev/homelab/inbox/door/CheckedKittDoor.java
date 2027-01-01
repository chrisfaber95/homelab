package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.conversation.Clients;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.home.HomeService;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Kitt's door as the tests use it: every answer it gives in any test must be what {@code openapi.yaml} says. */
class CheckedKittDoor extends KittDoor {

    private final JsonMapper json;

    CheckedKittDoor(ChatActions chat, ConversationStore conversation, Clients clients, ConversationNotes notes,
                    TaskStore tasks, Ports.Briefs briefs, Ports.JobsPort jobs, Ports.Search search, Ports.Health health,
                    Ports.Logs logs, Ports.OwnerCheck owner, Ports.Peers peers, Executor background, Clock clock,
                    DoorSettings settings, JsonMapper json, HomeService home) {
        super(chat, conversation, clients, notes, tasks, briefs, jobs, search, health, logs, owner, peers, background, clock,
                settings, json, home);
        this.json = json;
    }

    @Override
    Result route(String method, String path, Map<String, String> query, JsonNode body) {
        Result r = super.route(method, path, query, body);
        if (r != null) {
            assertThat(Contract.file().violations("kitt door", method, path, r.status(),
                    json.readTree(json.writeValueAsBytes(r.body())))).isEmpty();
        }
        return r;
    }

    @Override
    Map<String, Object> entry(Map<String, Object> e) {
        return Contract.sent("KittEntry", super.entry(e));
    }

    @Override
    Map<String, Object> working() {
        return Contract.sent("Working", super.working());
    }

    @Override
    Result sessionsList() {
        Result r = super.sessionsList();
        if (r.get("sessions") instanceof List<?> all) {
            all.forEach(s -> Contract.sent("BoxSession", s));
        }
        return r;
    }
}
