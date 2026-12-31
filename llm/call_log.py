"""homelab: the LLM helper's log, one row per call, and its totals for `llm usage` and the pages (docs/llm.md)."""
import log_db


class CallLog:
    def __init__(self, database):
        self._database = database

    def add(self, **row):
        self._database.insert("calls", row)

    def state(self):
        return self._database.state()

    def totals(self, days):
        since = log_db.since(days)
        out = {"days": days, "since": log_db.stamp(since)}
        with self._database.cursor() as cursor:
            for group in ("caller", "job"):
                cursor.execute(f"""SELECT {group}, COUNT(*), AVG(duration_ms)::float8, COUNT(*) FILTER (WHERE NOT ok)
                                   FROM calls WHERE ts >= %s GROUP BY {group} ORDER BY COUNT(*) DESC, {group}""", (since,))
                out["by_" + group] = [{group: name, **self._numbers(*rest)} for name, *rest in cursor.fetchall()]
            cursor.execute("""SELECT COUNT(*), AVG(duration_ms)::float8, COUNT(*) FILTER (WHERE NOT ok)
                              FROM calls WHERE ts >= %s""", (since,))
            out["total"] = self._numbers(*cursor.fetchone())
            cursor.execute("""SELECT model, MIN(gpu_pct) FROM calls WHERE ts >= %s AND gpu_pct IS NOT NULL
                              GROUP BY model ORDER BY model""", (since,))
            out["min_gpu_pct"] = dict(cursor.fetchall())
        return out

    def hourly(self, days):
        """Calls per hour in UTC ("2026-10-26T13"); the dashboard adds them up per day in its own time zone."""
        since = log_db.since(days)
        with self._database.cursor() as cursor:
            cursor.execute("""SELECT to_char(ts AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24') AS hour, COUNT(*),
                                     COUNT(*) FILTER (WHERE NOT ok)
                              FROM calls WHERE ts >= %s GROUP BY hour ORDER BY hour""", (since,))
            hours = [{"hour": hour, "count": count, "failures": failures} for hour, count, failures in cursor.fetchall()]
        return {"days": days, "since": log_db.stamp(since), "hours": hours}

    @staticmethod
    def _numbers(count, average_ms, failures):
        return {"count": count, "avg_seconds": round((average_ms or 0) / 1000, 1), "failures": failures}
