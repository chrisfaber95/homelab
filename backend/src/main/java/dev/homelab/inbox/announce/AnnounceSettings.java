package dev.homelab.inbox.announce;

import dev.homelab.inbox.conversation.ConversationStore;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The settings of the announcer (H-035), read on every use so a change needs no restart: the "Kitt speaks up" switch
 * ({@code switch:kitt_speaks}, on unless turned off), the quiet hours (default 23:00 to 07:00), the quiet control (1 hour or
 * until tomorrow) and the language of kitt's own texts (auto, en or nl; the language picker of kitt).
 */
public class AnnounceSettings {

    public static final String SWITCH = "kitt_speaks";
    public static final String DEFAULT_QUIET_START = "23:00";
    public static final String DEFAULT_QUIET_END = "07:00";
    public static final String DEFAULT_BRIEFING_TIME = "07:30";
    public static final List<String> LANGUAGES = List.of("auto", "en", "nl");

    private final ConversationStore conversation;
    private final AnnounceStore store;
    private final Clock clock;
    private final ZoneId tz;

    public AnnounceSettings(ConversationStore conversation, AnnounceStore store, Clock clock, ZoneId tz) {
        this.conversation = conversation;
        this.store = store;
        this.clock = clock;
        this.tz = tz;
    }

    /** "Kitt speaks up": off means no announcement, greeting or briefing goes anywhere. Also off while kitt itself is off. */
    public boolean speaksUp() {
        return conversation.switchOn(SWITCH) && conversation.switchOn("kitt");
    }

    public LocalTime quietStart() {
        return time(store.get("quiet_start").orElse(DEFAULT_QUIET_START), DEFAULT_QUIET_START);
    }

    public LocalTime quietEnd() {
        return time(store.get("quiet_end").orElse(DEFAULT_QUIET_END), DEFAULT_QUIET_END);
    }

    private static LocalTime time(String v, String dflt) {
        try {
            return LocalTime.parse(v);
        } catch (RuntimeException e) {
            return LocalTime.parse(dflt);
        }
    }

    /** Quiet hours or the quiet control is in force now. A red health check ignores both. */
    public boolean quiet() {
        return inQuietHours() || quietUntil().map(u -> Instant.now(clock).isBefore(u)).orElse(false);
    }

    /** The quiet control (1h, tomorrow) is in force now, apart from the quiet hours. */
    public boolean quietControlActive() {
        return quietUntil().map(u -> Instant.now(clock).isBefore(u)).orElse(false);
    }

    public boolean inQuietHours() {
        LocalTime t = ZonedDateTime.now(clock.withZone(tz)).toLocalTime();
        LocalTime from = quietStart();
        LocalTime to = quietEnd();
        if (from.equals(to)) {
            return false;
        }
        return from.isBefore(to) ? !t.isBefore(from) && t.isBefore(to) : !t.isBefore(from) || t.isBefore(to);
    }

    public Optional<Instant> quietUntil() {
        return store.get("quiet_until").map(v -> {
            try {
                return Instant.parse(v);
            } catch (RuntimeException e) {
                return Instant.EPOCH;
            }
        });
    }

    /** {@code 1h}, {@code tomorrow} (until the start of tomorrow, local time) or {@code off}; false for anything else. */
    public boolean setQuiet(String how) {
        Instant now = Instant.now(clock);
        switch (how == null ? "" : how) {
            case "1h" -> store.put("quiet_until", now.plus(1, ChronoUnit.HOURS).toString());
            case "tomorrow" -> store.put("quiet_until",
                    ZonedDateTime.now(clock.withZone(tz)).truncatedTo(ChronoUnit.DAYS).plusDays(1).toInstant().toString());
            case "off" -> store.remove("quiet_until");
            default -> {
                return false;
            }
        }
        return true;
    }

    /** {@code HH:mm} for both; false (nothing stored) when either does not parse. */
    public boolean setQuietHours(String start, String end) {
        try {
            LocalTime s = LocalTime.parse(start);
            LocalTime e = LocalTime.parse(end);
            store.put("quiet_start", s.toString());
            store.put("quiet_end", e.toString());
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** When the morning briefing is prepared, local time ({@code JOB_TIMEZONE}); 07:30 unless set. */
    public LocalTime briefingTime() {
        return time(store.get("briefing_time").orElse(DEFAULT_BRIEFING_TIME), DEFAULT_BRIEFING_TIME);
    }

    /** {@code HH:mm}; false (nothing stored) when it does not parse. */
    public boolean setBriefingTime(String v) {
        try {
            store.put("briefing_time", LocalTime.parse(v).withSecond(0).withNano(0).toString());
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public String language() {
        String v = store.get("language").orElse("auto");
        return LANGUAGES.contains(v) ? v : "auto";
    }

    public boolean setLanguage(String v) {
        if (v == null || !LANGUAGES.contains(v)) {
            return false;
        }
        store.put("language", v);
        return true;
    }

    /** The language kitt last heard or showed (en or nl), which "auto" follows; set by the app with its settings call. */
    public void setHeard(String v) {
        if ("en".equals(v) || "nl".equals(v)) {
            store.put("heard", v);
        }
    }

    /** The language of kitt's texts now: the picker's, or for auto the hint, the one last heard, else English. */
    public String effectiveLanguage(String hint) {
        String l = language();
        if (!l.equals("auto")) {
            return l;
        }
        if ("en".equals(hint) || "nl".equals(hint)) {
            return hint;
        }
        return store.get("heard").filter(h -> h.equals("nl")).orElse("en");
    }

    public Map<String, Object> state() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("speaks_up", speaksUp());
        m.put("quiet_start", quietStart().toString());
        m.put("quiet_end", quietEnd().toString());
        m.put("quiet_until", quietUntil().filter(u -> Instant.now(clock).isBefore(u)).map(Instant::toString).orElse(null));
        m.put("quiet_now", quiet());
        m.put("briefing_time", briefingTime().toString());
        m.put("language", language());
        m.put("spoken_today", store.spoken(day()));
        m.put("cap", Announcer.CAP);
        return m;
    }

    /** The local calendar day, the unit of the cap. */
    public String day() {
        return ZonedDateTime.now(clock.withZone(tz)).toLocalDate().toString();
    }

    public ZoneId zone() {
        return tz;
    }
}
