package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.CommandRunner.Command;
import dev.homelab.inbox.core.CommandRunner.Finished;
import dev.homelab.inbox.read.Settings;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** When a brief became a draft, asked of a real git repo in a temporary folder. */
class DraftSinceTest {

    private static final String BRIEF = "homelab/briefs/H-1.md";

    @TempDir
    Path tmp;
    Path repo;
    LiveBriefs briefs;

    /** Runs git itself, without the box's settings; every other command is refused. */
    private static Finished git(Command c) {
        assertThat(c.args().get(0)).isEqualTo("git");
        try {
            ProcessBuilder b = new ProcessBuilder(c.args()).redirectErrorStream(true);
            b.environment().putAll(Map.of("GIT_CONFIG_GLOBAL", "/dev/null", "GIT_CONFIG_SYSTEM", "/dev/null"));
            b.environment().putAll(c.env());
            Process p = b.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return new Finished(p.waitFor(), out, "", false);
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void git(String at, String... args) {
        List<String> all = new ArrayList<>(List.of("git", "-C", repo.toString(), "-c", "user.name=t", "-c", "user.email=t@t"));
        all.addAll(List.of(args));
        Finished f = git(Command.of(all).withEnv(Map.of("GIT_AUTHOR_DATE", at, "GIT_COMMITTER_DATE", at)));
        assertThat(f.code()).as(f.stdout()).isZero();
    }

    private void commit(String at, String status, String text) throws IOException {
        Files.createDirectories(repo.resolve(BRIEF).getParent());
        Files.writeString(repo.resolve(BRIEF), "---\nid: H-1\nstatus: " + status + "   # draft | approved\n---\n" + text + "\n");
        git(at, "add", "-A");
        git(at, "commit", "--quiet", "-m", status);
    }

    /** What the clone knows as {@code origin/main}. */
    private void pushed() {
        git("2026-11-01T00:00:00Z", "update-ref", "refs/remotes/origin/main", "main");
    }

    @BeforeEach
    void setUp() throws IOException {
        repo = tmp.resolve("repos/product");
        Files.createDirectories(repo);
        git("2026-11-01T00:00:00Z", "init", "--quiet", "-b", "main");
        git("2026-11-01T00:00:00Z", "commit", "--quiet", "--allow-empty", "-m", "start");
        Settings conf = new Settings(tmp.resolve("config"), Map.of("INBOX_RUNNER_HOME", tmp.toString()));
        briefs = new LiveBriefs(new ServiceGit(DraftSinceTest::git, conf), null, conf);
    }

    @Test
    void aLaterEditOfTheTextDoesNotChangeTheDate() throws IOException {
        commit("2026-11-02T10:00:00+01:00", "draft", "one");
        commit("2026-11-03T10:00:00Z", "draft", "two");
        pushed();
        assertThat(briefs.draftSince(BRIEF)).isEqualTo(Instant.parse("2026-11-02T09:00:00Z"));
    }

    @Test
    void aBriefThatIsADraftAgainCountsFromThen() throws IOException {
        commit("2026-11-02T10:00:00Z", "draft", "one");
        commit("2026-11-03T10:00:00Z", "needs-design", "one");
        commit("2026-11-04T10:00:00Z", "draft", "one");
        pushed();
        assertThat(briefs.draftSince(BRIEF)).isEqualTo(Instant.parse("2026-11-04T10:00:00Z"));
    }

    @Test
    void aBriefMergedAsADraftCountsFromItsMerge() throws IOException {
        git("2026-11-02T10:00:00Z", "switch", "--quiet", "-c", "brief/H-1");
        commit("2026-11-02T10:00:00Z", "draft", "one");
        git("2026-11-05T10:00:00Z", "switch", "--quiet", "main");
        git("2026-11-05T10:00:00Z", "merge", "--quiet", "--no-ff", "-m", "merge", "brief/H-1");
        pushed();
        assertThat(briefs.draftSince(BRIEF)).isEqualTo(Instant.parse("2026-11-05T10:00:00Z"));
    }

    @Test
    void aFileWithoutHistoryHasNoDate() {
        pushed();
        assertThat(briefs.draftSince(BRIEF)).isNull();
    }
}
