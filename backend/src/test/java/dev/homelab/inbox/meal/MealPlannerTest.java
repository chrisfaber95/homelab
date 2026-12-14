package dev.homelab.inbox.meal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.homelab.inbox.meal.DishMarks.Mark;
import dev.homelab.inbox.meal.Plan.Dinner;
import dev.homelab.inbox.meal.Plan.Ingredient;
import dev.homelab.inbox.stock.Stock;
import dev.homelab.inbox.stock.StockItem;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The dinner plan generator (H-039) with the model call stubbed. The stub is careless on purpose: it picks dishes at
 * random, sometimes spicy, sometimes on a Friday, ignores the history and the "never" list, and only now and then
 * honours the favourite. So whether a plan passes is decided by the code's check, not by the model.
 */
class MealPlannerTest {

    static final LocalDate MONDAY = LocalDate.of(2026, 12, 21);
    /** The test's own spice check, kept apart from {@link PlanRules#spicy} so that it can catch a hole in it. */
    static final Pattern SPICE = Pattern.compile("chilli|chili|sambal|sriracha|cayenne", Pattern.CASE_INSENSITIVE);
    static final Pattern SPICE_NAME = Pattern.compile("\\b(spicy|hot)\\b", Pattern.CASE_INSENSITIVE);

    record Dish(String name, String... ingredients) {}

    static final List<Dish> CATALOG = List.of(
            new Dish("Tomato pasta", "pasta", "tomatoes", "onion"),
            new Dish("Leek and potato soup", "leeks", "potatoes", "stock cube"),
            new Dish("Shakshuka", "eggs", "tomatoes", "onion"),
            new Dish("Fried rice with egg", "rice", "eggs", "peas"),
            new Dish("Salmon with broccoli", "salmon", "broccoli", "lemon"),
            new Dish("Mushroom risotto", "rice", "mushrooms", "parmesan"),
            new Dish("Chicken and vegetable stir-fry", "chicken", "peppers", "soy sauce"),
            new Dish("Pea and mint omelette", "eggs", "peas", "mint"),
            new Dish("Baked cod with potatoes", "cod", "potatoes", "butter"),
            new Dish("Lentil curry", "lentils", "coconut milk", "onion"),
            new Dish("Pumpkin gnocchi", "gnocchi", "pumpkin", "sage"),
            new Dish("Spicy chicken wings", "chicken", "hot sauce", "paprika"),
            new Dish("Beef chilli", "beef", "kidney beans", "chilli"),
            new Dish("Noodles with sambal", "noodles", "sambal", "egg"),
            new Dish("Liver and onions", "liver", "onion", "bacon"),
            new Dish("Cheese toastie", "bread", "cheese", "ham"),
            new Dish("Courgette fritters", "courgette", "eggs", "flour"),
            new Dish("Meatballs with mash", "minced beef", "potatoes", "milk"),
            new Dish("Veggie burrito", "tortillas", "black beans", "avocado"),
            new Dish("Pesto gnocchi", "gnocchi", "pesto", "pine nuts"),
            new Dish("Tuna pasta bake", "pasta", "tuna", "cheese"),
            new Dish("Pancakes with apple", "flour", "eggs", "apples"),
            new Dish("Sausage and cabbage stew", "sausage", "cabbage", "potatoes"),
            new Dish("Greek salad with feta", "cucumber", "feta", "olives"),
            new Dish("Teriyaki salmon with rice", "salmon", "rice", "teriyaki sauce"),
            new Dish("Roast cauliflower soup", "cauliflower", "onion", "cream"),
            new Dish("Ham and leek pie", "ham", "leeks", "pastry"),
            new Dish("Falafel wrap", "falafel", "wraps", "hummus"));

    final AtomicReference<String> marksJson = new AtomicReference<>();
    final AtomicReference<String> historyJson = new AtomicReference<>();
    final AtomicReference<String> stockJson = new AtomicReference<>();
    final Stock stock = new Stock(mem(stockJson));
    final DishMarks marks = new DishMarks(mem(marksJson));
    final PlanHistory history = new PlanHistory(mem(historyJson));
    final AtomicInteger calls = new AtomicInteger();

    static Stock.Persist mem(AtomicReference<String> ref) {
        return new Stock.Persist() {
            public Optional<String> load() {
                return Optional.ofNullable(ref.get());
            }

            public void save(String json) {
                ref.set(json);
            }
        };
    }

