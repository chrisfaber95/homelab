package dev.homelab.inbox.door;

import dev.homelab.inbox.conversation.Clients;
import dev.homelab.inbox.conversation.ConversationDb;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.Effects.Notifier;
import dev.homelab.inbox.core.TaskActions;
import dev.homelab.inbox.core.TaskStore;
import dev.homelab.inbox.door.Ports.Briefs;
import dev.homelab.inbox.door.Ports.Health;
import dev.homelab.inbox.door.Ports.JobsPort;
import dev.homelab.inbox.door.Ports.Logs;
import dev.homelab.inbox.door.Ports.OwnerCheck;
import dev.homelab.inbox.door.Ports.Peers;
import dev.homelab.inbox.door.Ports.Search;
import dev.homelab.inbox.home.HomeIntent;
import dev.homelab.inbox.read.Jobs;
import dev.homelab.inbox.read.Settings;
import java.time.Clock;
import java.util.concurrent.ExecutorService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wires the chat actions, the kitt door, the chat door and the gate (H-026 K7) in shadow. Every part is an object that
 * does nothing until it is called, and nothing calls it: there is no route, no listener and no scheduled job here, so
 * the exposure of the box is what it was (the Python inbox serves the doors, the Python gate listens on 8121). The ports
 * to briefs, jobs and search are {@link LivePorts} when the core runs live and {@link ShadowPorts} otherwise, and the effects are the
 * shadow effects of the core ({@code CoreConfig}): nothing is built, run, merged or sent.
 */
@Configuration
class DoorConfig {

    @Bean
    DoorSettings doorSettings(Settings conf) {
        return DoorSettings.from(conf);
    }

    /**
     * The real briefs, jobs and private search (the ones the homelab page uses), when the core runs live. Declared before
     * the shadow ports, so their {@code @ConditionalOnMissingBean} sees this bean.
     */
    @Bean
    @ConditionalOnProperty(name = "core.effects", havingValue = "live")
    @ConditionalOnMissingBean(Briefs.class)
    LivePorts livePorts(dev.homelab.inbox.core.Briefs briefs, Jobs jobs, dev.homelab.inbox.core.JobRuns runs,
                        dev.homelab.inbox.core.JobEngine engine, dev.homelab.inbox.jobs.JobsWriter writer, Settings conf,
                        tools.jackson.databind.json.JsonMapper json) {
        return new LivePorts(briefs, jobs, runs, engine, writer, LivePorts.http(conf.searchUrl()),
                LivePorts.httpFind(conf.searchUrl()), json);
    }

    @Bean
    @ConditionalOnMissingBean(Briefs.class)
    ShadowPorts shadowPorts() {
        return new ShadowPorts();
    }

    @Bean
    @ConditionalOnMissingBean(Logs.class)
    Logs doorLogs(Settings conf, JsonMapper json) {
        return FileViews.logs(conf, json);
    }

    @Bean
    @ConditionalOnMissingBean(Health.class)
    Health doorHealth(Settings conf, JsonMapper json) {
        return FileViews.health(conf, json);
    }

    @Bean(initMethod = "init")
    @ConditionalOnMissingBean(OwnerCheck.class)
    TailscaleOwner tailscaleOwner(JsonMapper json, Clock clock) {
        // init reads `tailscale status` once at start; without it there is no owner and the gate refuses everyone
        return new TailscaleOwner(TailscaleOwner.cli(), json, clock);
    }

    @Bean
    @ConditionalOnMissingBean(Peers.class)
    ProcPeers procPeers(DoorSettings door) {
        return ProcPeers.system(door.kittAccount());
    }

    @Bean
    ChatActions chatActions(TaskStore tasks, TaskActions taskActions, ConversationStore conversation, Clients clients,
                            ConversationNotes notes, Notifier notifier, Briefs briefs, JobsPort jobs, Jobs repos,
                            ConversationDb db, Clock clock, DoorSettings door, HomeIntent homeIntent) {
        return new ChatActions(tasks, taskActions, conversation, clients, notes, notifier, briefs, jobs,
                repos::repoNames, (ConnectionSource) db::open, clock, door, homeIntent);
    }

