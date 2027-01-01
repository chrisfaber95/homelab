"""homelab: the router's log, one row per request, and the thumbs-down on its answers (docs/router.md, "Usage log")."""
import log_db

GROUP_KEYS = ("caller", "tier", "backend", "outcome", "count", "duration_ms", "prompt_tokens", "completion_tokens")
BAD_KEYS = ("caller", "tier", "backend", "count", "last")
FEEDBACK_KEYS = ("ts", "request_id", "caller", "tier", "backend", "note")


class UnknownRequest(Exception):
    pass


class NoAnswer(Exception):
    """The request failed, so there is nothing to disapprove of."""


class RequestLog:
    def __init__(self, database):
        self._database = database

    def add(self, **row):
        self._database.insert("requests", row)

    def state(self):
        return self._database.state()

    def thumbs_down(self, request_id, note):
        """Idempotent: a second one for the same request returns the first."""
        with self._database.cursor() as cursor:
            cursor.execute("SELECT caller, tier, backend, outcome FROM requests WHERE id = %s", (request_id,))
            request = cursor.fetchone()
            if not request:
                raise UnknownRequest(request_id)
            if request[3] == "failed":
                raise NoAnswer(request_id)
            cursor.execute("""INSERT INTO feedback (request_id, caller, tier, backend, note) VALUES (%s, %s, %s, %s, %s)
                              ON CONFLICT (request_id) DO NOTHING""", (request_id, *request[:3], note))
            cursor.execute(f"SELECT {', '.join(FEEDBACK_KEYS)} FROM feedback WHERE request_id = %s", (request_id,))
            return self._feedback(cursor.fetchone())

    def totals(self, since):
        """What the usage view is made of: requests per group, thumbs-down per group, and the latest thumbs-down."""
        with self._database.cursor() as cursor:
            cursor.execute("""SELECT caller, tier, backend, outcome, COUNT(*), COALESCE(SUM(duration_ms), 0),
                                     COALESCE(SUM(prompt_tokens), 0), COALESCE(SUM(completion_tokens), 0)
                              FROM requests WHERE ts >= %s GROUP BY caller, tier, backend, outcome
                              ORDER BY COUNT(*) DESC, caller, tier, backend, outcome""", (since,))
            groups = [dict(zip(GROUP_KEYS, row)) for row in cursor.fetchall()]
            cursor.execute("""SELECT caller, tier, backend, COUNT(*), MAX(ts) FROM feedback WHERE ts >= %s
                              GROUP BY caller, tier, backend ORDER BY COUNT(*) DESC, caller, tier, backend""", (since,))
            bad = [dict(zip(BAD_KEYS, (*row[:4], log_db.stamp(row[4])))) for row in cursor.fetchall()]
            cursor.execute(f"""SELECT {', '.join(FEEDBACK_KEYS)} FROM feedback WHERE ts >= %s
                               ORDER BY ts DESC, seq DESC LIMIT 20""", (since,))
            return groups, bad, [self._feedback(row) for row in cursor.fetchall()]

    @staticmethod
    def _feedback(row):
        return dict(zip(FEEDBACK_KEYS, (log_db.stamp(row[0]), *row[1:])))
