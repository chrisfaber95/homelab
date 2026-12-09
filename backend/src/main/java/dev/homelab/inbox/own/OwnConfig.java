package dev.homelab.inbox.own;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.door.KittDoor;
import dev.homelab.inbox.home.HomeAssistant;
import dev.homelab.inbox.read.Settings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/** Wires kitt's own-actions settings (H-036) and hands them to kitt's door. Nothing here acts: it only stores and reports. */
@Configuration
public class OwnConfig {

    @Bean
    OwnSettings ownSettings(ConversationStore conversation, JsonMapper json) {
        return new OwnSettings(conversation, json);
    }

    @Bean
    ClaudeLimit claudeLimit(Settings settings, JsonMapper json) {
        return new RouterClaudeLimit(settings.routerUrl(), json);
    }

    @Bean
    OwnService ownService(OwnSettings settings, ClaudeLimit limit, HomeAssistant ha, KittDoor door) {
        OwnService own = new OwnService(settings, limit, ha);
        door.attachOwn(own);
        return own;
    }
}