    /** Task and PR links to conversations, and the merge confirmations (H-041). */
    @Bean
    WorkGate workGate(ChatActions chat, ConversationDb db, ConversationNotes notes,
                      dev.homelab.inbox.core.Effects.GitHubWrites writes,
                      org.springframework.beans.factory.ObjectProvider<dev.homelab.inbox.conversation.ConversationSessions> sessions,
                      Settings conf, Clock clock) {
        WorkGate gate = new WorkGate((ConnectionSource) db::open, notes, writes, () -> sessions.getObject().currentId(),
                () -> java.util.stream.Stream.of(WorkGate.OWNER + "/homelab", conf.dataRepo()).filter(s -> !s.isBlank())
                        .collect(java.util.stream.Collectors.toSet()), clock);
        chat.attachGate(gate);
        return gate;
    }

    @Bean
    KittDoor kittDoor(ChatActions chat, ConversationStore conversation, Clients clients, ConversationNotes notes,
                      TaskStore tasks, Briefs briefs, JobsPort jobs, Search search, Health health, Logs logs,
                      OwnerCheck owner, Peers peers, ExecutorService coreExecutor, Clock clock, DoorSettings door,
                      JsonMapper json, dev.homelab.inbox.home.HomeService home) {
        return new KittDoor(chat, conversation, clients, notes, tasks, briefs, jobs, search, health, logs, owner, peers,
                coreExecutor, clock, door, json, home);
    }

    @Bean(destroyMethod = "close")
    KittStreams kittStreams(dev.homelab.inbox.push.ChangeBus bus, KittDoor kitt, ConversationStore conversation,
                            dev.homelab.inbox.home.HomeFeed home, JsonMapper json,
                            @Value("${push.keep-alive-seconds:10}") int heartbeatSeconds) {
        return new KittStreams(bus, kitt, conversation, home, json, heartbeatSeconds);
    }

    @Bean
    ChatDoor chatDoor(ChatActions chat, ConversationStore conversation, Clients clients, DoorSettings door,
                      JsonMapper json) {
        return new ChatDoor(chat, conversation, clients, door, json);
    }

    @Bean(destroyMethod = "close")
    ChatStreams chatStreams(dev.homelab.inbox.push.ChangeBus bus, ConversationStore conversation, JsonMapper json,
                            @Value("${push.keep-alive-seconds:10}") int keepAliveSeconds) {
        return new ChatStreams(bus, new ChatStreams.Source() {
            @Override
            public java.util.List<java.util.Map<String, Object>> read(long after, long limit) {
                return conversation.read(after, limit);
            }

            @Override
            public long lastId() {
                return conversation.lastId();
            }

            @Override
            public java.util.Map<String, Object> state() {
                return conversation.state();
            }

            @Override
            public String switchedOff(String client) {
                return conversation.switchedOff(client, null);
            }
        }, json, keepAliveSeconds);
    }

    /** The gate object: it listens only when {@link KittGateStarter} calls {@code listen}, i.e. with kitt.gate.enabled. */
    @Bean
    KittGate kittGate(OwnerCheck owner, DoorSettings door, @Value("${kitt.gate.enabled:false}") boolean enabled) {
        return new KittGate(owner, door.kittUpstream(), enabled,
                door.gateTlsDir().isBlank() ? null : java.nio.file.Path.of(door.gateTlsDir()),
                door.gateSecretFile().isBlank() ? null : java.nio.file.Path.of(door.gateSecretFile()));
    }

    @Bean
    KittGateStarter kittGateStarter(KittGate gate, DoorSettings door,
                                    @Value("${kitt.gate.enabled:false}") boolean enabled) {
        return new KittGateStarter(gate, door.gateHost(), door.gatePort(), enabled, 30_000);
    }
}
