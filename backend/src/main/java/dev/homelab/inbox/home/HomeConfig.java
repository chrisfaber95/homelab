package dev.homelab.inbox.home;

import dev.homelab.inbox.read.Settings;
import java.time.Clock;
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
}
