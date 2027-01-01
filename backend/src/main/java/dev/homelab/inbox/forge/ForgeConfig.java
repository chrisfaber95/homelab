package dev.homelab.inbox.forge;

import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.read.Settings;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/** The one connection to forge. */
@Configuration
public class ForgeConfig {

    /** Forge writes a comment after 15 quiet seconds; missing two of them means the connection is dead. */
    private static final Duration SILENCE = Duration.ofSeconds(40);

    @Bean(destroyMethod = "close")
    ForgeFeed forgeFeed(Settings settings, JsonMapper json, ChangeBus bus) {
        return new ForgeFeed(new ForgeClient(settings.forgeUrl(), json, SILENCE), bus, ForgeFeed.Delays.NORMAL);
    }
}
