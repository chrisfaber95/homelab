package dev.homelab.inbox.limit;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the Claude CLI's own words for "the usage limit is reached". Give it only the text of a run that failed: an
 * answer may be about usage limits. The CLI has said it in these ways:
 * <ul>
 *   <li>{@code Claude AI usage limit reached|1767225600}</li>
 *   <li>{@code You've hit your limit · resets 3pm (Europe/Amsterdam)}</li>
 *   <li>{@code You've hit your 5-hour limit · resets 1:10pm (UTC)}</li>
 *   <li>{@code You've hit your weekly limit · resets Jan 3, 9am (UTC)}</li>
 * </ul>
 * A "rate limit" is something else: too many requests in a short time, over within a minute.
 */
public final class LimitMessage {

    /** The limit is reached; {@code resetsAt} is null when the text gives no time that can be read. */
    public record Hit(Instant resetsAt) {}

    private static final Pattern WORDS = Pattern.compile("usage limit|(?<!rate[ -])limit reached|session limit"
            + "|(?:hit|reached) your [^.\\n]{0,40}?limit|out of [^.\\n]{0,20}usage", Pattern.CASE_INSENSITIVE);
    private static final Pattern EPOCH = Pattern.compile("limit reached\\s*\\|\\s*(\\d{9,13})\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern CLOCK = Pattern.compile("resets?\\s+(?:at\\s+|on\\s+)?"
            + "(?:(?<month>[a-z]{3})[a-z]*\\s+(?<day>\\d{1,2})(?:,|\\s+at)?\\s+(?:at\\s+)?)?"
            + "(?<hour>\\d{1,2})(?::(?<minute>\\d{2}))?\\s*(?<half>[ap]m)?(?:\\s*\\((?<zone>[A-Za-z0-9_/+-]+)\\))?",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> MONTHS =
            List.of("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec");
    private static final long MILLISECONDS = 100_000_000_000L;

    private LimitMessage() {
    }

    public static boolean isLimit(String text) {
        return text != null && WORDS.matcher(text).find();
    }

    /** What {@code text} says, or empty when it is about something else. A time without a date is the next such time. */
    public static Optional<Hit> read(String text, Instant now) {
        return isLimit(text) ? Optional.of(new Hit(resetTime(text, now))) : Optional.empty();
    }

    private static Instant resetTime(String text, Instant now) {
        Matcher epoch = EPOCH.matcher(text);
        if (epoch.find()) {
            return ofEpoch(Long.parseLong(epoch.group(1)));
        }
        Matcher clock = CLOCK.matcher(text);
        while (clock.find()) {
            if (clock.group("half") == null && clock.group("minute") == null) {
                continue; // a bare number is not a time
            }
            try {
                return clockTime(clock, now);
            } catch (DateTimeException e) {
                // 25:99, or a zone nobody knows: no time that can be read
            }
        }
        return null;
    }

    /** The CLI writes seconds; older versions wrote milliseconds. */
    public static Instant ofEpoch(long n) {
        return n <= 0 ? null : n > MILLISECONDS ? Instant.ofEpochMilli(n) : Instant.ofEpochSecond(n);
    }

    private static Instant clockTime(Matcher m, Instant now) {
        int hour = Integer.parseInt(m.group("hour"));
        String half = m.group("half") == null ? "" : m.group("half").toLowerCase(Locale.ROOT);
        if (half.equals("pm") && hour < 12) {
            hour += 12;
        } else if (half.equals("am") && hour == 12) {
            hour = 0;
        }
        LocalTime time = LocalTime.of(hour, m.group("minute") == null ? 0 : Integer.parseInt(m.group("minute")));
        ZoneId zone = m.group("zone") == null ? ZoneId.systemDefault() : ZoneId.of(m.group("zone"));
        ZonedDateTime here = now.atZone(zone);
        if (m.group("month") == null) {
            ZonedDateTime today = here.with(time);
            return (today.isAfter(here) ? today : today.plusDays(1)).toInstant();
        }
        int month = MONTHS.indexOf(m.group("month").toLowerCase(Locale.ROOT)) + 1;
        ZonedDateTime at = LocalDate.of(here.getYear(), month, Integer.parseInt(m.group("day"))).atTime(time).atZone(zone);
        return (at.isBefore(here.minusDays(1)) ? at.plusYears(1) : at).toInstant();
    }
}
