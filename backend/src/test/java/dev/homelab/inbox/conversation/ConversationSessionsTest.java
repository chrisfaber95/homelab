package dev.homelab.inbox.conversation;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.conversation.ConversationSessions.Ended;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The continued conversation (H-037): the idle rule with a fake clock, a fresh conversation on request, what stays readable, the end event. */
class ConversationSessionsTest {

    /** The store's part the sessions need, and the append protocol of {@link ConversationStore#append}: before, store, after. */
    static final class FakeStore implements ConversationSessions.Backing {
        final Map<String, String> kv = new HashMap<>();
        final List<Map<String, Object>> entries = new ArrayList<>();
        ConversationSessions sessions;

        @Override
        public String get(String key) {
            return kv.get(key);
        }

        @Override
        public void put(String key, String value) {
            kv.put(key, value);
        }

        @Override
        public long lastId() {
            return entries.size();
        }

        @Override
        public List<Map<String, Object>> read(long after, long limit) {
            return entries.stream().filter(e -> ((Number) e.get("id")).longValue() > after).limit(limit).toList();
        }

        void say(String author, String client, String kind, String text) {
            boolean said = ConversationSessions.SAID.contains(kind);
            if (said) {
                sessions.before("chris".equals(author));
            }
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", entries.size() + 1);
            e.put("author", author);
            e.put("client", client);
            e.put("kind", kind);
            e.put("text", text);
            entries.add(e);
            if (said) {
                sessions.after();
            }
        }
    }

    static final class FakeClock extends Clock {
        Instant now = Instant.parse("2026-12-09T10:00:00Z");

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void minutes(long m) {
            now = now.plus(Duration.ofMinutes(m));
        }
    }

    FakeStore store;
    FakeClock clock;
    ConversationSessions sessions;
    final List<Ended> ended = new ArrayList<>();

    @BeforeEach
    void setUp() {
        store = new FakeStore();
        clock = new FakeClock();
        sessions = new ConversationSessions(store, clock, () -> ConversationSessions.DEFAULT_IDLE_MINUTES);
        store.sessions = sessions;
        sessions.addListener(ended::add);
    }

    long currentId() {
        return ((Number) sessions.current().get("id")).longValue();
    }

    @Test
    void after44MinutesOfQuietTheConversationContinues() {
        store.say("chris", "kitt", "question", "what is on port 8105?");
        long first = currentId();
        clock.minutes(44);
        store.say("chris", "discord", "question", "and the other one?");
        assertThat(currentId()).isEqualTo(first);
        assertThat(ended).isEmpty();
        assertThat(sessions.talkSince(0)).extracting(e -> e.get("text")).containsExactly("what is on port 8105?", "and the other one?");
    }

    @Test
    void after45MinutesOfQuietTheNextMessageStartsFresh() {
        store.say("chris", "kitt", "question", "what is on port 8105?");
        store.say("box", "kitt", "answer", "The inbox.");
        long first = currentId();
        clock.minutes(45);
        store.say("chris", "kitt", "question", "and the other one?");
        assertThat(currentId()).isNotEqualTo(first);
        assertThat(sessions.talkSince(0)).extracting(e -> e.get("text")).containsExactly("and the other one?");
        assertThat(ended).hasSize(1);
        assertThat(ended.get(0).reason()).isEqualTo("idle");
    }

    @Test
    void theQuietPeriodCountsFromTheLastMessageEvenAnAnswer() {
        store.say("chris", "kitt", "question", "q");
        clock.minutes(40);
        store.say("box", "kitt", "answer", "a long lookup's answer");
        clock.minutes(40);
        long first = currentId();
        store.say("chris", "kitt", "question", "follow-up");
        assertThat(currentId()).isEqualTo(first);
    }

    @Test
    void anAnswerFromTheBoxNeverStartsAFreshConversation() {
        store.say("chris", "kitt", "question", "q");
        long first = currentId();
        clock.minutes(300);
        store.say("box", "kitt", "answer", "late answer");
        assertThat(currentId()).isEqualTo(first);
    }

