package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.announce.AnnounceSettings;
import dev.homelab.inbox.announce.AnnounceStore;
import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.announce.SpeakSettings;
import dev.homelab.inbox.door.KittStreams.Prepared;
import dev.homelab.inbox.events.BoxEvent;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.events.EventKind;
import dev.homelab.inbox.events.FakeEventFeed;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.voice.VoiceSettings;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/** The announcer (H-035) on the throwaway database, driven by the fake event feed, with a kitt tab when a test opens one. */
abstract class AnnouncerSetup {

    DoorFixture f;
    ChangeBus bus;
    BoxEvents events;
    FakeEventFeed feed;
    AnnounceStore store;
    AnnounceSettings settings;
    VoiceSettings voice;
    Announcer announcer;
    KittStreams streams;
    final List<Prepared> tabs = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset(KittDoorTest.clients(KittDoorTest.ALL));
        bus = new ChangeBus();
        f.store.changes(bus);
        events = new BoxEvents(f.db, f.clock, bus);
        feed = new FakeEventFeed(events);
        store = new AnnounceStore(f.db);
        settings = new AnnounceSettings(f.store, store, f.clock, ZoneId.of("UTC"));
        voice = new VoiceSettings(f.store);
        announcer = new Announcer(events, store, new SpeakSettings(settings, voice), f.store, f.clock,
                "https://kitt.example", 120);
        bus.listen(announcer::onChange);
        streams = new KittStreams(bus, f.kitt, f.store, new KittStreamsTest.FakeFeed(), DoorFixture.JSON, 0);
        streams.attachAnnouncer(announcer);
        f.kitt.attachAnnouncer(announcer);
    }

    @AfterEach
    void tearDown() {
        streams.close();
    }

    // --- helpers ------------------------------------------------------------------------------------------------------

    KittStreamsTest.Capture openTab() {
        KittStreamsTest.Capture c = new KittStreamsTest.Capture();
        Prepared p = streams.prepare("/api/announcements/stream", Map.of(), c);
        assertThat(p.refusal()).isNull();
        p.start().run();
        tabs.add(p);
        streams.drain();
        return c;
    }

    void closeTabs() {
        tabs.forEach(p -> p.handle().close());
        tabs.clear();
    }

    List<String> updates(KittStreamsTest.Capture c) {
        streams.drain();
        return c.events().stream().filter(e -> e.startsWith("event: update")).toList();
    }

    /** A real (not test) event, as the box's sources emit them. */
    BoxEvent real(String id, EventKind kind, Map<String, Object> payload) {
        BoxEvent e = events.event(id, kind, false, payload);
        assertThat(events.emit(e)).isTrue();
        return e;
    }

    /** Lets the window of the group pass and delivers it. */
    void settle() {
        f.clock.advance(Duration.ofSeconds(121));
        announcer.tick();
    }

    List<Map<String, Object>> announcements() {
        return store.recent(100);
    }

    /** The announcement that carries this event. */
    Map<String, Object> of(String eventId) {
        return announcements().stream().filter(a -> ((List<?>) a.get("events")).contains(eventId)).findFirst().orElseThrow();
    }

    List<Map<String, Object>> conversationOf(String refStart) {
        return f.store.read(0, 1000).stream().filter(e -> String.valueOf(e.get("ref")).startsWith(refStart)).toList();
    }
}
