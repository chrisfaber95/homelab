package dev.homelab.inbox.read;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.CoreFixture;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole body of {@code GET /api/overview} for one fixed moment, with every card filled. The expected answer
 * ({@code overview/expected.json}) was made by the code from before the cards became classes of their own (HL-17).
 */
@SpringBootTest(properties = "backend.secret=test-secret")
class OverviewServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private static final Path DIR = files();

    @TestConfiguration
    static class FixedBox {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }

        @Bean
        @Primary
        Settings fixedSettings() {
            return new Settings(DIR, Map.of("DEPLOY_STATE", DIR.resolve("state").toString(), "LLM_URL", "http://127.0.0.1:9",
                    "REPOS_CONF", DIR.resolve("repos.conf").toString()));
        }
    }

    private static Path files() {
        try {
            Path d = Files.createTempDirectory("overview");
            write(d, "inbox.conf", "RUNNER_HOME=\"" + d.resolve("home") + "\"\nMONITOR_DIR=\"" + d.resolve("monitor")
                    + "\"\nLOG_FILE=\"" + d.resolve("changes.jsonl") + "\"\nLLM_MODEL=\"local\"\nFORGE_URL=\"http://127.0.0.1:9\"\n");
            write(d, "services.conf", "Forge | http://forge:1 | builds\nSearch | http://search:2 | finds\n");
            write(d, "clients.json", "{\"clients\": {\"kitt\": {\"permissions\": [\"read\", \"ask\", \"nonsense\"]}}}");
            write(d, "repos.conf", "");
            write(d, "monitor/checks.json", "{\"disk\": {\"status\": \"OK\", \"text\": \"40%\", \"since\": \"2026-12-01T00:00:00+00:00\"},"
                    + " \"gpu\": {\"status\": \"WARN\", \"text\": \"hot\"}, \"odd\": {}}");
            write(d, "monitor/last.json", "{\"at\": \"2026-12-10T11:58:00+00:00\"}");
            write(d, "monitor/backup.json", "{\"ok\": true, \"at\": \"2026-12-10T03:00:00+00:00\", \"free_pct\": 61}");
            write(d, "state/app.json", "{\"deployed_sha\": \"abc\", \"last_deploy\": {\"ok\": false, \"at\": \"2026-12-09T10:00:00+00:00\"}}");
            write(d, "state/other.json", "{\"sync_error\": \"no\"}");
            write(d, "state/_skipped.json", "{}");
            write(d, "changes.jsonl", """
                    {"kind": "change", "change": "0001-a", "summary": "first", "ok": true, "at": "2026-12-09T10:00:00+00:00"}
                    {"kind": "instant", "action": "restart", "args": ["app", 2], "ok": true, "user": "claude", "reason": "stuck", "at": "2026-12-09T11:00:00+00:00"}
                    {"kind": "change", "result": "failed", "ok": false, "at": "2026-12-09T12:00:00+00:00"}
                    """);
            write(d, "home/jobs-repo/jobs/report.md", "---\nname: report\nwhen: every morning\nschedule: \"0 7 * * *\"\nkind: box-report\n"
                    + "model: local\nminutes: 5\n---\n\nReport.\n");
            write(d, "home/jobs-repo/jobs/broken.md", "no front matter\n");
            Files.createDirectories(d.resolve("home/logs"));
            return d;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void write(Path dir, String name, String text) throws IOException {
        Path f = dir.resolve(name);
        Files.createDirectories(f.getParent());
        Files.writeString(f, text);
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        String url = CoreFixture.url();
        String user = CoreFixture.user();
        r.add("spring.datasource.url", () -> url);
        r.add("spring.datasource.username", () -> user);
        r.add("inbox.config-dir", DIR::toString);
    }

    @Autowired
    OverviewService overview;

    final JsonMapper json = JsonMapper.builder().build();

    private static void sql(String... statements) throws Exception {
        try (Connection c = DriverManager.getConnection(CoreFixture.url(), CoreFixture.user(), null); Statement s = c.createStatement()) {
            for (String statement : statements) {
                s.execute(statement);
            }
        }
    }

    @BeforeEach
    void tasksAndRuns() throws Exception {
        clean();
        String task = "INSERT INTO tasks (id, repo, text, status, created, started, session, job, model, answer, question) VALUES ";
        String run = "INSERT INTO job_runs (id, job, kind, created, started, dispatched, status, summary, task_id, minutes) VALUES ";
        sql(task + "(9001, 'app', 'Fix the page', 'running', '2026-12-10T11:00:00+00:00', '2026-12-10T11:01:00+00:00', 'a', NULL, 'claude-x', NULL, NULL)",
                task + "(9002, 'app', 'Later', 'queued', '2026-12-10T11:30:00+00:00', NULL, 'b', NULL, NULL, NULL, NULL)",
                task + "(9003, 'app', 'Chore', 'answered', '2026-12-08T09:00:00+00:00', NULL, 'c', 'gone', NULL, 'Done well', NULL)",
                run + "(9001, 'report', 'box-report', '2026-12-09T06:00:00+00:00', '2026-12-09T06:00:05+00:00', NULL, 'ok', 'All fine', NULL, NULL)",
                run + "(9002, 'gone', 'repo-chore', '2026-12-08T09:00:00+00:00', NULL, '2026-12-08T09:00:00+00:00', 'queued', NULL, 9003, 15)",
                run + "(9003, 'report', 'box-report', '2026-12-10T11:55:00+00:00', '2026-12-10T11:55:00+00:00', NULL, 'running', NULL, NULL, NULL)");
    }

    @AfterEach
    void clean() throws Exception {
        sql("TRUNCATE tasks, job_runs RESTART IDENTITY CASCADE");
    }

    @Test
    void everyCardHasTheAnswerItHadBeforeTheSplit() throws Exception {
        String expected = new String(getClass().getResourceAsStream("/overview/expected.json").readAllBytes(), StandardCharsets.UTF_8);

        assertThat(json.writerWithDefaultPrettyPrinter().writeValueAsString(overview.overview())).isEqualTo(expected.strip());
    }
}