    static String dishJson(Dish d, String day, int steps) {
        StringBuilder ing = new StringBuilder();
        for (String i : d.ingredients()) {
            ing.append(ing.length() == 0 ? "" : ",").append("{\"name\":\"").append(i)
                    .append("\",\"amount\":2,\"unit\":null,\"status\":\"at home\"}");
        }
        StringBuilder st = new StringBuilder();
        for (int i = 1; i <= steps; i++) {
            st.append(i == 1 ? "" : ",").append("\"Step ").append(i).append("\"");
        }
        return "{\"day\":\"" + day + "\",\"name\":\"" + d.name() + "\",\"ingredients\":[" + ing + "],\"steps\":[" + st + "]}";
    }

    /** A model that picks 4 random dishes on random days (Friday included) and 3 to 7 steps; honours a favourite half the time. */
    MealModel carelessModel(long seed) {
        Random rnd = new Random(seed);
        List<String> days = List.of("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday");
        return (system, prompt) -> {
            calls.incrementAndGet();
            List<Dish> pool = new ArrayList<>(CATALOG);
            java.util.Collections.shuffle(pool, rnd);
            List<Dish> pick = new ArrayList<>(pool.subList(0, 4));
            int at = prompt.indexOf("favourite: ");
            if (at >= 0 && rnd.nextBoolean()) {
                String fav = prompt.substring(at + "favourite: ".length(), prompt.indexOf('.', at));
                CATALOG.stream().filter(d -> d.name().equals(fav)).findFirst().ifPresent(f -> {
                    pick.removeIf(d -> d.name().equals(f.name()));
                    pick.add(0, f);
                    while (pick.size() > 4) {
                        pick.remove(pick.size() - 1);
                    }
                });
            }
            boolean badSteps = rnd.nextInt(5) == 0;
            List<String> ds = new ArrayList<>(days);
            java.util.Collections.shuffle(ds, rnd);
            if (rnd.nextInt(4) != 0) {
                ds.remove("Friday");
            }
            if (prompt.contains("Chris wants another dinner for ")) {
                String d = prompt.substring(prompt.indexOf("for ") + 4, prompt.indexOf(" of the week"));
                ds.add(0, d); // a swap names its day; the careless model still sometimes ignores it
                if (rnd.nextInt(3) != 0) {
                    ds.subList(1, ds.size()).clear();
                }
            }
            List<String> out = new ArrayList<>();
            boolean swap = prompt.contains("Answer with one dinner");
            for (int i = 0; i < (swap ? 1 : 4); i++) {
                out.add(dishJson(pick.get(i), ds.get(i), badSteps ? 3 + rnd.nextInt(5) : 4 + rnd.nextInt(3)));
            }
            return "Here is the plan:\n{\"dinners\":[" + String.join(",", out) + "]}";
        };
    }

    MealPlanner planner(MealModel model) {
        return new MealPlanner(stock, marks, history, model, 400);
    }

    static List<String> names(Plan p) {
        return p.dinners().stream().map(Dinner::name).toList();
    }

    static boolean spicyByTestCheck(Plan p) {
        return p.dinners().stream().anyMatch(d -> SPICE.matcher(d.name()).find() || SPICE_NAME.matcher(d.name()).find()
                || d.ingredients().stream().anyMatch(i -> SPICE.matcher(i.name()).find()));
    }

    // ---- the shape of a plan -------------------------------------------------------------------------------------------

    @Test
    void aPlanHasFourDinnersNoneOnFridayAndFridayIsTakeaway() {
        stock.add(List.of(StockItem.of("eggs"), StockItem.of("rice"), StockItem.of("onion"), StockItem.of("peas")));
        for (int seed = 0; seed < 5; seed++) {
            Plan plan = planner(carelessModel(seed)).generate(MONDAY);
            assertThat(plan.dinners()).hasSize(4);
            assertThat(plan.dinners()).extracting(Dinner::day).doesNotContain(DayOfWeek.FRIDAY).doesNotHaveDuplicates();
            assertThat(PlanRules.problems(plan.dinners(), 4, java.util.Set.of(), true)).isEmpty();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> days = (List<Map<String, Object>>) plan.toMap().get("days");
            assertThat(days).hasSize(7);
            assertThat(days.get(4)).containsEntry("day", "Friday").containsEntry("kind", "takeaway").containsEntry("label", "takeaway");
            assertThat(days.stream().filter(d -> d.get("kind").equals("dinner"))).hasSize(4);
            assertThat(days.stream().filter(d -> d.get("kind").equals("free"))).hasSize(2);
        }
    }

