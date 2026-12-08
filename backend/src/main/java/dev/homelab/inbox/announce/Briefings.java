package dev.homelab.inbox.announce;

import java.time.LocalDate;
import java.util.Optional;

/**
 * The hook for the morning briefing (H-035). The briefing task implements it: {@link #unplayed} gives the text of the
 * briefing of {@code day} that went to Discord and has not been played in kitt, and {@link #played} records that the
 * greeting carried it, so it is not repeated. Until something is set on the {@link Announcer}, no briefing is carried.
 */
public interface Briefings {

    Optional<String> unplayed(LocalDate day);

    void played(LocalDate day);
}
