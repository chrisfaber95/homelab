package dev.homelab.inbox.announce;

import dev.homelab.inbox.announce.Announcer.Outcome;
import dev.homelab.inbox.events.BoxEvent;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.voice.VoiceSettings;
import dev.homelab.inbox.voice.VoiceTurns;
import java.util.List;
import java.util.Map;

/** The offers of an announcement ("retry it", "open it", "prepare a revert"): checked, then run once. */
final class Offers {

    private final BoxEvents events;
    private final AnnounceStore store;
    private final VoiceSettings voice;

    Offers(BoxEvents events, AnnounceStore store, VoiceSettings voice) {
        this.events = events;
        this.store = store;
        this.voice = voice;
    }

    /**
     * Runs one offer of an announcement. It runs only after an explicit confirm: {@code tap}, or {@code voice} when
     * "Approve by voice" is on and {@code answer} is a spoken yes (H-033's rules; the read-back and the 30 s are the app's).
     * Nothing runs without it. An offer is taken once. "open it" starts nothing: it names the brief to open in the
     * existing approval, which has its own confirm.
     */
    Outcome run(String announcementId, String offerId, String confirm, String answer, Announcer.OfferPorts ports) {
        Outcome refused = unconfirmed(confirm, answer);
        if (refused != null) {
            return refused;
        }
        Map<?, ?> offer = find(announcementId, offerId);
        if (offer == null) {
            return Outcome.error(404, "no such offer");
        }
        BoxEvent e = events.find(String.valueOf(offer.get("event"))).orElse(null);
        if (e == null) {
            return Outcome.error(404, "the event of this offer is gone");
        }
        String action = String.valueOf(offer.get("action"));
        String once = announcementId + ":" + offerId;
        if (!store.once(once)) {
            return Outcome.error(409, "this offer was already taken");
        }
        Outcome r;
        try {
            r = act(action, e, ports);
        } catch (RuntimeException ex) {
            store.forget(once);
            throw ex;
        }
        if (!r.ok()) {
            store.forget(once);  // nothing ran: it may be offered again
        }
        return r;
    }

    private static Outcome act(String action, BoxEvent e, Announcer.OfferPorts ports) {
        return switch (action) {
            case "retry" -> e.payload().get("task") instanceof Number n ? ports.retry(n.longValue())
                    : Outcome.error(400, "the event names no task");
            case "open_it" -> new Outcome(200, Map.of("action", "open_it", "brief", String.valueOf(e.payload().get("brief")),
                    "approvals", "/api/approvals"));
            case "revert_pr" -> ports.startTask(revertText(e));
            default -> Outcome.error(400, "unknown offer");
        };
    }

    /** Why this is no confirm, or null. */
    private Outcome unconfirmed(String confirm, String answer) {
        if (confirm == null || confirm.isBlank()) {
            return Outcome.error(400, "an offer needs an explicit confirm: a tap, or a spoken yes");
        }
        if (confirm.equals("voice")) {
            if (!voice.approveByVoice()) {
                return Outcome.error(403, "approving by voice is off, so an offer takes a tap");
            }
            if (answer == null || !VoiceTurns.isYes(answer)) {
                return Outcome.error(403, "only a spoken yes confirms an offer");
            }
        } else if (!confirm.equals("tap")) {
            return Outcome.error(400, "confirm is tap or voice");
        }
        return null;
    }

    private Map<?, ?> find(String announcementId, String offerId) {
        Map<String, Object> a = announcementId == null ? null : store.find(announcementId).orElse(null);
        Map<?, ?> offer = null;
        if (a != null && a.get("offers") instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m && offerId != null && offerId.equals(m.get("id"))) {
                    offer = m;
                }
            }
        }
        return offer;
    }

    private static String revertText(BoxEvent e) {
        Map<String, Object> m = e.payload();
        String repo = String.valueOf(m.get("repo"));
        return "The deploy of " + repo + " failed at commit " + m.get("sha") + " (" + m.get("message") + "). Prepare a revert "
                + "PR for the change that broke it, on a branch of " + (m.get("slug") == null ? repo : m.get("slug"))
                + ". Open the PR and do not merge it.";
    }
}
