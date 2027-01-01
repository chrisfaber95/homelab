"""homelab: the router's tier table, config/router.json: which backend answers a tier, and what happens when it fails."""
import json
import os
import re
from pathlib import Path

import jobs

ROOT = Path(__file__).resolve().parent.parent
NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,63}$")  # a tier, and also a caller
OTHER = {"local": "claude", "claude": "local"}
ON_FAILURE = ("fail", "escalate")

_conf_cache = {}


def config_path():
    return Path(os.environ.get("ROUTER_CONFIG") or ROOT / "config" / "router.json")


def load_tiers():
    """The parsed and validated table, re-read when the file changes (no restart needed)."""
    path = config_path()
    mtime = path.stat().st_mtime_ns
    if _conf_cache.get("key") == (str(path), mtime):
        return _conf_cache["conf"]
    raw = json.loads(path.read_text())
    tiers = raw.get("tiers")
    if not isinstance(tiers, dict) or not tiers:
        raise ValueError("router.json: 'tiers' must be an object with at least one tier")
    for name, t in tiers.items():
        if not NAME_RE.match(name):
            raise ValueError(f"router.json: bad tier name {name!r}")
        if t.get("backend") not in OTHER:
            raise ValueError(f"router.json: tier {name}: backend must be one of {', '.join(OTHER)}")
        if t.get("on_failure", "fail") not in ON_FAILURE:
            raise ValueError(f"router.json: tier {name}: on_failure must be one of {', '.join(ON_FAILURE)}")
        if not isinstance(t.get("timeout"), (int, float)) or not 0 < t["timeout"] <= jobs.MAX_TIMEOUT:
            raise ValueError(f"router.json: tier {name}: timeout must be a number of seconds, 1 to {jobs.MAX_TIMEOUT}")
    default = raw.get("default_backend", "claude")
    if default not in OTHER:
        raise ValueError(f"router.json: default_backend must be one of {', '.join(OTHER)}")
    for name, t in tiers.items():
        if t.get("baseline", default) not in OTHER:
            raise ValueError(f"router.json: tier {name}: baseline must be one of {', '.join(OTHER)}")
    conf = {"default_backend": default, "tiers": tiers, "claude": {"command": "claude", "model": None, "extra_args": []} | raw.get("claude", {})}
    _conf_cache.update(key=(str(path), mtime), conf=conf)
    return conf
