package dev.homelab.inbox.stock;

import dev.homelab.inbox.conversation.ConversationDb;
import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.door.ChatActions;
import dev.homelab.inbox.door.KittDoor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the stock list (H-039) into the conversation and kitt's door; the list lives in the kv table. */
@Configuration
class StockConfig {

    @Bean
    Stock stock(ConversationDb db) {
        return Stock.inKv((ConnectionSource) db::open);
    }

    @Bean
    StockChat stockChat(Stock stock, ChatActions chat, KittDoor kitt) {
        StockChat stockChat = new StockChat(stock);
        chat.attachStock(stockChat);
        kitt.attachStock(stock);
        return stockChat;
    }
}
