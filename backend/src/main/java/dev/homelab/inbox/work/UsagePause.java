package dev.homelab.inbox.work;

import dev.homelab.inbox.limit.LimitMessage;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** The pause at Chris's Claude usage limit: how a turn shows it, what kitt says, and the words that end it. */
final class UsagePause {

    /** What the working session is called in the state of the usage limit. */
    static final String LIMIT_SOURCE = "kitt's working session";
    static final String CONTINUE = "Chris says to go on: his usage limit is lifted. Continue where you stopped.";
    private static final Pattern GO_ON = Pattern.compile("(?i)\\s*(?:ok(?:ay)?[, ]+)?(?:go on|go ahead|continue|carry on|resume|proceed"
            + "|yes(?: please)?|ja|ga door|ga maar door|doorgaan|verder)[.! ]*");
    private static final DateTimeFormatter UTC_TIME = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);

    private UsagePause() {}

    static boolean goOn(String text) {
        return GO_ON.matcher(text).matches();
    }

    /** The hit in a {@code rate_limit_event}, or null when that event is no refusal. */
    static LimitMessage.Hit inEvent(JsonNode event) {
        JsonNode info = event.path("rate_limit_info");
        return "rejected".equals(info.path("status").asString(""))
                ? new LimitMessage.Hit(LimitMessage.ofEpoch(info.path("resetsAt").asLong(0))) : null;
    }

    /** The limit this turn ran into, or null: the event of the turn knows best, else the words of the error. */
    static LimitMessage.Hit ofTurn(Work w, boolean error, String text) {
        LimitMessage.Hit said = error ? LimitMessage.read(text, Instant.now()).orElse(null) : null;
        boolean eventKnows = w.limitSeen != null && (said == null || w.limitSeen.resetsAt() != null);
        return eventKnows ? w.limitSeen : said;
    }

    static String clockTime(Instant at) {
        return at == null ? null : UTC_TIME.format(at) + " UTC";
    }

    static String sentence(Work w) {
        return "I have paused at your Claude usage limit" + (w.resets == null ? "" : "; it lifts at " + clockTime(w.resets))
                + ". Say \"go on\" when you want me to continue.";
    }
}
