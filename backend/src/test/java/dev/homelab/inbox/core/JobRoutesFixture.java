package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.frontdoor.Csrf;
import dev.homelab.inbox.frontdoor.Tailscale;
import dev.homelab.inbox.frontdoor.TailnetAccess;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real HTTP behind the front door (H-028 W3) for the routes of jobs, research and agents. The shadow effects are wired, so no
 * Claude run, task or notification starts.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {"backend.secret=test-secret", "inbox.front-door.enabled=true"})
@Import({JobRoutesFixture.Fakes.class, JobRoutesFixture.FakeWriter.class}) // those of a superclass are not found by themselves
abstract class JobRoutesFixture {

    static final String JSON_UTF8 = "application/json;charset=utf-8";
    static final Path DIR;

    static {
        try {
            DIR = Files.createTempDirectory("task-routes");
            Files.createDirectories(DIR.resolve("config"));
            Files.createDirectories(DIR.resolve("home/logs"));
            Files.writeString(DIR.resolve("config/inbox.conf"), "RUNNER_HOME=\"" + DIR.resolve("home") + "\"\n");
            Files.writeString(DIR.resolve("home/new-repos.json"), "{\"alpha\": \"owner/alpha\"}");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        r.add("spring.datasource.url", () -> {
            try {
                return CoreFixture.url();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        r.add("spring.datasource.username", () -> {
            try {
                return CoreFixture.user();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        r.add("inbox.config-dir", () -> DIR.resolve("config").toString());
    }

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        Csrf csrf() {
            return new Csrf(DIR.resolve("csrf-secret"));
        }

        /** Everyone is the owner here (INBOX_ALLOW_ALL): the access check has its own tests. */
        @Bean
        @Primary
        TailnetAccess tailnet() {
            Tailscale none = new Tailscale() {
                @Override
                public String status() throws IOException {
                    throw new IOException("no tailscale in tests");
                }

                @Override
                public String whois(String ip) throws IOException {
                    throw new IOException("no tailscale in tests");
                }
            };
            return new TailnetAccess(none, JsonMapper.builder().build(), System::nanoTime, true);
        }
    }

    /** Records the writes of the job files: the jobs clone is not part of this test. */
    static final List<String> SAVED = new java.util.concurrent.CopyOnWriteArrayList<>();
    static volatile RuntimeException saveFails;

    @TestConfiguration
    static class FakeWriter {
        @Bean
        @Primary
        dev.homelab.inbox.jobs.JobsWriter writer() {
            return new dev.homelab.inbox.jobs.JobsWriter(null, null) {
                @Override
                public boolean save(String name, String text, String message) {
                    if (saveFails != null) {
                        throw saveFails;
                    }
                    SAVED.add("save " + name + "|" + (text == null ? "-" : text) + "|" + message);
                    return true;
                }

                @Override
                public boolean pause(String name, boolean paused, String message) {
                    if (saveFails != null) {
                        throw saveFails;
                    }
                    SAVED.add((paused ? "pause " : "resume ") + name + "|" + message);
                    return true;
                }
            };
        }
    }

    @Autowired
    ShadowEffects effects;

    @Value("${local.server.port}")
    int port;

    @Autowired
    Csrf csrf;

    final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    final JsonMapper json = JsonMapper.builder().build();
    ConnectionSource db;
    long next = 1000;

    @BeforeEach
    void clean() throws Exception {
        db = CoreFixture.db();
        CoreFixture.clear(db);
        try (Connection c = db.open(); var st = c.createStatement()) {
            st.execute("TRUNCATE drafts, job_runs RESTART IDENTITY");
            st.execute("DELETE FROM kv WHERE key LIKE 'switch:%'");
        }
        Path agents = DIR.resolve("home/repos/homelab/agents");
        if (Files.isDirectory(agents)) {
            try (var files = Files.list(agents)) {
                for (Path p : files.toList()) {
                    Files.delete(p);
                }
            }
        }
        SAVED.clear();
        saveFails = null;
        Path jobs = DIR.resolve("home/jobs-repo/jobs");
        Files.createDirectories(jobs);
        try (var files = Files.list(jobs)) {
            for (Path p : files.toList()) {
                Files.delete(p);
            }
        }
        Files.writeString(jobs.resolve("pulse.md"), VALID);
        Files.writeString(jobs.resolve("broken.md"), "geen kop");
        Path dist = DIR.resolve("frontend/dist");
        Files.deleteIfExists(dist.resolve("index.html"));
        try (var logs = Files.list(DIR.resolve("home/logs"))) {
            for (Path p : logs.toList()) {
                Files.delete(p);
            }
        }
    }

    // ---- helpers

    record Reply(HttpResponse<String> raw) {
        int status() {
            return raw.statusCode();
        }

        String body() {
            return raw.body();
        }

        String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }
    }

    Reply send(String method, String path, String form, boolean origin, boolean token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Inbox-Facade", "test-secret").header("Content-Type", "application/x-www-form-urlencoded");
        if (origin) {
            b.header("Origin", "http://127.0.0.1:" + port);
        }
        String body = form == null ? "" : form;
        if (token && !method.equals("GET")) {
            body += (body.isEmpty() ? "" : "&") + "csrf=" + csrf.token();
        }
        b.method(method, method.equals("GET") ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return new Reply(client.send(b.build(), HttpResponse.BodyHandlers.ofString()));
    }

    Reply get(String path) throws Exception {
        return send("GET", path, null, false, false);
    }

    Reply post(String path, String form) throws Exception {
        return send("POST", path, form, true, true);
    }

    JsonNode ok(String path) throws Exception {
        Reply r = get(path);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.header("Content-Type")).isEqualTo(JSON_UTF8);
        return json.readTree(r.body());
    }

    void assertRedirect(Reply r, String location) {
        assertThat(r.status()).as(r.body()).isEqualTo(303);
        assertThat(r.header("Location")).isEqualTo(location);
    }

    static final String VALID = "---\nname: pulse\nkind: box-report\nmodel: local\nschedule: 0 7 * * *\n---\nVat het samen.";

    long draft(String status, String base, String text) throws Exception {
        try (Connection c = db.open(); var st = c.prepareStatement(
                "INSERT INTO drafts(created, request, base, status, text) VALUES (?,?,?,?,?) RETURNING id")) {
            st.setString(1, "2026-11-26T09:00:00+00:00");
            st.setString(2, "een box report");
            st.setString(3, base);
            st.setString(4, status);
            st.setString(5, text);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    long run(String status, String kind, String taskId) throws Exception {
        try (Connection c = db.open(); var st = c.prepareStatement(
                "INSERT INTO job_runs(job, kind, model, created, status, task_id) VALUES (?,?,?,?,?,?) RETURNING id")) {
            st.setString(1, "pulse");
            st.setString(2, kind);
            st.setString(3, "local");
            st.setString(4, "2026-11-26T09:00:00+00:00");
            st.setString(5, status);
            if (taskId == null) {
                st.setObject(6, null);
            } else {
                st.setInt(6, Integer.parseInt(taskId));
            }
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    String scalar(String sql, long id) throws Exception {
        try (Connection c = db.open(); var st = c.prepareStatement(sql)) {
            st.setLong(1, id);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    String scalar(String sql) throws Exception {
        try (Connection c = db.open(); var st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    static String form(String key, String value) {
        return key + "=" + java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    void assertNotFoundPage(Reply r, String what) {
        assertThat(r.status()).as(what).isEqualTo(404);
        assertThat(r.body()).as(what).contains("Not found.");
    }
}
