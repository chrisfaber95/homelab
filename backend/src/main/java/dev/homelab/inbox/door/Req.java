package dev.homelab.inbox.door;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.TreeMap;

/**
 * One request as the door sees it, independent of the HTTP server under it: method, path and query (first value of
 * each key), headers by case-insensitive name, the body, and the two ends of the connection.
 */
public record Req(String method, String path, Map<String, String> query, Map<String, String> headers, byte[] body,
                  String remoteIp, int remotePort, int serverPort) {

    /** The largest body of a call; a larger one is refused with 413, never cut off. */
    static final int MAX_BODY = 64 * 1024;

    public Req {
        Map<String, String> h = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        h.putAll(headers);
        headers = h;
    }

    /** At most one byte more than is allowed, so that {@link #refusedBody} can tell. */
    static byte[] read(InputStream in) throws IOException {
        return in.readNBytes(MAX_BODY + 1);
    }

    /** The refusal of a body that is too large, or null. Asked only once it is known who calls. */
    static Result refusedBody(byte[] body) {
        return body != null && body.length > MAX_BODY
                ? Result.error(413, "the body is over " + MAX_BODY / 1024 + " KB") : null;
    }

    public String header(String name) {
        return headers.get(name);
    }
}