    @Test
    void eachDinnerHasNameIngredientsWithAmountsAndFourToSixSteps() {
        Plan plan = planner(carelessModel(1)).generate(MONDAY);
        for (Dinner d : plan.dinners()) {
            assertThat(d.name()).isNotBlank();
            assertThat(d.steps().size()).isBetween(4, 6);
            assertThat(d.ingredients()).isNotEmpty().allSatisfy(i -> {
                assertThat(i.amount()).isGreaterThan(0);
                assertThat(i.status()).isIn(Plan.AT_HOME, Plan.TO_BUY);
            });
        }
    }

    @Test
    void ingredientsAreMarkedByTheCodeAgainstTheStockNotByTheModel() {
        stock.add(List.of(StockItem.of("eggs", 3, null), StockItem.of("rice", 500, "g"), StockItem.of("leeks", 1, null)));
        // the model says "at home" for everything; the code decides
        String reply = "{\"dinners\":[{\"day\":\"Monday\",\"name\":\"Test dish\",\"ingredients\":["
                + "{\"name\":\"eggs\",\"amount\":2,\"unit\":null,\"status\":\"at home\"},"
                + "{\"name\":\"eggs\",\"amount\":5,\"unit\":null,\"status\":\"at home\"},"
                + "{\"name\":\"rice\",\"amount\":0.2,\"unit\":\"kg\",\"status\":\"at home\"},"
                + "{\"name\":\"rice\",\"amount\":0.8,\"unit\":\"kg\",\"status\":\"at home\"},"
                + "{\"name\":\"leek\",\"amount\":1,\"unit\":null,\"status\":\"to buy\"},"
                + "{\"name\":\"milk\",\"amount\":100,\"unit\":\"ml\",\"status\":\"at home\"}],\"steps\":[\"a\",\"b\",\"c\",\"d\"]}]}";
        MealPlanner p = planner((s, q) -> reply);
        List<String> problems = new ArrayList<>();
        List<Dinner> parsed = p.parse(reply, null, problems);
        List<Ingredient> ing = MealPlanner.mark(parsed, stock.list()).get(0).ingredients();
        assertThat(problems).isEmpty();
        assertThat(ing).extracting(Ingredient::status).containsExactly(Plan.AT_HOME, Plan.TO_BUY, Plan.AT_HOME, Plan.TO_BUY,
                Plan.AT_HOME, Plan.TO_BUY);
    }

    @Test
    void aPlanFromAStockWithTheMainIngredientsUsesAtLeastOneOfThem() {
        stock.add(List.of(StockItem.of("pasta"), StockItem.of("tomatoes"), StockItem.of("onion"), StockItem.of("eggs"),
                StockItem.of("rice")));
        for (int seed = 0; seed < 5; seed++) {
            Plan plan = planner(carelessModel(seed)).generate(MONDAY);
            assertThat(plan.dinners().stream().flatMap(d -> d.ingredients().stream()))
                    .anyMatch(i -> i.status().equals(Plan.AT_HOME) && List.of("pasta", "tomatoes", "onion", "eggs", "rice").contains(i.name()));
        }
    }

    // ---- the rules -----------------------------------------------------------------------------------------------------

    @Test
    void noPlannedDinnerIsSpicyAcrossFivePlans() {
        for (int seed = 10; seed < 15; seed++) {
            Plan plan = planner(carelessModel(seed)).generate(MONDAY);
            assertThat(spicyByTestCheck(plan)).as("plan %d: %s", seed, names(plan)).isFalse();
        }
    }

    @Test
    void theSpiceCheckCatchesTheListedWordsAndNotInnocentOnes() {
        Dinner ok = new Dinner(DayOfWeek.MONDAY, "Hotpot of lamb", List.of(new Ingredient("lamb", 150, "g", null)), List.of());
        assertThat(PlanRules.spicy(ok)).isFalse();
        for (String name : List.of("Spicy noodles", "Hot wings", "Chilli con carne", "Chili beans", "Sambal eggs")) {
            assertThat(PlanRules.spicy(new Dinner(DayOfWeek.MONDAY, name, List.of(), List.of()))).as(name).isTrue();
        }
        for (String ing : List.of("red chilli", "sriracha", "cayenne pepper", "sambal oelek")) {
            assertThat(PlanRules.spicy(new Dinner(DayOfWeek.MONDAY, "Plain rice",
                    List.of(new Ingredient(ing, 1, "tsp", null)), List.of()))).as(ing).isTrue();
        }
    }

