package dev.homelab.inbox.door;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsServer;
import dev.homelab.inbox.door.Ports.OwnerCheck;
import dev.homelab.inbox.door.Ports.Verdict;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The gate in front of kitt (H-018, {@code gate.py}), ported for H-026 K7: the one tailnet listener for the app. It
 * answers the same people as the homelab page ({@link OwnerCheck}: only Chris's own devices on the tailnet; another
 * tailnet user, the LAN and the box itself get a 403) and forwards what passes to kitt's adapter, which listens on
 * loopback only. The gate puts the owner's identity on the forwarded request ({@code Tailscale-User-Login}) and removes
 * any such header the caller sent, so the adapter, and the inbox behind it, can trust it. Nothing here is stored.
 *
 * <p>Exposure: this class opens no socket until {@link #listen} is called; {@link KittGateStarter} calls it only with
 * {@code kitt.gate.enabled=true} (env {@code KITT_GATE_ENABLED}, off by default). {@link #listen} refuses an empty or
 * wildcard host like {@code gate.run()}, and, while {@code exposed} is false (the default), every host that is not
 * loopback, so a shadow gate can never take the place of the Python gate on the Tailscale address (port 8121). An
 * exposed gate listens on loopback or on one address in the tailnet range ({@code 100.64.0.0/10}) only: never the LAN.
 *
 * <p>HTTPS (H-033): with a certificate directory ({@code KITT_GATE_TLS_DIR}) the gate speaks TLS and nothing else: a
 * plain HTTP request on the port gets no answer, and if the certificate is missing or unusable the gate does not listen
 * (it never falls back to HTTP). The certificate is a Tailscale one ({@link GateTls}); a renewed file is picked up within
 * an hour without a restart. Without the directory (tests) the gate serves plain HTTP.
 */
public class KittGate {

    private static final Logger LOG = LoggerFactory.getLogger(KittGate.class);
    private static final Set<String> HOP = Set.of("connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailers", "transfer-encoding", "upgrade", "proxy-connection");
    /** The identity headers the gate sets itself; anything the caller sent under these names is dropped. */
    private static final Set<String> IDENTITY = Set.of("tailscale-user-login", "tailscale-user-name", "x-homelab-client",
            "x-forwarded-for", "x-kitt-gate");
    /** Set by the HTTP client itself: not forwarded as they are ({@code Host} is set on its own below, when allowed). */
    private static final Set<String> CLIENT_OWN = Set.of("host", "content-length", "expect");
    /**
     * The header with the gate secret: kitt's adapter refuses a request without it, so another local account that calls the
     * adapter on loopback cannot pass as the gate (and so as Chris).
     */
    static final String SECRET_HEADER = "X-Kitt-Gate";
    /**
     * Whether the JDK's HTTP client lets the gate set {@code Host} ({@code jdk.httpclient.allowRestrictedHeaders}, set by
     * {@code InboxBackendApplication.main} and by the test run). Kitt's adapter needs the browser's {@code Host}: it refuses
     * a POST whose {@code Origin} is another host, and without it every POST from the app is a 403 "wrong origin".
     */
    static boolean hostAllowed() {
        String allowed = System.getProperty("jdk.httpclient.allowRestrictedHeaders", "");
        return java.util.Arrays.stream(allowed.split(",")).anyMatch(h -> h.strip().equalsIgnoreCase("host"));
    }
    private static final int MAX_BODY = 5 * 1024 * 1024; // a voice turn is one upload of up to 4 MB (H-033)
    /**
     * How long kitt may take to answer with its response headers. It does not limit the body: an event stream sends its
     * headers at once and then stays open as long as the client and kitt keep it, so the gate has no time limit on an
     * open connection (docs/kitt.md, "Live streams").
     */
    private static final Duration HEADERS_TIMEOUT = Duration.ofSeconds(300);

    private final OwnerCheck owner;
    private final String upstream;
    private final boolean exposed;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final GateTls tls;
    private final Path secretFile;
    /** So a missing or unreadable secret is logged once, not on every request. */
    private volatile boolean secretWarned;
    private volatile HttpServer server;
    private volatile ScheduledExecutorService reloader;

    /** {@code upstream}: kitt's adapter, for example {@code http://127.0.0.1:8122}. */
    public KittGate(OwnerCheck owner, String upstream, boolean exposed) {
        this(owner, upstream, exposed, null);
    }

    /** {@code tlsDir}: the directory with {@code fullchain.pem} and {@code key.pem}; null or empty: plain HTTP (tests only). */
    public KittGate(OwnerCheck owner, String upstream, boolean exposed, Path tlsDir) {
        this(owner, upstream, exposed, tlsDir, null);
    }

    /** {@code secretFile}: the gate secret sent to kitt in {@link #SECRET_HEADER}; null: none is sent (tests). */
    public KittGate(OwnerCheck owner, String upstream, boolean exposed, Path tlsDir, Path secretFile) {
        this.secretFile = secretFile;
        if (!hostAllowed()) {
            LOG.warn("kitt gate: jdk.httpclient.allowRestrictedHeaders lacks host; kitt will refuse POSTs as 'wrong origin'");
        }
        this.tls = tlsDir == null ? null : new GateTls(tlsDir);
        this.owner = owner;
        this.upstream = upstream.replaceAll("/+$", "");
        this.exposed = exposed;
    }

    public boolean isListening() {
        return server != null;
    }

    /**
     * Listen on {@code host:port} (port 0: any free port). Empty when it refuses: an empty or wildcard host, or, in
     * shadow, a host that is not loopback. Otherwise the port it listens on.
     */
    public synchronized Optional<Integer> listen(String host, int port) throws IOException {
        if (host == null || host.isEmpty() || List.of("0.0.0.0", "::", "*").contains(host)) {
            LOG.warn("kitt gate: KITT_GATE_HOST is empty or a wildcard; the gate stays off");
            return Optional.empty();
        }
        InetAddress address = InetAddress.getByName(host);
        if (!exposed && !address.isLoopbackAddress()) {
            LOG.warn("kitt gate: shadow gate refuses to listen on {}: only loopback until the cut-over (H-027)", host);
            return Optional.empty();
        }
        if (exposed && !address.isLoopbackAddress() && !tailnet(address)) {
            LOG.warn("kitt gate: {} is not in the tailnet range 100.64.0.0/10; the gate stays off", host);
            return Optional.empty();
        }
        if (server != null) {
            throw new IllegalStateException("the gate is already listening");
        }
        HttpServer s;
        if (tls == null) {
            s = HttpServer.create(new InetSocketAddress(address, port), 0);
        } else {
            HttpsServer https = HttpsServer.create(new InetSocketAddress(address, port), 0);
            https.setHttpsConfigurator(tls.load()); // throws when there is no usable certificate: no listener, no HTTP
            s = https;
            watchCertificate(https);
        }
        s.createContext("/", this::forward);
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.start();
        server = s;
        LOG.info("kitt gate on {}:{}, forwarding to {}", host, s.getAddress().getPort(), upstream);
        return Optional.of(s.getAddress().getPort());
    }

    /** Once an hour: if the renewal timer replaced the certificate, load it; a bad new file keeps the old one. */
    private void watchCertificate(HttpsServer https) {
        reloader = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "kitt-gate-cert");
            t.setDaemon(true);
            return t;
        });
        reloader.scheduleWithFixedDelay(() -> {
            try {
                if (tls.changed()) {
                    https.setHttpsConfigurator(tls.load());
                    LOG.info("kitt gate: loaded the renewed certificate");
                }
            } catch (IOException | RuntimeException e) {
                LOG.warn("kitt gate: could not load the renewed certificate, keeping the old one: {}", e.toString());
            }
        }, 1, 1, TimeUnit.HOURS);
    }

    private static boolean tailnet(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 0x40;
    }

    public synchronized void stop() {
        if (reloader != null) {
            reloader.shutdownNow();
            reloader = null;
        }
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    /**
     * The gate secret, read on every request (a few bytes; a file written after the start is picked up). Null without a
     * file or when it cannot be read: then nothing is sent, and kitt refuses the request if it expects a secret.
     */
    private String secret() {
        if (secretFile == null) {
            return null;
        }
        try {
            String s = java.nio.file.Files.readString(secretFile, StandardCharsets.UTF_8).strip();
            if (!s.isEmpty()) {
                secretWarned = false;
                return s;
            }
            warnSecret("it is empty");
        } catch (IOException | RuntimeException e) {
            warnSecret(e.toString());
        }
        return null;
    }

    private void warnSecret(String why) {
        if (!secretWarned) {
            secretWarned = true;
            LOG.warn("kitt gate: no gate secret from {} ({}); kitt refuses requests without it", secretFile, why);
        }
    }

    private static void refuse(HttpExchange x, int code, String text) throws IOException {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.sendResponseHeaders(code, data.length);
        try (OutputStream out = x.getResponseBody()) {
            out.write(data);
        }
    }

    private void forward(HttpExchange x) throws IOException {
        try (x) {
            String ip = x.getRemoteAddress().getAddress().getHostAddress();
            ip = ip.startsWith("::ffff:") ? ip.substring(7) : ip;
            Verdict verdict = owner.allowed(ip);
            if (!verdict.ok()) {
                refuse(x, 403, "Only from your own devices on the tailnet.\n");
                return;
            }
            String length = x.getRequestHeaders().getFirst("Content-Length");
            long n;
            try {
                n = length == null || length.isBlank() ? 0 : Long.parseLong(length.strip());
            } catch (NumberFormatException e) {
                refuse(x, 400, "bad request\n");
                return;
            }
            if (n < 0) {
                refuse(x, 400, "bad request\n");
                return;
            }
            if (n > MAX_BODY) { // stricter than gate.py, which cuts the body and keeps the length
                refuse(x, 413, "request too large\n");
                return;
            }
            byte[] body = x.getRequestBody().readNBytes((int) n);
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(upstream + x.getRequestURI().toString()))
                    .timeout(HEADERS_TIMEOUT);
            for (Map.Entry<String, List<String>> h : x.getRequestHeaders().entrySet()) {
                String name = h.getKey().toLowerCase(Locale.ROOT);
                if (HOP.contains(name) || IDENTITY.contains(name) || CLIENT_OWN.contains(name)) {
                    continue;
                }
                for (String v : h.getValue()) {
                    req.header(h.getKey(), v);
                }
            }
            String host = x.getRequestHeaders().getFirst("Host");
            if (host != null && !host.isBlank() && hostAllowed()) {
                req.header("Host", host.strip());
            }
            String secret = secret();
            if (secret != null) {
                req.header(SECRET_HEADER, secret);
            }
            String login = owner.owner() == null ? "" : owner.owner();
            req.header("Tailscale-User-Login", login).header("Tailscale-User-Name", verdict.who());
            req.method(x.getRequestMethod(), body.length == 0 && !"POST".equals(x.getRequestMethod())
                    && !"PUT".equals(x.getRequestMethod()) && !"PATCH".equals(x.getRequestMethod())
                    ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
            HttpResponse<InputStream> res;
            try {
                res = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
            } catch (IOException | RuntimeException e) {
                LOG.debug("kitt gate: upstream {} failed: {}", upstream, e.toString());
                refuse(x, 502, "kitt is not running.\n");
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                refuse(x, 502, "kitt is not running.\n");
                return;
            }
            res.headers().map().forEach((k, vs) -> {
                String name = k.toLowerCase(Locale.ROOT);
                if (!HOP.contains(name) && !name.equals("content-length")) {
                    vs.forEach(v -> x.getResponseHeaders().add(k, v));
                }
            });
            x.getResponseHeaders().set("Connection", "close");
            boolean head = x.getRequestMethod().equals("HEAD");
            x.sendResponseHeaders(res.statusCode(), head ? -1 : 0); // 0: stream as it arrives
            if (head) {
                return;
            }
            try (InputStream in = res.body(); OutputStream out = x.getResponseBody()) {
                byte[] buf = new byte[8192];
                int read;
                while ((read = in.read(buf)) > 0) {
                    out.write(buf, 0, read);
                    out.flush();
                }
            } catch (IOException e) {
                // the browser left, or kitt stopped mid-stream
            }
        }
    }
}
