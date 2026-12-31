package dev.homelab.inbox.limit;

import dev.homelab.inbox.conversation.ConversationDb;
import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.door.Ports.Peers;
import dev.homelab.inbox.door.ProcPeers;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.read.Settings;
import dev.homelab.inbox.stock.KvPersist;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import tools.jackson.databind.json.JsonMapper;

/** Wires the one place that knows Claude's usage limit (HL-7, docs/inbox-backend.md, "The Claude usage limit"). */
@Configuration
class LimitConfig {

    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "claude-limit");
        t.setDaemon(true);
        return t;
    });

    @Bean
    LimitMemory claudeLimit(ConversationDb db, Clock clock, JsonMapper json, ChangeBus changes, Settings settings,
                            @Value("${limit.probe.enabled:true}") boolean probe) {
        return new LimitMemory(new KvPersist((ConnectionSource) db::open, LimitMemory.KEY), clock, json, changes,
                (delay, task) -> timer.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS),
                probe ? new RouterProbe(settings.routerUrl()) : () -> { });
    }

    @Bean
    LocalAccounts limitAccounts(@Value("${limit.accounts:claude,forge}") List<String> names) {
        Map<String, Peers> accounts = new LinkedHashMap<>();
        names.forEach(n -> accounts.put(n, ProcPeers.system(n)));
        return new LocalAccounts(accounts);
    }

    @EventListener(ApplicationReadyEvent.class)
    void ready(ApplicationReadyEvent e) {
        e.getApplicationContext().getBean(LimitMemory.class).start();
    }

    @jakarta.annotation.PreDestroy
    void close() {
        timer.shutdownNow();
    }
}
