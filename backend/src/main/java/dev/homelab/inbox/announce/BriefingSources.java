package dev.homelab.inbox.announce;

import dev.homelab.inbox.announce.MorningBriefing.ForgeStatus;
import dev.homelab.inbox.events.BoxEvents;
import java.util.List;
import java.util.function.Supplier;

/** Where the facts of the morning briefing come from: the box events, the draft briefs that wait for Chris, and forge. */
public record BriefingSources(BoxEvents events, Supplier<List<String>> waiting, Supplier<ForgeStatus> forge) {}
