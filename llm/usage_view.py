"""homelab: the router's usage view: what the rows of its log add up to, as JSON and as a page (docs/router.md)."""
from html import escape


def summary(days, since, totals, conf):
    """`totals` from RequestLog.totals, `conf` the tier table."""
    groups, bad, recent = totals
    served = [g for g in groups if g["outcome"] != "failed"]
    local = sum(g["count"] for g in served if g["backend"] == "local")
    return {"days": days, "since": since, "total": sum(g["count"] for g in groups), "groups": groups,
            "by_caller_tier": _per_caller_and_tier(groups),
            "served_locally": local, "share_local": round(local / sum(g["count"] for g in served), 3) if served else None,
            "escalations": sum(g["count"] for g in groups if g["outcome"] == "escalated"),
            "default_backend": conf["default_backend"], "claude_runs_avoided": _avoided(groups, conf),
            "thumbs_down": {"total": sum(b["count"] for b in bad), "groups": bad, "recent": recent}}


def _avoided(groups, conf):
    """Estimate (docs/router.md): a request the tier's own local backend answered, where the baseline is claude.
    Escalated ones do not count: claude was tried first."""
    def baseline(tier):  # what this tier would have used without the router; tiers gone from the table: the default
        return conf["tiers"].get(tier, {}).get("baseline", conf["default_backend"])

    return sum(g["count"] for g in groups
               if g["backend"] == "local" and g["outcome"] == "ok" and baseline(g["tier"]) == "claude")


def _per_caller_and_tier(groups):
    pairs = {}
    for g in groups:
        p = pairs.setdefault((g["caller"], g["tier"]), {"caller": g["caller"], "tier": g["tier"], "count": 0,
                                                       "local": 0, "claude": 0, "failed": 0})
        p["count"] += g["count"]
        p["failed" if g["outcome"] == "failed" else g["backend"]] += g["count"]
    return sorted(pairs.values(), key=lambda p: -p["count"])


def page(u):
    """The same numbers as a page (GET /usage)."""
    e = escape
    share = "n/a" if u["share_local"] is None else f"{u['share_local'] * 100:.0f}%"

    def table(head, body):
        th = "".join(f"<th>{e(h)}</th>" for h in head)
        tr = "".join("<tr>" + "".join(f"<td>{e(str(c))}</td>" for c in r) + "</tr>" for r in body)
        return f"<table><tr>{th}</tr>{tr}</table>" if body else "<p>None.</p>"

    pairs = table(["caller", "tier", "requests", "local", "claude", "failed"],
                  [[p["caller"], p["tier"], p["count"], p["local"], p["claude"], p["failed"]] for p in u["by_caller_tier"]])
    bad = table(["caller", "tier", "backend", "thumbs-down", "last"],
                [[b["caller"], b["tier"], b["backend"], b["count"], b["last"]] for b in u["thumbs_down"]["groups"]])
    recent = table(["when", "request id", "caller", "tier", "backend", "note"],
                   [[r[k] or "" for k in ("ts", "request_id", "caller", "tier", "backend", "note")]
                    for r in u["thumbs_down"]["recent"]])
    nav = " ".join(f'<a href="/usage?days={d}">{d} d</a>' for d in (1, 7, 30, 90))
    return f"""<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>LLM router usage</title>
<style>body{{font:15px system-ui,sans-serif;margin:1rem;max-width:60rem}}table{{border-collapse:collapse;margin:.5rem 0}}
td,th{{border:1px solid #8884;padding:.25rem .6rem;text-align:left}}.k{{font-size:1.4rem;font-weight:600}}
.cards span{{display:inline-block;margin:0 1.5rem .5rem 0}}</style></head><body>
<h1>LLM router usage</h1><p>Last {u['days']} days. {nav}</p>
<div class="cards"><span><div class="k">{u['total']}</div>requests</span>
<span><div class="k">{share}</div>served locally</span>
<span><div class="k">{u['claude_runs_avoided']}</div>Claude runs avoided (estimate)</span>
<span><div class="k">{u['escalations']}</div>escalated</span>
<span><div class="k">{u['thumbs_down']['total']}</div>thumbs-down</span></div>
<h2>Requests per caller and tier</h2>{pairs}
<h2>Thumbs-down per caller, tier and backend</h2>{bad}
<h2>Latest thumbs-down</h2>{recent}
<p><small>Avoided = answered by the local backend on a tier whose baseline is claude (default_backend
"{e(u['default_backend'])}" in config/router.json). See docs/router.md.</small></p></body></html>"""
