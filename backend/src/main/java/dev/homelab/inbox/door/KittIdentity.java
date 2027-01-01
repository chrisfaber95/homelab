package dev.homelab.inbox.door;

import dev.homelab.inbox.door.Ports.OwnerCheck;
import dev.homelab.inbox.door.Ports.Peers;
import java.util.OptionalLong;

/**
 * Whether a call is really kitt acting for Chris (H-018): the client header, the user id that owns the connection (the
 * kernel's socket table, so a local process cannot claim it) against kitt's service account, and Chris's identity from the
 * gate (a request that did not pass the gate has none).
 */
public record KittIdentity(OwnerCheck owner, Peers peers) {

    /** Why this is not kitt acting for Chris, or null when it is. */
    String refusal(Req req) {
        if (!KittAccess.CLIENT.equals(req.header("X-Homelab-Client"))) {
            return "not the kitt client";
        }
        OptionalLong want = peers.accountUid();
        if (want.isEmpty() || !peers.peerUid(req.remoteIp(), req.remotePort(), req.serverPort()).equals(want)) {
            return "not from kitt's service account";
        }
        String who = owner.owner();
        if (who == null || who.isEmpty() || !who.equals(req.header("Tailscale-User-Login"))) {
            return "not Chris at the app";
        }
        return null;
    }
}
