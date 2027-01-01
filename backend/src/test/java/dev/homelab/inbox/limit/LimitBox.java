package dev.homelab.inbox.limit;

import dev.homelab.inbox.door.Ports.Peers;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.stock.Stock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The box's memory of the usage limit with its endpoint, for tests: no database, no network, timers run by hand. */
public class LimitBox {

    public static final JsonMapper JSON = JsonMapper.builder().build();

    /** The one stored value. */
    public static final class Store implements Stock.Persist {
        public String value;
        public boolean broken;

        @Override
        public Optional<String> load() {
            if (broken) {
                throw new IllegalStateException("no database");
            }
            return Optional.ofNullable(value);
        }

        @Override
        public void save(String v) {
            if (broken) {
                throw new IllegalStateException("no database");
            }
            value = v;
        }
    }

    /** A clock that stands still until a test moves it. */
    public static final class At extends Clock {
        public Instant now;

        public At(String iso) {
            now = Instant.parse(iso);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    record Due(Duration delay, Runnable task) {}

    public final Store store = new Store();
    final List<String> published = new ArrayList<>();
    final List<Due> timers = new ArrayList<>();
    final Clock clock;
    int probes;
    Runnable probe = () -> { };
    public final LimitMemory memory;

    public LimitBox(Clock clock) {
        this.clock = clock;
        this.memory = restarted();
    }

    /** A new memory on the same stored value, as after a restart of the backend. */
    LimitMemory restarted() {
        ChangeBus bus = new ChangeBus();
        bus.listen(c -> published.add(c.kind() + " " + c.key()));
        return new LimitMemory(store, clock, JSON, bus, (delay, task) -> timers.add(new Due(delay, task)), () -> {
            probes++;
            probe.run();
        });
    }

    public int probes() {
        return probes;
    }

    /** What {@code GET /api/local/limit} answers to one of the box's own services. */
    public JsonNode endpoint() throws Exception {
        MockHttpServletResponse out = call(new MockHttpServletRequest("GET", LocalLimitFilter.PATH), 7);
        return JSON.readTree(out.getContentAsString());
    }

    /** One call by the account with user id {@code uid}; 7 is the known service. */
    MockHttpServletResponse call(MockHttpServletRequest in, long uid) throws Exception {
        Peers peers = new Peers() {
            @Override
            public OptionalLong accountUid() {
                return OptionalLong.of(7);
            }

            @Override
            public OptionalLong peerUid(String ip, int port, int serverPort) {
                return OptionalLong.of(uid);
            }
        };
        MockHttpServletResponse out = new MockHttpServletResponse();
        new LocalLimitFilter(new LocalAccounts(Map.of("claude", peers)), memory, memory, JSON)
                .doFilter(in, out, new MockFilterChain());
        return out;
    }
}
