package dev.homelab.inbox.home;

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

    /** The local model that reads chat messages for home commands: Ollama directly, never through the router. */
    @Bean
    LocalModel homeLocalModel(Settings settings) {
        return new OllamaModel(settings.ollamaUrl(), settings.homeIntentModel(), settings.confInt("LLM_NUM_CTX", 4096),
                Duration.ofSeconds(settings.confInt("HOME_INTENT_TIMEOUT", 60)));
    }

    @Bean
    HomeIntent homeIntent(HomeService home, LocalModel model) {
        return new HomeIntent(home, model);
    }
}
