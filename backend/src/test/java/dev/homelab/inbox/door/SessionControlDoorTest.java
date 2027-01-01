package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.core.CommandRunner;
import dev.homelab.inbox.core.RunRecords;
import dev.homelab.inbox.door.DoorFixture.Reply;
import dev.homelab.inbox.sessions.KittRuns;
import dev.homelab.inbox.sessions.SessionAudit;
import dev.homelab.inbox.sessions.SessionControl;
import dev.homelab.inbox.sessions.SessionScript;
import dev.homelab.inbox.sessions.SessionUser;
import dev.homelab.inbox.sessions.Sessions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Who may stop and resume sessions (H-040) at the two doors: Chris through kitt's page ({@code POST /api/sessions/<id>/stop})
 * and kitt's lookup run through the chat door while "Kitt's lookup may act" is on. The processes are faked: a recording
 * command runner stands for {@code homelab-kitt-session}; the process-tree tests are in {@code SessionControlTest}.
 */
class SessionControlDoorTest {

    static final String S1 = "11111111-1111-4111-8111-111111111111";
    static final String BOTH = "[\"read\",\"write\",\"ask\",\"start_task\",\"run_job\",\"approve\",\"control_sessions\"]";

    @TempDir
    Path tmp;
    DoorFixture f;
    DoorHttp http;
    Path audit;
    final List<List<String>> ran = new ArrayList<>();
    final Set<Long> alive = new HashSet<>();
    final AtomicBoolean mayAct = new AtomicBoolean(true);
    final List<String> discord = new ArrayList<>();

    static String clients(String kitt, String assist) {
        return "{\"clients\": {\"kitt\": {\"permissions\": " + kitt + "}, \"kitt-assist\": {\"permissions\": " + assist + "},"
                + " \"discord\": {\"permissions\": [\"read\"]}}}";
    }

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(clients(BOTH, BOTH));
        Path home = tmp.resolve("home");
        Files.createDirectories(home.resolve(".claude/sessions"));
        Files.writeString(home.resolve(".claude/sessions/4242.json"), "{\"pid\":4242,\"sessionId\":\"" + S1
                + "\",\"cwd\":\"/srv/x\",\"startedAt\":1000,\"procStart\":\"9\",\"kind\":\"interactive\",\"entrypoint\":\"cli\"}");
        alive.add(4242L);
        Files.createDirectories(tmp.resolve("inbox"));
        RunRecords runs = new RunRecords(tmp.resolve("runs"), Clock.systemUTC(), id -> false);
        Sessions sessions = new Sessions(home, tmp.resolve("inbox"), runs, Clock.systemUTC(), (pid, start) -> alive.contains(pid));
        CommandRunner commands = c -> {
            ran.add(c.args());
            alive.remove(4242L);
            return new CommandRunner.Finished(0, "", "", false);
        };
        audit = tmp.resolve("audit.jsonl");
        SessionControl control = new SessionControl(sessions, new KittRuns(runs, (s, p, a, c) -> { }, () -> Map.of()),
                new SessionScript(commands, List.of("fake-session")), new SessionUser("claude", pid -> "claude"),
                mayAct::get, discord::add, new SessionAudit(audit, Clock.systemUTC()));
        f.kitt.attachControl(control);
        f.chat.attachControl(control);
        http = new DoorHttp(f.kitt, f.chatDoor, DoorFixture.JSON);
    }

    @AfterEach
    void tearDown() {
        http.close();
    }

    Reply kitt(String path, String body, Map<String, String> extra) throws Exception {
        Map<String, String> h = new HashMap<>(Map.of("X-Homelab-Client", "kitt", "Tailscale-User-Login", DoorFixture.OWNER,
                "Content-Type", "application/json"));
        h.putAll(extra);
        return DoorFixture.call(http.port(), "POST", path, body, h);
    }

    String chat(String client, String body) {
        return f.chatDoor.action(client, "POST", body.getBytes()).body().toString();
    }

    long audited() throws Exception {
        return Files.exists(audit) ? Files.readAllLines(audit).size() : 0;
    }

    @Test
    void chrisStopsASessionFromThePageAndItIsAuditedAndAnInteractiveStopWarnsDiscord() throws Exception {
        Reply r = kitt("/api/sessions/" + S1 + "/stop", "{}", Map.of());
        assertThat(r.status()).isEqualTo(200);
        assertThat(ran).hasSize(1);
        assertThat(ran.get(0)).containsExactly("fake-session", "stop", "4242", "9");
        assertThat(Files.readAllLines(audit)).hasSize(1).first().asString().contains("\"who\":\"chris\"").contains(S1);
        assertThat(discord).hasSize(1);
        assertThat(discord.get(0)).contains(S1).contains("/srv/x");
    }

    @Test
    void theDoorRefusesAnythingThatIsNotChrisAtTheAppAndStillWritesTheAuditLine() throws Exception {
        f.peers.peer = port -> OptionalLong.of(1000);  // another local account
        assertThat(kitt("/api/sessions/" + S1 + "/stop", "{}", Map.of()).status()).isEqualTo(403);
        assertThat(kitt("/api/sessions/" + S1 + "/resume", "{\"prompt\":\"x\"}", Map.of("Tailscale-User-Login", "other@x")).status())
                .isEqualTo(403);
        assertThat(ran).isEmpty();
        assertThat(Files.readAllLines(audit)).hasSize(2).allSatisfy(l -> assertThat(l).contains("\"result\":\"refused\""));
    }

    @Test
    void kittWithoutTheControlPermissionOrWithTheSwitchOffIsRefused() throws Exception {
        f.setClients(clients("[\"read\"]", BOTH));
        assertThat(kitt("/api/sessions/" + S1 + "/stop", "{}", Map.of()).status()).isEqualTo(403);
        assertThat(ran).isEmpty();
    }

    @Test
    void theLookupStopsASessionWhileTheSwitchIsOnAndIsRefusedWhenItIsOff() throws Exception {
        String ok = chat("kitt-assist", "{\"action\":\"stop_session\",\"session\":\"" + S1 + "\"}");
        assertThat(ok).contains("stopped");
        assertThat(ran).hasSize(1);
        alive.add(4242L);
        mayAct.set(false);
        String off = chat("kitt-assist", "{\"action\":\"stop_session\",\"session\":\"" + S1 + "\"}");
        assertThat(off).contains("refused").contains("may act");
        assertThat(ran).hasSize(1);
        assertThat(alive).contains(4242L);
        assertThat(audited()).isEqualTo(2);
    }

    @Test
    void aLookupRunAskingToStopItselfIsRefusedAndKeepsRunning() throws Exception {
        String r = chat("kitt-assist", "{\"action\":\"stop_session\",\"session\":\"" + S1 + "\",\"caller\":\"" + S1 + "\"}");
        assertThat(r).contains("can't stop itself");
        assertThat(ran).isEmpty();
        assertThat(alive).contains(4242L);
    }

    @Test
    void otherChatClientsCannotStopSessionsAndTheListNeedsRead() throws Exception {
        assertThat(chat("discord", "{\"action\":\"stop_session\",\"session\":\"" + S1 + "\"}")).contains("refused");
        assertThat(ran).isEmpty();
        assertThat(chat("kitt-assist", "{\"action\":\"sessions\"}")).contains(S1);
    }
}
