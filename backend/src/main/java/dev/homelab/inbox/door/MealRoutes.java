package dev.homelab.inbox.door;

import dev.homelab.inbox.meal.DishMarks;
import dev.homelab.inbox.meal.PlanFailed;
import dev.homelab.inbox.meal.PlanFlow;
import dev.homelab.inbox.stock.Stock;
import java.time.DayOfWeek;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/** The dinners in kitt (H-039): the stock, the dish marks, the week's plan with its card actions and the shopping list. */
class MealRoutes implements DoorArea {

    private final KittAccess access;
    private final ChatActions chat;
    private volatile Stock stock;
    private volatile DishMarks marks;
    private volatile PlanFlow plan;

    MealRoutes(KittAccess access, ChatActions chat) {
        this.access = access;
        this.chat = chat;
    }

    void attach(Stock s) {
        this.stock = s;
    }

    void attach(DishMarks m) {
        this.marks = m;
    }

    void attach(PlanFlow p) {
        this.plan = p;
    }

    @Override
    public List<Route<Call.Handler>> routes() {
        return List.of(
                Route.get("/api/stock", c -> stock == null ? null : access.with("read", stock::snapshot)),
                Route.get("/api/meals/marks", c -> marks == null ? null : access.with("read", marks::snapshot)),
                Route.post("/api/meals/marks", c -> marks == null ? null : mark(c.text("name"), c.text("mark"))),
                Route.get("/api/meals/plan", c -> plan == null ? null : access.with("read", plan::snapshot)),
                // ChatActions.planNow checks run_job itself and logs a refusal
                Route.post("/api/meals/plan/now", c -> plan == null ? null : chat.planNow(KittAccess.CLIENT)),
                Route.post("/api/meals/plan/approve", c -> change(c, this::approve)),
                Route.post("/api/meals/plan/swap", c -> change(c, this::swap)),
                Route.post("/api/meals/shopping/tick", c -> change(c, this::tick)));
    }

    private Result mark(String name, String mark) {
        Result r = access.need("write");
        if (r != null) {
            return r;
        }
        if (name == null || name.isBlank() || name.length() > 80) {
            return Result.error(400, "name is needed (at most 80 characters)");
        }
        if ("none".equals(mark)) {
            marks.clear(name);
        } else if ("favourite".equals(mark) || "never".equals(mark)) {
            marks.set(name, DishMarks.Mark.valueOf(mark.toUpperCase(Locale.ROOT)));
        } else {
            return Result.error(400, "mark must be favourite, never or none");
        }
        return new Result(200, marks.snapshot());
    }

    /** A card action of the plan: {@code action} gives an error or null; then the plan is returned as the GET does. */
    private Result change(Call call, Function<Call, Result> action) {
        if (plan == null) {
            return null;
        }
        Result denied = access.need("write");
        if (denied != null) {
            return denied;
        }
        try {
            Result wrong = action.apply(call);
            return wrong != null ? wrong : new Result(200, plan.snapshot());
        } catch (PlanFailed e) {
            return Result.error(503, "no new dinner could be made just now; the plan stays as it is");
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        } catch (IllegalStateException e) {
            return Result.error(409, e.getMessage());
        }
    }

    private Result approve(Call call) {
        plan.approve();
        return null;
    }

    private Result swap(Call call) {
        String day = call.text("day");
        for (DayOfWeek d : DayOfWeek.values()) {
            if (day != null && d.name().equalsIgnoreCase(day.strip())) {
                plan.swap(d);
                return null;
            }
        }
        return Result.error(400, "day is a weekday name such as Tuesday");
    }

    private Result tick(Call call) {
        String item = call.text("item");
        if (item == null || !call.body().path("ticked").isBoolean()) {
            return Result.error(400, "item and ticked (true or false) are needed");
        }
        plan.tick(item, call.body().path("ticked").asBoolean());
        return null;
    }
}
