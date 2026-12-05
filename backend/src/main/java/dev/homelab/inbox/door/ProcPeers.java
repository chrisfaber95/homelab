package dev.homelab.inbox.door;

import dev.homelab.inbox.door.Ports.Peers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Who is on the other end of a loopback connection, from the kernel's tables and not from anything the caller sends
 * ({@code kitt.peer_uid} and {@code kitt.account_uid}): the owner of the socket in {@code /proc/net/tcp} and
 * {@code tcp6}, and the user id of kitt's service account. A local process cannot choose its user id.
 *
 * <p>kitt runs as a systemd {@code DynamicUser}: that account is not in {@code /etc/passwd} but is served by NSS
 * ({@code nss-systemd}) while the unit runs, and its uid can change on every start. So the account is looked up through
 * {@code getent passwd} on every call (as Python's {@code pwd.getpwnam} did), with the passwd file only as a fallback.
 */
public final class ProcPeers implements Peers {

    private final Path procNet;
    private final Path passwd;
    private final String account;
    /** {@code getent passwd <account>}: the passwd line from NSS, or null/empty when there is none. */
    private final Function<String, String> getent;

    public ProcPeers(Path procNet, Path passwd, String account) {
        this(procNet, passwd, account, name -> null);
    }

    public ProcPeers(Path procNet, Path passwd, String account, Function<String, String> getent) {
        this.procNet = procNet;
        this.passwd = passwd;
        this.account = account;
        this.getent = getent;
    }

    public static ProcPeers system(String account) {
        return new ProcPeers(Path.of("/proc/net"), Path.of("/etc/passwd"), account, ProcPeers::getentPasswd);
    }

    /** The user id of kitt's account (a systemd DynamicUser, resolved while the unit runs), or empty. */
    @Override
    public OptionalLong accountUid() {
        try {
            OptionalLong uid = uidIn(getent.apply(account));
            if (uid.isPresent()) {
                return uid;
            }
        } catch (RuntimeException e) {
            // NSS did not answer: try the file
        }
        try {
            return uidIn(String.join("\n", Files.readAllLines(passwd)));
        } catch (IOException e) {
            // an unreadable passwd file has no account: the door stays shut
        }
        return OptionalLong.empty();
    }

    private OptionalLong uidIn(String lines) {
        if (lines == null) {
            return OptionalLong.empty();
        }
        for (String line : lines.split("\n")) {
            String[] f = line.split(":");
            if (f.length > 2 && f[0].equals(account)) {
                try {
                    return OptionalLong.of(Long.parseLong(f[2]));
                } catch (NumberFormatException e) {
                    return OptionalLong.empty();
                }
            }
        }
        return OptionalLong.empty();
    }

    /** {@code getent passwd <name>}; null when it finds nothing or does not run within 5 s. */
    static String getentPasswd(String name) {
        try {
            Process p = new ProcessBuilder("getent", "passwd", "--", name).redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            String out = new String(p.getInputStream().readAllBytes());
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            return p.exitValue() == 0 ? out : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** The user id that owns the loopback connection from {@code ip:port} to our {@code serverPort}; empty if not found. */
    @Override
    public OptionalLong peerUid(String ip, int port, int serverPort) {
        String plain = ip == null ? "" : ip.startsWith("::ffff:") ? ip.substring(7) : ip;
        if (!plain.equals("127.0.0.1") && !plain.equals("::1")) {
            return OptionalLong.empty();
        }
        for (String table : List.of("tcp", "tcp6")) {
            List<String> rows;
            try {
                rows = Files.readAllLines(procNet.resolve(table));
            } catch (IOException e) {
                continue;
            }
            for (String row : rows.subList(Math.min(1, rows.size()), rows.size())) {
                String[] f = row.trim().split("\\s+");
                try {
                    if (f.length > 7 && portOf(f[1]) == port && portOf(f[2]) == serverPort) {
                        return OptionalLong.of(Long.parseLong(f[7]));
                    }
                } catch (NumberFormatException e) {
                    // a row we cannot read is not the one
                }
            }
        }
        return OptionalLong.empty();
    }

    private static int portOf(String address) {
        return Integer.parseInt(address.substring(address.lastIndexOf(':') + 1), 16);
    }
}
