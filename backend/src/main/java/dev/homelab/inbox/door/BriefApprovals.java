package dev.homelab.inbox.door;

import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.Effects.Notifier;
import dev.homelab.inbox.door.Ports.Brief;
import dev.homelab.inbox.door.Ports.Briefs;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** A chat client approves a draft brief in two steps (H-016): a request that gives a token, and a confirm with it. */
class BriefApprovals {

    static final Pattern BRIEF_ID = Pattern.compile("[A-Z]-[0-9]{3,4}");
    /** What a client can ask for, and whether the build runs without Chris. */
    private static final Map<String, Boolean> MODES = Map.of("build", false, "without-me", true);
    private static final Logger LOG = LoggerFactory.getLogger(ChatActions.class);

    private final ClientAccess access;
    private final DailyCap cap;
    private final ConversationNotes notes;
    private final Notifier notifier;
    private final Briefs briefs;
    private final ApprovalTokens tokens;
    private final DoorSettings settings;

    BriefApprovals(ClientAccess access, DailyCap cap, ChatTalk talk, Briefs briefs, ApprovalTokens tokens,
                   DoorSettings settings) {
        this.access = access;
        this.cap = cap;
        this.notes = talk.notes();
        this.notifier = talk.notifier();
        this.briefs = briefs;
        this.tokens = tokens;
        this.settings = settings;
    }

    /** Draft briefs, for a command or button to approve. */
    Result drafts(String client) {
        Result refused = access.refused(client, "read");
        if (refused != null) {
            return refused;
        }
        List<Object> out = new ArrayList<>();
        for (Brief b : briefs.all()) {
            if (b.status().equals("draft")) {
                out.add(Result.of(0, "id", b.id(), "title", b.title()).body());
            }
        }
        return Result.of(200, "briefs", out);
    }

    /** Step one: a pending approval with a confirm token that expires. Nothing is approved or started yet. */
    Result request(String client, String bid, String mode) {
        Result refused = access.refused(client, "approve");
        if (refused != null) {
            return refused;
        }
        if (mode == null || !MODES.containsKey(mode) || bid == null || !BRIEF_ID.matcher(bid).matches()) {
            return Result.error(400, "give a brief id and a mode: build or without-me");
        }
        Brief b = briefs.byId(bid).orElse(null);
        if (b == null || !b.status().equals("draft")) {
            return Result.error(409, bid + " is not a draft brief");
        }
        if (briefs.liveBuild(bid)) {
            return Result.error(409, bid + " is already being built");
        }
        String why = cap.reason(client);
        if (why != null) {
            return Result.error(429, why);
        }
        String token = tokens.issue(client, bid, mode, settings.confirmTtlSeconds());
        String what = MODES.get(mode) ? "Approve & build without me" : "Approve & build";
        // The token is not in the conversation: only the client that asked gets it, in this response.
        notes.note("system", client, "approval_request", what + " for " + bid + " (" + b.title() + ") is waiting for "
                + "confirmation; it expires in " + settings.confirmTtlSeconds() / 60 + " min", settings.pageUrl(null),
                "brief:" + bid);
        return Result.of(200, "confirm", token, "brief", bid, "mode", mode, "title", b.title(), "expires_in",
                settings.confirmTtlSeconds());
    }

    /**
     * Step two: only a valid, unexpired, unused token from the same client approves. Switches and permission are
     * checked again now, so turning approvals off between the steps stops it. {@code byVoice} (H-033: only kitt, only plain
     * "build") is said in the commit, the note and the ntfy.
     */
    Result confirm(String client, String token, boolean byVoice) {
        Result refused = access.refused(client, "approve");
        if (refused != null) {
            return refused;
        }
        ApprovalTokens.Taken taken = tokens.take(client, token);
        ApprovalTokens.Row row = taken.row();
        if (row == null) {
            return Result.error(404, "unknown confirm token");
        }
        if (!taken.now()) {
            String why = row.status().equals("pending") ? "expired" : "already " + row.status();
            return Result.error(410, "this confirmation is " + why + "; nothing was approved");
        }
        return build(client, row, byVoice);
    }

    private Result build(String client, ApprovalTokens.Row row, boolean byVoice) {
        String bid = row.brief();
        boolean unattended = MODES.get(row.mode());
        long tid;
        try {
            String why = cap.reason(client);
            if (why != null) {
                throw new IllegalStateException(why);
            }
            Brief b = briefs.byId(bid).orElse(null);
            if (b == null || !b.status().equals("draft")) {
                throw new IllegalStateException(bid + " is no longer a draft brief");
            }
            tid = briefs.startBuild(bid, unattended, "Chris", client, byVoice);
        } catch (RuntimeException e) {
            tokens.failed(row.token());
            LOG.warn("chat: approval of {} by {} failed: {}", bid, client, e.getMessage());
            return Result.error(409, String.valueOf(e.getMessage()));
        }
        tokens.started(row.token(), tid);
        String what = "Approved " + bid + " from " + Texts.capitalize(client) + (byVoice ? " by voice" : "")
                + " and started the build" + (unattended ? " without me" : "");
        if (byVoice) {
            LOG.info("chat: {} approved by voice from {} (build #{})", bid, client, tid);
        }
        notes.note("chris", client, "approval", what, settings.pageUrl(tid), "brief:" + bid);
        notifier.notify(what, "Build #" + tid, settings.pageUrl(tid)); // an approval is never silent
        return Result.of(200, "task", tid, "url", settings.pageUrl(tid), "brief", bid, "mode", row.mode());
    }
}
