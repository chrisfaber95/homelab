package dev.homelab.inbox.meal;

import java.time.Clock;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.function.Supplier;

/** The set time of the evening question; {@code setting} is read on every pass, a time it can't read is {@link EveningJob#DEFAULT_TIME}. */
public record EveningTime(Supplier<String> setting, ZoneId zone, Clock clock) {

    LocalTime time() {
        try {
            return LocalTime.parse(setting.get().strip());
        } catch (RuntimeException e) {
            return LocalTime.parse(EveningJob.DEFAULT_TIME);
        }
    }

    ZonedDateTime now() {
        return ZonedDateTime.now(clock.withZone(zone));
    }
}
