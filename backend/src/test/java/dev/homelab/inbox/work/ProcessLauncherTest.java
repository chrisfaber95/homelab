package dev.homelab.inbox.work;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.ProcessCommandRunner;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The real launcher with a shell script as the session: a killed session leaves nothing of its process tree behind. */
class ProcessLauncherTest {

    /** Starts a child, then exits as soon as its stdin closes. */
    private static final String ENDS_WITH_ITS_INPUT = "sleep 300 >/dev/null 2>&1 & echo $! > \"$0\"; cat >/dev/null";

    @TempDir
    Path dir;
    private String denied;

    @BeforeEach
    void allowRealProcesses() {
        denied = System.getProperty(ProcessCommandRunner.DENY_PROPERTY);
        System.clearProperty(ProcessCommandRunner.DENY_PROPERTY);
    }

    @AfterEach
    void restore() {
        if (denied != null) {
            System.setProperty(ProcessCommandRunner.DENY_PROPERTY, denied);
        }
    }

    private long childPid(Path file) throws Exception {
        WorkingSessionsTest.until("the child's pid", () -> {
            try {
                return Files.exists(file) && !Files.readString(file).isBlank();
            } catch (IOException e) {
                return false;
            }
        });
        return Long.parseLong(Files.readString(file).strip());
    }

    @Test
    void theChildrenOfASessionThatExitsAsSoonAsItsInputClosesAreGoneToo() throws Exception {
        for (int i = 0; i < 10; i++) { // the root and the listing of its children race: once is not enough to see it lost
            Path pid = dir.resolve("pid-" + i);
            WorkProc session = new ProcessLauncher(List.of("sh", "-c", ENDS_WITH_ITS_INPUT, pid.toString()), 1)
                    .start(new WorkLauncher.Launch(1, "session", false, false), line -> { }, code -> { });
            long child = childPid(pid);
            session.kill();
            assertThat(session.alive()).isFalse();
            assertThat(WorkingSessionsTest.alive(child)).as("the child of session " + i).isFalse();
        }
    }

    @Test
    void theTreeIsListedBeforeTheRootIsAskedToStop() throws Exception {
        Path pid = dir.resolve("pid");
        Process root = new ProcessBuilder("sh", "-c", ENDS_WITH_ITS_INPUT, pid.toString()).start();
        long child = childPid(pid);
        new ProcessCommandRunner(1).killTree(root, () -> {
            try (InputStream out = root.getInputStream()) {
                root.getOutputStream().close();
                root.waitFor(); // the root is gone before anything else happens
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(WorkingSessionsTest.alive(child)).isFalse();
    }
}
