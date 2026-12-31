"""The direct path: an action from the fixed list, with a reason, done at once and logged."""
from .errors import Refused


class DirectPath:
    def __init__(self, actions, lock, health, change_log):
        self._actions = {action.name: action for action in actions}
        self._lock, self._health, self._log = lock, health, change_log

    def perform(self, name, args, reason, user):
        """Returns (ok, text)."""
        if len(reason) < 5:
            raise Refused("geef een reden (--reason), minstens een paar woorden")
        if not isinstance(args, list) or not all(isinstance(arg, str) for arg in args):
            raise Refused("ongeldige argumenten")
        action = self._actions.get(str(name))
        if not action or not action.accepts(args):
            raise Refused(f"{name} {' '.join(args)} staat niet op de lijst")
        with self._lock:
            try:
                (result, changed), ok = action.perform(args), True
            except Refused:
                raise
            except Exception as e:
                result, changed, ok = f"mislukt: {e}", False, False
            health = self._health.after_change()
            self._log.record(kind="instant", user=user, action=name, args=args, reason=reason, ok=ok, result=result,
                             changed=changed, **health)
        if not health["health_ok"]:
            result += "\nHealth check faalt daarna: " + "; ".join(health["health_failing"])
        return ok, result
