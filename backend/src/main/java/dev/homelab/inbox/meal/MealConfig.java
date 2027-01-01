package dev.homelab.inbox.meal;

import dev.homelab.inbox.announce.Announcer;
import dev.homelab.inbox.conversation.ConversationDb;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.door.ChatActions;
import dev.homelab.inbox.door.KittDoor;
import dev.homelab.inbox.read.Settings;
import dev.homelab.inbox.stock.KvPersist;
import dev.homelab.inbox.stock.Stock;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the dish marks and the plan generator (H-039) into the conversation, kitt's door and the box's model access. */
@Configuration
class MealConfig {

    private static final int TRIES = 4;
    private static final Logger log = LoggerFactory.getLogger(MealConfig.class);
    private ScheduledExecutorService timer;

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

    /** Where the weekly flow posts: cards into the conversation (Discord relays them), speech through the announcer. */
    @Bean
    PlanFlow planFlow(MealPlanner planner, PlanHistory history, Stock stock, ConversationDb db, ConversationStore conversation,
                      Announcer announcer, KittDoor kitt, ChatActions chat, Settings conf, Clock clock) {
        PlanFlow.Out out = new PlanFlow.Out() {
            @Override
            public void card(String text, String ref) {
                conversation.append("box", "meal", "notification", text, null, ref);
            }

            @Override
            public void speak(String en, String nl) {
                announcer.speakPlanReady(en, nl);
            }
        };
        PlanFlow flow = new PlanFlow(planner, history, stock, new KvPersist((ConnectionSource) db::open, PlanFlow.KEY), out);
        PlanChat planChat = new PlanChat(flow);
        chat.attachPlan(planChat);
        kitt.attachPlan(flow);
        evening = new EveningJob(flow, stock, history, new KvPersist((ConnectionSource) db::open, EveningJob.KEY),
                new EveningTime(() -> conf.conf("MEAL_EVENING_TIME", EveningJob.DEFAULT_TIME), conf.tz(), clock),
                new EveningQuestion((text, ref) -> conversation.append("box", "meal", "notification", text, null, ref),
                        announcer::speakPlanReady));
        flow.attachEvening(evening);
        planChat.withEvening(evening);
        return flow;
    }

    private EveningJob evening;

    /** The weekly job (H-039): checked every {@code announce.tick-seconds}, like the morning briefing. */
    @Bean
    PlanJob planJob(PlanFlow flow, ConversationDb db, ConversationStore conversation, Settings conf, Clock clock,
                    ChatActions chat, @Value("${announce.tick-seconds:5}") long tickSeconds) {
        PlanJob job = new PlanJob(flow, () -> conf.conf("MEAL_PLAN_DAY", PlanJob.DEFAULT_DAY),
                () -> conf.conf("MEAL_PLAN_TIME", PlanJob.DEFAULT_TIME), conf.tz(), clock,
                new KvPersist((ConnectionSource) db::open, "meal:job"),
                (text, ref) -> conversation.append("box", "meal", "notification", text, null, ref));
        chat.attachPlanJob(job);
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "meal-plan");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(() -> {
            try {
                job.tick();
                if (evening != null) {
                    evening.tick();
                }
            } catch (RuntimeException e) {
                log.error("meal plan: tick failed: {}", e.toString());
            }
        }, tickSeconds, tickSeconds, TimeUnit.SECONDS);
        return job;
    }

    @PreDestroy
    void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }
}