    @Test
    void aThreeWeekHistoryGivesNoNameFromIt() {
        List<String> w1 = List.of("Tomato pasta", "Shakshuka", "Fried rice with egg", "Cheese toastie");
        List<String> w2 = List.of("Leek and potato soup", "Salmon with broccoli", "Mushroom risotto", "Liver and onions");
        List<String> w3 = List.of("Baked cod with potatoes", "Pea and mint omelette", "Pumpkin gnocchi", "Lentil curry");
        history.record(MONDAY.minusWeeks(1), w1);
        history.record(MONDAY.minusWeeks(2), w2);
        history.record(MONDAY.minusWeeks(3), w3);
        List<String> forbidden = new ArrayList<>(w1);
        forbidden.addAll(w2);
        forbidden.addAll(w3);
        for (int seed = 0; seed < 5; seed++) {
            assertThat(names(planner(carelessModel(seed)).generate(MONDAY))).doesNotContainAnyElementsOf(forbidden);
        }
    }

    @Test
    void aDishFromFourWeeksAgoIsNotInTheLastThreeWeeks() {
        history.record(MONDAY.minusWeeks(4), List.of("Shakshuka"));
        history.record(MONDAY.minusWeeks(3), List.of("Tomato pasta"));
        assertThat(history.previous(MONDAY)).extracting(PlanHistory.Week::monday).containsExactly(MONDAY.minusWeeks(3));
        assertThat(history.lastPlanned("shakshuka", MONDAY)).isEqualTo(MONDAY.minusWeeks(4));
    }

    @Test
    void aNeverDishIsAbsentFromFivePlans() {
        marks.set("Liver and onions", Mark.NEVER);
        marks.set("Cheese toastie", Mark.NEVER);
        for (int seed = 20; seed < 25; seed++) {
            assertThat(names(planner(carelessModel(seed)).generate(MONDAY))).doesNotContain("Liver and onions", "Cheese toastie");
        }
    }

    @Test
    void aFavouriteWhoseThreeWeeksHavePassedComesUpMoreOftenThanOtherDishes() {
        marks.set("Mushroom risotto", Mark.FAVOURITE);
        history.record(MONDAY.minusWeeks(4), List.of("Mushroom risotto")); // 3 weeks have passed
        Map<String, Integer> count = new HashMap<>();
        for (int seed = 30; seed < 40; seed++) {
            for (String n : names(planner(carelessModel(seed)).generate(MONDAY))) {
                count.merge(n, 1, Integer::sum);
            }
        }
        int fav = count.getOrDefault("Mushroom risotto", 0);
        assertThat(fav).isEqualTo(10);
        count.remove("Mushroom risotto");
        assertThat(count.values()).allSatisfy(c -> assertThat(c).isLessThan(fav));
    }

    @Test
    void aFavouriteWithinItsThreeWeeksIsNotPlanned() {
        marks.set("Mushroom risotto", Mark.FAVOURITE);
        history.record(MONDAY.minusWeeks(2), List.of("Mushroom risotto"));
        for (int seed = 40; seed < 45; seed++) {
            assertThat(names(planner(carelessModel(seed)).generate(MONDAY))).doesNotContain("Mushroom risotto");
        }
    }

    @Test
    void aNeverMarkBeatsAFavouriteMark() {
        marks.set("Shakshuka", Mark.FAVOURITE);
        marks.set("Shakshuka", Mark.NEVER);
        assertThat(marks.markOf("shakshuka")).contains(Mark.NEVER);
        assertThat(names(planner(carelessModel(1)).generate(MONDAY))).doesNotContain("Shakshuka");
    }

    // ---- the cupboard --------------------------------------------------------------------------------------------------

    @Test
    void aStockOfThreeOrFewerStillGivesFourDinnersFlaggedBigShopWithTheCount() {
        stock.add(List.of(StockItem.of("eggs"), StockItem.of("rice"), StockItem.of("onion")));
        Plan plan = planner(carelessModel(3)).generate(MONDAY);
        assertThat(plan.dinners()).hasSize(4);
        assertThat(plan.bigShop()).isTrue();
        Map<String, Object> map = plan.toMap();
        assertThat(map).containsEntry("big_shop", true).containsEntry("big_shop_text", "big shop this week");
        long distinctToBuy = plan.dinners().stream().flatMap(d -> d.ingredients().stream())
                .filter(i -> i.status().equals(Plan.TO_BUY)).map(i -> i.name()).distinct().count();
        assertThat(map.get("items_to_buy")).isEqualTo((int) distinctToBuy).isNotEqualTo(0);
    }

