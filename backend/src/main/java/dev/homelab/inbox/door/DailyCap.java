package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.Clients;
import dev.homelab.inbox.core.TaskStore;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import tools.jackson.databind.JsonNode;

/** How many tasks (and builds) a client may still start today. */
record DailyCap(TaskStore tasks, Clients clients, Clock clock, DoorSettings settings) {

    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");

    /** Tasks a client may start per day: {@code tasks_per_day} on the client in clients.json, else CLIENT_TASKS_PER_DAY. */
    int of(String client) {
        JsonNode own = clients.setting(client, "tasks_per_day");
        if (own == null) {
            return Math.max(0, settings.defaultTasksPerDay());
        }
        try {
            if (own.isNumber()) {
                return Math.max(0, own.intValue());
            }
            if (own.isBoolean()) {
                return own.booleanValue() ? 1 : 0;
            }
            return Math.max(0, Integer.parseInt(own.asString("").strip()));
        } catch (NumberFormatException e) {
            return 10;
        }
    }

    /** Tasks (and builds) this client started since local midnight. */
    private int startedToday(String client) {
        ZonedDateTime midnight = ZonedDateTime.now(clock.withZone(settings.tz())).truncatedTo(ChronoUnit.DAYS);
        return tasks.countFromSince(client, midnight.withZoneSameInstant(ZoneOffset.UTC).format(ISO_SECONDS));
    }

    /** Why the client may start nothing more today; null when it may. */
    String reason(String client) {
        int cap = of(client);
        if (startedToday(client) >= cap) {
            return "daily limit reached: " + cap + " task(s) per day may start from " + Texts.capitalize(client)
                    + "; nothing was started";
        }
        return null;
    }
}
