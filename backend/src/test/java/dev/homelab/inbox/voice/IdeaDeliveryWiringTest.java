package dev.homelab.inbox.voice;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.CoreFixture;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * H-038, the bug of 2026-12-15: a run finished, but nothing delivered its result, because no one listened to
 * {@link IdeaRuns#onEnd}. This starts the real application context with a fake model (never a real Claude call) and
 * checks that a finished run lands in the conversation, the way kitt's chat and the Discord bot read it.
 */
@SpringBootTest(properties = {"backend.secret=test-secret"})
class IdeaDeliveryWiringTest {

    static final Path DIR;

    static {
        try {
            DIR = Files.createTempDirectory("idea-delivery-wiring");
            Files.createDirectories(DIR.resolve("config"));
            Files.writeString(DIR.resolve("config/inbox.conf"), "RUNNER_HOME=\"" + DIR.resolve("home") + "\"\n");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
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

    static final String RESULT = "1. A thing nobody has built yet. 2. Another new thing.";

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        IdeaModel fakeIdeaModel() {
            return (request, partial) -> IdeaModel.Outcome.done(RESULT);
        }
    }

    @Autowired
    IdeaRuns runs;

    @Autowired
    ConversationStore store;

    @Test
    void aFinishedRunLandsInTheConversation() throws Exception {
        try (var c = CoreFixture.db().open(); var st = c.createStatement()) {
            st.execute("INSERT INTO kv (key, value) VALUES ('" + ConversationStore.MARKER
                    + "', 'imported') ON CONFLICT (key) DO NOTHING");
            st.execute("TRUNCATE conversation RESTART IDENTITY");
        }
        assertThat(runs.start("brainstorm something new", null).started()).isTrue();
        Map<String, Object> entry = null;
        for (int i = 0; i < 500 && entry == null; i++) {
            entry = ideaEntry();
            if (entry == null) {
                Thread.sleep(10);
            }
        }
        assertThat(entry).as("the run's result is in the conversation").isNotNull();
        assertThat(String.valueOf(entry.get("text"))).contains(RESULT);
        assertThat(entry.get("client")).isEqualTo("kitt");
        assertThat(entry.get("author")).isEqualTo("claude");
    }

    private Map<String, Object> ideaEntry() {
        List<Map<String, Object>> entries = store.read(0, 100);
        return entries.stream().filter(e -> String.valueOf(e.get("ref")).startsWith("idea:")).findFirst().orElse(null);
    }
}
