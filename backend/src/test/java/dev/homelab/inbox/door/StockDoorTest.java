package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.stock.Stock;
import dev.homelab.inbox.stock.StockChat;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The stock list through the doors (H-039): kitt's questions and Discord's messages change it; kitt's page reads it. */
class StockDoorTest {

    DoorFixture f;
    Stock stock;

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset("{\"clients\": {\"discord\": {\"permissions\": [\"read\",\"write\",\"ask\"]},"
                + "\"kitt\": {\"permissions\": [\"read\",\"write\",\"ask\"]}}}");
        f.db.open().createStatement().execute("DELETE FROM kv WHERE key = 'stock:items'");
        stock = Stock.inKv(f.db);
        f.chat.attachStock(new StockChat(stock));
        f.kitt.attachStock(stock);
    }

    @Test
    void aTypedKittMessageAddsAndTheEndpointShowsTheList() {
        f.kitt.answerQuestion("I have eggs, rice and two leeks");
        Map<String, Object> last = f.store.read(0, 20).get(0);
        assertThat(last.get("text").toString()).endsWith("At home now: eggs, rice, 2 leeks.");
        assertThat(f.search.asked).isEmpty();
        Result r = f.kitt.route("GET", "/api/stock", Map.of(), DoorFixture.JSON.createObjectNode());
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().get("count")).isEqualTo(3);
        assertThat(r.body().get("items").toString()).contains("name=leeks, amount=2.0, unit=null, text=2 leeks");
    }

    @Test
    void aDiscordMessageRemovesAndTheReplyConfirms() {
        f.chat.message("discord", "I have eggs and rice");
        Result r = f.chat.message("discord", "the rice is gone");
        assertThat(r.body().get("handled")).isEqualTo(true);
        assertThat(r.body().get("reply").toString()).isEqualTo("Removed: rice. At home now: eggs.");
    }
}
