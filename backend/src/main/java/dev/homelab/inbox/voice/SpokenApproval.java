package dev.homelab.inbox.voice;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.door.ChatActions;
import dev.homelab.inbox.door.Result;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Approving a brief by voice (H-033): with its own setting on, kitt reads back the id and title and waits for a spoken
 * yes. Only a yes approves, as plain "Approve &amp; build"; anything else or silence cancels.
 */
final class SpokenApproval {

    /** How long a spoken answer to a read-back may take. */
    private static final Duration WINDOW = Duration.ofSeconds(30);
    private static final String CLIENT = "kitt";
    private static final Logger LOG = LoggerFactory.getLogger(SpokenApproval.class);

    /** An approval read back and waiting for a spoken answer. */
    record Pending(String token, String brief, String title, Instant deadline) {}

    private final TurnReplies replies;
    private final VoiceSettings settings;
    private final ChatActions chat;
    private final ConversationStore conversation;
    private final ScheduledExecutorService timers;
    private final Clock clock;
    private final AtomicReference<Pending> pending = new AtomicReference<>();

    SpokenApproval(TurnReplies replies, VoiceSettings settings, ChatActions chat, ConversationStore conversation,
                   ScheduledExecutorService timers, Clock clock) {
        this.replies = replies;
        this.settings = settings;
        this.chat = chat;
        this.conversation = conversation;
        this.timers = timers;
        this.clock = clock;
    }

    /** The read-back that waits for an answer, or null; it waits no longer once taken. */
    Pending take() {
        return pending.getAndSet(null);
    }

    /** Reads the brief back, or says why it cannot be approved; gives the outcome of the turn. */
    String start(long turn, String brief) {
        if (!settings.approveByVoice()) {
            replies.reply(turn, "Approving by voice is off. Nothing was changed.", null);
            return "approval_off";
        }
        Result r = chat.approvalRequest(CLIENT, brief, "build");  // plain "Approve & build", never "without me"
        if (r.status() != 200) {
            replies.reply(turn, "I cannot approve " + brief + ": " + r.error() + ". Nothing was changed.", null);
            return "approval_refused";
        }
        String title = String.valueOf(r.get("title"));
        Pending p = new Pending(String.valueOf(r.get("confirm")), brief, title, clock.instant().plus(WINDOW));
        pending.set(p);
        timers.schedule(() -> expire(p), WINDOW.toMillis(), TimeUnit.MILLISECONDS);
        replies.emit(turn, "confirming", "brief", brief, "title", title, "expires_in", (int) WINDOW.toSeconds());
        replies.reply(turn, "Approve and build " + brief + ", " + title + "? Say yes to confirm. Anything else cancels, and so does "
                + WINDOW.toSeconds() + " seconds of silence.", "Approve and build " + spellOut(brief) + ", " + title
                + "? Say yes to confirm. Anything else cancels.");
        return "approval_read_back";
    }

    /** "H-033" as "H zero three three", so the read-back is not heard as a number. */
    private static String spellOut(String id) {
        String[] words = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine"};
        StringBuilder b = new StringBuilder();
        for (char c : id.toCharArray()) {
            if (Character.isDigit(c)) {
                b.append(' ').append(words[c - '0']);
            } else if (Character.isLetter(c)) {
                b.append(c);
            }
        }
        return b.toString();
    }

    String answer(long turn, VoiceClient.Transcript t, Pending p) {
        boolean late = clock.instant().isAfter(p.deadline());
        if (t.understood() && !t.text().isBlank()) {
            replies.emit(turn, "heard", "text", t.text());
            conversation.append("chris", CLIENT, "question", t.text(), null, "voice");
        }
        boolean off = !settings.approveByVoice();  // read again: switched off since the read-back means no approval
        if (late || off || !t.understood() || !SpokenYes.isYes(t.text())) {
            replies.emit(turn, "cancelled", "reason", late ? "timeout" : off ? "switched_off" : "not_yes");
            replies.reply(turn, off ? "Approving by voice is off. Cancelled, nothing was approved." : "Cancelled. Nothing was approved.",
                    null);
            return "cancelled";
        }
        Result done = chat.approvalConfirm(CLIENT, p.token(), true);
        if (done.status() != 200) {
            replies.reply(turn, "I could not approve " + p.brief() + ": " + done.error() + ". Nothing was approved.", null);
            return "approval_refused";
        }
        replies.reply(turn, "Approved " + p.brief() + " and started build " + done.get("task") + ".",
                "Approved " + spellOut(p.brief()) + " and started the build.");
        return "approved";
    }

    /** Thirty seconds without an answer: cancelled, and kitt says so (a turn of its own, nobody spoke). */
    private void expire(Pending p) {
        if (!pending.compareAndSet(p, null)) {
            return;  // answered, or replaced by a newer read-back
        }
        long turn = replies.nextTurn();
        try {
            replies.emit(turn, "cancelled", "reason", "timeout");
            replies.reply(turn, "Cancelled: no answer in " + WINDOW.toSeconds() + " seconds. Nothing was approved.", null);
        } catch (RuntimeException e) {
            LOG.warn("voice: the cancel after the approval timed out could not be said: {}", e.toString());
        }
        replies.emit(turn, "done", "outcome", "cancelled");
    }

    /** Whether a spoken answer to a read-back is being waited for (for tests and kitt's state). */
    boolean waiting() {
        return pending.get() != null;
    }

    /** Runs the timeout now if the window has passed (tests drive the clock; production uses the scheduled timer). */
    void expireIfDue() {
        Pending p = pending.get();
        if (p != null && clock.instant().isAfter(p.deadline())) {
            expire(p);
        }
    }
}
