package dev.homelab.inbox.meal;

import dev.homelab.inbox.conversation.ConversationDb;
import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.door.ChatActions;
import dev.homelab.inbox.door.KittDoor;
import dev.homelab.inbox.stock.Stock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the dish marks and the plan generator (H-039) into the conversation, kitt's door and the box's model access. */
@Configuration
class MealConfig {

    private static final int TRIES = 4;

    @Bean
    DishMarks dishMarks(ConversationDb db) {
        return DishMarks.inKv((ConnectionSource) db::open);
    }

    @Bean
    PlanHistory planHistory(ConversationDb db) {
        return new PlanHistory(new KvPersist((ConnectionSource) db::open, PlanHistory.KEY));
    }

    @Bean
    MealMarksChat mealMarksChat(DishMarks marks, ChatActions chat, KittDoor kitt) {
        MealMarksChat c = new MealMarksChat(marks);
        chat.attachMeals(c);
        kitt.attachMeals(marks);
        return c;
    }

    @Bean
    MealPlanner mealPlanner(Stock stock, DishMarks marks, PlanHistory history, RouteClaude claude) {
        return new MealPlanner(stock, marks, history, MealModel.via(claude), TRIES);
    }
}
