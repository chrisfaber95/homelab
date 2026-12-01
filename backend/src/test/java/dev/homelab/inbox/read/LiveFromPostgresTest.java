package dev.homelab.inbox.read;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.CoreFixture;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code GET /api/live} reads the running tasks from PostgreSQL, where the inbox writes them, and never from the old
 * SQLite {@code inbox.db}. The home of the runner holds a stale {@code inbox.db} with a running task of its own: it must
 * not show up, while a task started (and later finished) in PostgreSQL does.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "backend.secret=test-secret")
class LiveFromPostgresTest {

    static final Path DIR;
    static final long STALE_SQLITE_ID = 9100;

    static {
        try {
            DIR = Files.createTempDirectory("live-pg");
            Files.writeString(DIR.resolve("inbox.conf"), "RUNNER_HOME=\"" + DIR.resolve("home") + "\"\n");
            Files.createDirectories(DIR.resolve("home/logs"));
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + DIR.resolve("home/inbox.db"));
                    Statement s = c.createStatement()) {
                s.execute("CREATE TABLE tasks (id INTEGER PRIMARY KEY, repo TEXT, text TEXT, status TEXT, created TEXT,"
                        + " started TEXT, job TEXT, model TEXT)");
                s.execute("INSERT INTO tasks (id, repo, text, status, created, started) VALUES (" + STALE_SQLITE_ID
                        + ", 'homelab', 'stale sqlite task', 'running', '2026-11-01T10:00:00+00:00', '2026-11-01T10:00:00+00:00')");
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> url());
        r.add("spring.datasource.username", () -> user());
        r.add("inbox.config-dir", DIR::toString);
    }

    private static String url() {
        try {
            return CoreFixture.url();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String user() {
        try {
            return CoreFixture.user();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Value("${local.server.port}")
    int port;

    final JsonMapper json = JsonMapper.builder().build();

    @AfterEach
    void clean() throws Exception {
        sql("DELETE FROM tasks WHERE id IN (9001, 9002)");
    }

    private void sql(String statement) throws Exception {
        try (Connection c = DriverManager.getConnection(url(), user(), null); Statement s = c.createStatement()) {
            s.execute(statement);
        }
    }

    private List<String> liveKeys() throws Exception {
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/live"))
                .header("X-Inbox-Facade", "test-secret").GET().build();
        HttpResponse<String> res = HttpClient.newHttpClient().send(r, HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
        List<String> keys = new ArrayList<>();
        for (JsonNode item : json.readTree(res.body()).get("items")) {
            keys.add(item.get("key").asString());
        }
        return keys;
    }

    private void task(long id, String status) throws Exception {
        sql("INSERT INTO tasks (id, repo, text, status, created, started, session) VALUES (" + id
                + ", 'homelab', 'task " + id + "', '" + status + "', '2026-12-01T10:00:00+00:00',"
                + " '2026-12-01T10:00:00+00:00', 's" + id + "')");
    }

    @Test
    void aStartedTaskAppearsAndAFinishedOneLeaves() throws Exception {
        assertThat(liveKeys()).doesNotContain("t9001");

        task(9001, "running");
        assertThat(liveKeys()).contains("t9001");

        sql("UPDATE tasks SET status='merged', ended='2026-12-01T10:05:00+00:00' WHERE id=9001");
        assertThat(liveKeys()).doesNotContain("t9001");
    }

    @Test
    void aRunningTaskInTheOldSqliteFileIsNotShown() throws Exception {
        task(9002, "running");
        assertThat(liveKeys()).contains("t9002").doesNotContain("t" + STALE_SQLITE_ID);
    }
}
