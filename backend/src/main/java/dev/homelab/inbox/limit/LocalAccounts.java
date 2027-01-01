package dev.homelab.inbox.limit;

import dev.homelab.inbox.door.Ports.Peers;
import java.util.Map;
import java.util.OptionalLong;

/** Which of the known service accounts is on the other end of a loopback connection, by the kernel's word. */
public class LocalAccounts {

    private final Map<String, Peers> accounts;

    /** @param accounts per account name how to look up its user id and the owner of a connection */
    public LocalAccounts(Map<String, Peers> accounts) {
        this.accounts = Map.copyOf(accounts);
    }

    /** True when one of the accounts owns the connection from {@code ip:port} to our {@code serverPort}. */
    public boolean owns(String ip, int port, int serverPort) {
        for (Peers p : accounts.values()) {
            OptionalLong peer = p.peerUid(ip, port, serverPort);
            if (peer.isPresent() && peer.equals(p.accountUid())) {
                return true;
            }
        }
        return false;
    }
}
