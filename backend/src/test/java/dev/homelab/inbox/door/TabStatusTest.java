package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.announce.AnnounceSettings;
import dev.homelab.inbox.announce.AnnounceStore;
import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.announce.SpeakSettings;
import dev.homelab.inbox.door.KittStreams.Prepared;
import dev.homelab.inbox.door.Ports.Brief;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.events.EventKind;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.push.ChangeBus.Kind;
import dev.homelab.inbox.voice.VoiceSettings;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Kitt's switch, permissions and approval bell on the announcement stream (R14): on connect, and when they change. */
class TabStatusTest {

    DoorFixture f;
    ChangeBus bus;
    BoxEvents events;
    KittStreams streams;

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(KittDoorTest.clients(KittDoorTest.ALL));
        bus = new ChangeBus();
        f.store.changes(bus);
        events = new BoxEvents(f.db, f.clock, bus);
        AnnounceStore store = new AnnounceStore(f.db);
        SpeakSettings speak = new SpeakSettings(new AnnounceSettings(f.store, store, f.clock, ZoneId.of("UTC")),
                new VoiceSettings(f.store));
        Announcer announcer = new Announcer(events, store, speak, f.store, f.clock, "https://kitt.example", 120);
        streams = new KittStreams(bus, f.kitt, f.store, new KittStreamsTest.FakeFeed(), DoorFixture.JSON, 0);
        streams.attachAnnouncer(announcer);
    }

    @AfterEach
    void tearDown() {
        streams.close();
    }

    private KittStreamsTest.Capture openTab() {
        KittStreamsTest.Capture c = new KittStreamsTest.Capture();
        Prepared p = streams.prepare("/api/announcements/stream", Map.of(), c);
        assertThat(p.refusal()).isNull();
        p.start().run();
        streams.drain();
        return c;
    }

    /** The data of the events of this name, in order; each was sent without an event id. */
    private List<JsonNode> sent(KittStreamsTest.Capture c, String name) {
        streams.drain();
        return c.events().stream().filter(e -> e.startsWith("event: " + name + "\ndata: "))
                .map(e -> DoorFixture.JSON.readTree(e.substring(e.indexOf("data: ") + 6))).toList();
    }

    /** Checked against the contract file, as kitt's types are generated from it. */
    private static JsonNode asWritten(JsonNode status) {
        return Contract.sent("KittTabStatus", status);
    }

    @Test
    void theSnapshotHoldsBothAndStillTheAnnouncements() {
        JsonNode snapshot = sent(openTab(), "snapshot").getFirst();
        assertThat(snapshot.has("announcements")).isTrue();
        assertThat(snapshot.has("settings")).isTrue();
        asWritten(DoorFixture.JSON.valueToTree(Map.of("client", snapshot.get("client"), "approvals", snapshot.get("approvals"))));
        assertThat(snapshot.get("client").get("enabled").asBoolean()).isTrue();
        assertThat(snapshot.get("approvals").get(0).get("id").asString()).isEqualTo(DoorFixture.BID);
    }

    @Test
    void aBriefThatIsApprovedLeavesTheBellOfEveryTab() {
        List<KittStreamsTest.Capture> tabs = List.of(openTab(), openTab());
        f.briefs.briefs.put(DoorFixture.BID, new Brief(DoorFixture.BID, "Chat", "approved"));
        bus.publish(Kind.BRIEF, DoorFixture.BID);
        for (KittStreamsTest.Capture tab : tabs) {
            assertThat(sent(tab, "update")).hasSize(1);
            assertThat(asWritten(sent(tab, "update").getFirst()).get("approvals")).isEmpty();
        }
    }

    @Test
    void aNewDraftShowsWhenTheBoxSeesIt() {
        KittStreamsTest.Capture tab = openTab();
        f.briefs.briefs.put("H-099", new Brief("H-099", "New", "draft"));
        events.emit(events.event("brief:H-099:waiting", EventKind.BRIEF_WAITING, false, Map.of("brief", "H-099", "title", "New")));
        assertThat(sent(tab, "update").getFirst().get("approvals")).hasSize(2);
    }

    @Test
    void aChangeThatShowsNothingNewSendsNothing() {
        KittStreamsTest.Capture tab = openTab();
        openTab(); // one more open stream: a count in client, not news
        bus.publish(Kind.TASK, 1);
        bus.publish(Kind.LOG, "t1");
        assertThat(sent(tab, "update")).isEmpty();
    }

    @Test
    void switchedOffTheTabIsToldAndItsStreamEnds() {
        KittStreamsTest.Capture tab = openTab();
        f.store.setSwitch("kitt", false);
        JsonNode client = asWritten(sent(tab, "update").getFirst()).get("client");
        assertThat(client.get("enabled").asBoolean()).isFalse();
        assertThat(client.get("permissions").get("chat").asBoolean()).isFalse();
        assertThat(tab.ended).isTrue();
        assertThat(streams.open()).isZero();
        assertThat(streams.prepare("/api/announcements/stream", Map.of(), new KittStreamsTest.Capture()).refusal().status()).isEqualTo(403);

        f.store.setSwitch("kitt", true);
        assertThat(sent(openTab(), "snapshot").getFirst().get("client").get("enabled").asBoolean()).isTrue();
    }

    @Test
    void aBellThatCannotBeReadIsLeftOutAndTheStreamStaysOpen() {
        f.briefs.briefs.put("broken", null);
        KittStreamsTest.Capture tab = openTab();
        JsonNode snapshot = sent(tab, "snapshot").getFirst();
        assertThat(snapshot.has("approvals")).isFalse();
        assertThat(snapshot.has("client")).isTrue();
        assertThat(tab.ended).isFalse();
    }
}
