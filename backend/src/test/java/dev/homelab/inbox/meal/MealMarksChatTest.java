package dev.homelab.inbox.meal;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.meal.DishMarks.Mark;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Dish marks from a message (H-039). */
class MealMarksChatTest {

    final AtomicReference<String> saved = new AtomicReference<>();
    final DishMarks marks = new DishMarks(MealPlannerTest.mem(saved));
    final MealMarksChat chat = new MealMarksChat(marks);

    @Test
    void makeShakshukaAFavourite() {
        assertThat(chat.handle("make shakshuka a favourite")).hasValueSatisfying(r -> assertThat(r).contains("shakshuka is a favourite"));
        assertThat(marks.markOf("Shakshuka")).contains(Mark.FAVOURITE);
    }

    @Test
    void neverPlanLiverAgain() {
        assertThat(chat.handle("Never plan liver again.")).hasValueSatisfying(r -> assertThat(r).contains("liver will never be planned"));
        assertThat(marks.markOf("liver")).contains(Mark.NEVER);
    }

    @Test
    void otherWordings() {
        chat.handle("mark the lentil curry as favourite");
        chat.handle("please don't plan tripe ever again");
        chat.handle("make sprouts never");
        chat.handle("pasta bake is my favorite");
        assertThat(marks.favourites()).extracting(DishMarks.Marked::name).containsExactly("lentil curry", "pasta bake");
        assertThat(marks.nevers()).extracting(DishMarks.Marked::name).containsExactly("tripe", "sprouts");
    }

    @Test
    void dutchAndUnmark() {
        assertThat(chat.handle("maak shakshuka een favoriet")).hasValueSatisfying(r -> assertThat(r).startsWith("Genoteerd"));
        assertThat(chat.handle("plan lever nooit meer")).isPresent();
        assertThat(marks.markOf("lever")).contains(Mark.NEVER);
        assertThat(chat.handle("unmark lever")).hasValue("Noted: lever has no mark now.");
        assertThat(marks.markOf("lever")).isEmpty();
    }

    @Test
    void otherMessagesAndQuestionsAreNotMarks() {
        for (String m : new String[] {"what is for dinner", "is shakshuka a favourite?", "I have eggs and rice", "never mind", "plan the week",
                "never plan"}) {
            assertThat(chat.handle(m)).as(m).isEqualTo(Optional.empty());
        }
        assertThat(marks.all()).isEmpty();
    }

    @Test
    void aLaterMarkReplacesTheEarlierOne() {
        chat.handle("make shakshuka a favourite");
        chat.handle("never plan shakshuka");
        assertThat(marks.all()).hasSize(1);
        assertThat(marks.markOf("shakshuka")).contains(Mark.NEVER);
    }
}