    @Test
    void theIdleSettingIsReadOnEveryMessageAndCanBeEdited() {
        assertThat(sessions.idleMinutes()).isEqualTo(45);
        sessions.setIdleMinutes(10);
        store.say("chris", "kitt", "question", "q");
        long first = currentId();
        clock.minutes(10);
        store.say("chris", "kitt", "question", "again");
        assertThat(currentId()).isNotEqualTo(first);
        store.kv.put(ConversationSessions.IDLE_KEY, "junk");
        assertThat(sessions.idleMinutes()).isEqualTo(45);
    }

    @Test
    void aNewConversationHasNoEarlierContextAndTheOldOneStaysReadable() {
        store.say("chris", "kitt", "question", "my codeword is plum");
        store.say("box", "kitt", "answer", "Noted.");
        long first = currentId();
        sessions.startNew();
        store.say("chris", "discord", "question", "what was my codeword?");
        assertThat(sessions.talkSince(0)).extracting(e -> e.get("text")).containsExactly("what was my codeword?");
        assertThat(sessions.past()).hasSize(1);
        assertThat(sessions.past().get(0)).containsEntry("id", first).containsEntry("reason", "manual").containsEntry("messages", 2);
        Map<String, Object> old = sessions.conversation(first);
        assertThat(((List<?>) old.get("entries"))).hasSize(2);
        assertThat(sessions.conversation(currentId()).get("entries")).asList().hasSize(1);
        assertThat(sessions.conversation(999)).isNull();
    }

    @Test
    void theCurrentConversationShowsItsStartTime() {
        clock.minutes(5);
        store.say("chris", "kitt", "question", "q");
        assertThat(sessions.current()).containsEntry("started", "2026-12-09T10:05:00+00:00").containsEntry("current", true);
        clock.minutes(60);
        store.say("chris", "kitt", "question", "q2");
        assertThat(sessions.current()).containsEntry("started", "2026-12-09T11:05:00+00:00");
    }

    @Test
    void anEndedConversationIsAnnouncedWithItsFullMessagesOnceNotifierEntriesLeftOut() {
        store.say("chris", "kitt", "question", "one");
        store.say("system", "announcer", "notification", "a deploy finished");
        store.say("box", "kitt", "answer", "two");
        sessions.startNew();
        assertThat(ended).hasSize(1);
        Ended e = ended.get(0);
        assertThat(e.reason()).isEqualTo("manual");
        assertThat(e.messages()).extracting(m -> m.get("text")).containsExactly("one", "two");
        assertThat(e.started()).isNotBlank();
        assertThat(e.ended()).isNotBlank();
        sessions.startNew();  // an empty conversation ends nothing
        assertThat(ended).hasSize(1);
    }

    @Test
    void aListenerThatFailsDoesNotStopTheFreshConversation() {
        sessions.addListener(c -> {
            throw new IllegalStateException("boom");
        });
        store.say("chris", "kitt", "question", "one");
        long first = currentId();
        sessions.startNew();
        assertThat(currentId()).isNotEqualTo(first);
    }

    @Test
    void theLookupResumesOneSessionPerConversationAndTheFirstOfANewOneIsNew() {
        store.say("chris", "kitt", "question", "show the voice logs");
        var one = sessions.lookupSession();
        assertThat(one.resume()).isFalse();
        sessions.lookupDone(one.session(), store.lastId());
        store.say("chris", "kitt", "question", "and the deploy logs?");
        var two = sessions.lookupSession();
        assertThat(two.session()).isEqualTo(one.session());
        assertThat(two.resume()).isTrue();
        sessions.startNew();
        store.say("chris", "kitt", "question", "something else");
        var fresh = sessions.lookupSession();
        assertThat(fresh.session()).isNotEqualTo(one.session());
        assertThat(fresh.resume()).isFalse();
    }

    @Test
    void theStateSurvivesARestart() {
        store.say("chris", "kitt", "question", "one");
        long first = currentId();
        var again = new ConversationSessions(store, clock, () -> 45);
        assertThat(((Number) again.current().get("id")).longValue()).isEqualTo(first);
    }
}