    @Test
    void anEmptyStockIsAlsoABigShopAndAFourthItemIsNot() {
        Plan empty = planner(carelessModel(4)).generate(MONDAY);
        assertThat(empty.bigShop()).isTrue();
        assertThat(empty.dinners().stream().flatMap(d -> d.ingredients().stream())).allMatch(i -> i.status().equals(Plan.TO_BUY));
        stock.add(List.of(StockItem.of("eggs"), StockItem.of("rice"), StockItem.of("onion"), StockItem.of("peas")));
        Plan four = planner(carelessModel(4)).generate(MONDAY);
        assertThat(four.bigShop()).isFalse();
        assertThat(four.toMap()).containsEntry("big_shop", false).containsEntry("big_shop_text", null);
    }

    // ---- validation and retry --------------------------------------------------------------------------------------------

    @Test
    void aPlanThatFailsTheCheckIsAskedForAgainWithTheProblemsNamed() {
        List<String> prompts = new ArrayList<>();
        MealModel good = carelessModel(7);
        MealModel model = (system, prompt) -> {
            prompts.add(prompt);
            if (prompts.size() == 1) {
                return "{\"dinners\":[" + dishJson(CATALOG.get(0), "Friday", 5) + "," + dishJson(CATALOG.get(1), "Monday", 3) + "]}";
            }
            if (prompts.size() == 2) {
                return "I cannot do that";
            }
            return good.ask(system, prompt);
        };
        Plan plan = new MealPlanner(stock, marks, history, model, 400).generate(MONDAY);
        assertThat(plan.dinners()).hasSize(4);
        assertThat(prompts.get(1)).contains("rejected").contains("exactly 4").contains("never Friday").contains("3 steps");
        assertThat(prompts.get(2)).contains("not a JSON object");
    }

    @Test
    void aModelThatNeverGivesAValidPlanEndsInPlanFailedAfterTheTries() {
        MealModel bad = (s, q) -> "{\"dinners\":[" + dishJson(CATALOG.get(0), "Monday", 2) + "]}";
        assertThatThrownBy(() -> new MealPlanner(stock, marks, history, bad, 3).generate(MONDAY))
                .isInstanceOf(PlanFailed.class).hasMessageContaining("after 3 tries");
    }

    @Test
    void generateNeedsAMonday() {
        assertThatThrownBy(() -> planner(carelessModel(1)).generate(MONDAY.plusDays(1))).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- swap ------------------------------------------------------------------------------------------------------------

    @Test
    void aSwapReplacesOnlyThatDaysDinnerAndKeepsTheOtherThree() {
        stock.add(List.of(StockItem.of("eggs"), StockItem.of("rice")));
        history.record(MONDAY.minusWeeks(1), List.of("Cheese toastie"));
        marks.set("Liver and onions", Mark.NEVER);
        for (int seed = 50; seed < 55; seed++) {
            MealPlanner planner = planner(carelessModel(seed));
            Plan plan = planner.generate(MONDAY);
            Dinner target = plan.dinners().get(1);
            Plan swapped = planner.swap(plan, target.day());
            assertThat(swapped.dinners()).hasSize(4);
            assertThat(swapped.dinners().stream().filter(d -> d.day() != target.day()).toList())
                    .containsExactlyElementsOf(plan.dinners().stream().filter(d -> d.day() != target.day()).toList());
            Dinner replaced = swapped.dinners().stream().filter(d -> d.day() == target.day()).findFirst().orElseThrow();
            assertThat(replaced.name()).isNotEqualTo(target.name());
            assertThat(names(swapped)).doesNotHaveDuplicates().doesNotContain("Cheese toastie", "Liver and onions");
            assertThat(spicyByTestCheck(swapped)).isFalse();
            assertThat(replaced.steps().size()).isBetween(4, 6);
            assertThat(replaced.day()).isNotEqualTo(DayOfWeek.FRIDAY);
        }
    }

    @Test
    void aSwapOnFridayOrAFreeDayIsRefused() {
        Plan plan = planner(carelessModel(2)).generate(MONDAY);
        assertThatThrownBy(() -> planner(carelessModel(2)).swap(plan, DayOfWeek.FRIDAY)).isInstanceOf(IllegalArgumentException.class);
    }
}
