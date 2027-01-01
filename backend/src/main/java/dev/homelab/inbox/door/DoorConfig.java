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
 * Wires the chat actions, the kitt door, the chat door and the gate (H-026 K7). The routes are {@link ChatDoorController}
 * and {@link KittDoorFilter}, the gate's listener is {@link KittGateStarter}'s. The ports to briefs, jobs and search are
 * {@link LivePorts} when the core runs live (the box) and {@link ShadowPorts} otherwise.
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
    LivePorts livePorts(dev.homelab.inbox.core.Briefs briefs, dev.homelab.inbox.core.Effects.ProductRepo product, Jobs jobs, dev.homelab.inbox.core.JobRuns runs,
                        dev.homelab.inbox.core.JobEngine engine, dev.homelab.inbox.jobs.JobsWriter writer, Settings conf,
                        tools.jackson.databind.json.JsonMapper json) {
        return new LivePorts(briefs, new DraftDates(product), new LivePorts.JobParts(jobs, runs, engine, writer),
                LivePorts.http(conf.searchUrl()), LivePorts.httpFind(conf.searchUrl()), json);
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
        return new ChatActions(new ChatTalk(conversation, clients, notes, notifier),
                new ChatBox(tasks, taskActions, briefs, jobs, repos::repoNames), db::open, clock, door, homeIntent);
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
    DoorTalk doorTalk(ChatActions chat, ConversationStore conversation, ConversationNotes notes, ExecutorService coreExecutor) {
        return new DoorTalk(chat, conversation, notes, coreExecutor);
    }

    @Bean
    DoorBox doorBox(TaskStore tasks, Briefs briefs, JobsPort jobs, JobCards cards, Search search, Health health, Logs logs) {
        return new DoorBox(tasks, briefs, jobs, cards, search, health, logs);
    }

    @Bean
    JobCards jobCards(TaskStore tasks, JobsPort jobs, Clock clock, DoorSettings door) {
        return new JobCards(tasks, jobs, clock, door.tz());
    }

    @Bean
    KittDoor kittDoor(OwnerCheck owner, Peers peers, ConversationStore conversation, Clients clients, DoorTalk talk,
                      DoorBox box, dev.homelab.inbox.home.HomeService home, JsonMapper json) {
        return new KittDoor(new KittIdentity(owner, peers), new KittAccess(conversation, clients), talk, box, home, json);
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
        DoorSettings.Gate gate = door.gate();
        return new KittGate(owner, gate.upstream(), enabled,
                gate.tlsDir().isBlank() ? null : java.nio.file.Path.of(gate.tlsDir()),
                gate.secretFile().isBlank() ? null : java.nio.file.Path.of(gate.secretFile()));
    }

    @Bean
    KittGateStarter kittGateStarter(KittGate gate, DoorSettings door,
                                    @Value("${kitt.gate.enabled:false}") boolean enabled) {
        return new KittGateStarter(gate, door.gate().host(), door.gate().port(), enabled, 30_000);
    }
}
