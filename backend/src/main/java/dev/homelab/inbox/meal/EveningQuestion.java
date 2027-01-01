package dev.homelab.inbox.meal;

import java.util.function.BiConsumer;

/** How the evening question reaches Chris: {@code card} writes it in the conversation (text, ref), {@code speak} says it (English, Dutch). */
public record EveningQuestion(BiConsumer<String, String> card, BiConsumer<String, String> speak) {}
