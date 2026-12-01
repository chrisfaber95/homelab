package dev.homelab.inbox.home;

import dev.homelab.inbox.conversation.Clients;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * The home permission of a client is {@code "home": true} on the client in {@code config/clients.json}, read again on
 * every call (no restart), and it counts only while the runtime switch of the client ({@link HomeStore}) is not off.
 * A client that is not in the file is unknown; one without the key has home control off.
 */
@Component
public class ConfigHomePolicy implements HomePolicy {

    private final Clients clients;
    private final HomeStoreHolder store;

    public ConfigHomePolicy(Clients clients, HomeStoreHolder store) {
        this.clients = clients;
        this.store = store;
    }

    @Override
    public boolean known(String client) {
        return client != null && clients.all().containsKey(client);
    }

    @Override
    public boolean homeControl(String client) {
        if (!known(client)) {
            return false;
        }
        JsonNode on = clients.setting(client, "home");
        return on != null && on.isBoolean() && on.booleanValue() && store.get().switchOn(client);
    }
}
