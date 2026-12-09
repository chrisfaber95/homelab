package dev.homelab.inbox.home;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.read.Settings;
import java.time.Clock;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/** Wires the home module. The store lives in {@code HOME_DIR} (default {@code <runner home>/home}). */
@Configuration
public class HomeConfig {

    @Bean
    HomeStoreHolder homeStoreHolder(Settings settings, JsonMapper json) {
        return new HomeStoreHolder(new HomeStore(settings.homeDir(), json));
    }

    @Bean
    HomeService homeService(HaClient ha, HomeStoreHolder store, ConfigHomePolicy policy) {
        return new HomeService(ha, store.get(), policy, Clock.systemUTC());
    }

    /**
     * The model that reads chat messages for home commands, chosen per message by the switch "Kitt uses Claude"
     * ({@code kitt_claude}, on unless turned off): Claude with ANSWER_MODEL, or Ollama directly (never the router).
     */
    @Bean
    LocalModel homeLocalModel(Settings settings, RouteClaude claude, ConversationStore conversation) {
        LocalModel local = new OllamaModel(settings.ollamaUrl(), settings.homeIntentModel(),
                settings.confInt("LLM_NUM_CTX", 4096), Duration.ofSeconds(settings.confInt("HOME_INTENT_TIMEOUT", 60)));
        LocalModel byClaude = new ClaudeIntentModel(claude);
        return (system, user) -> (conversation.switchOn(KITT_CLAUDE) ? byClaude : local).completeJson(system, user);
    }

    /** The switch "Kitt uses Claude" on the homelab page (docs/kitt.md, "Which model answers"). */
    public static final String KITT_CLAUDE = "kitt_claude";

    @Bean
    HomeIntent homeIntent(HomeService home, LocalModel model) {
        return new HomeIntent(home, model);
    }
}
