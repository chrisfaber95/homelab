"""The results as text, for the terminal and the PR."""


def turns_report(result, runs, model):
    lines = [f"\nMedians over {runs} runs, seconds from release of the button (model {model}):\n"]
    for kind, scored in result.items():
        median, bad = scored["median_s"], scored["misrouted_or_unheard"]
        slowest = max((step for step in median if step != "total"), key=lambda step: median[step])
        lines += [f"{kind} turn" + (f" ({bad} of {runs} not heard or routed as expected)" if bad else ""),
                  "| step | " + " | ".join(median) + " |",
                  "|" + "---|" * (len(median) + 1),
                  "| median | " + " | ".join(f"{seconds:.2f}" for seconds in median.values()) + " |",
                  f"slowest step: {slowest} ({median[slowest]:.2f} s)"]
        if kind == "home":
            total = median["total"]
            lines.append(f"first sound {total:.2f} s: {'within' if total <= 4 else 'OVER'} the 4 s target")
        lines.append("")
    return "\n".join(lines)


def model_report(result, runs, model, pause):
    idle, busy, drop, rise = result["idle"], result["busy"], result["speed_drop_pct"], result["wall_rise_pct"]
    worst = max(drop, rise)
    return "\n".join([
        f"\nTyped home commands on {model}, median of {runs}:\n",
        "| | voice idle | voice busy | difference |", "|---|---|---|---|",
        f"| generation speed (tokens/s) | {idle['tok_s']:.1f} | {busy['tok_s']:.1f} | {-drop:+.1f}% |",
        f"| request wall time (s) | {idle['wall_s']:.2f} | {busy['wall_s']:.2f} | {rise:+.1f}% |",
        f"\nvoice work during the busy phase: {busy['voice_rounds']} speech-to-text + speech rounds, "
        + (f"{pause:g} s apart" if pause else "back to back"),
        f"worst difference {worst:.1f}%: {'within' if worst <= 10 else 'OVER'} the 10% limit"])


def first_sound_report(result):
    """One row per voice, condition and sentence."""
    lines = ["\n| voice | condition | sentence | runs | median (s) | min (s) | max (s) |", "|---|---|---|---|---|---|---|"]
    return "\n".join(lines + [
        f"| {voice} | {condition} | {name} | {t['runs']} | {t['median_s']:.2f} | {t['min_s']:.2f} | {t['max_s']:.2f} |"
        for voice, found in result.items() for condition in ("cold", "warm") for name, t in found[condition].items()])


def gap_report(gaps, base, other):
    worst = max(gaps.values())
    return "\n".join([
        *(f"warm median, {other} minus {base}, {name}: {gap:+.2f} s" for name, gap in gaps.items()),
        f"{other} warm median is {'at most' if worst <= 1.0 else 'MORE than'} 1 s slower than {base} on every sentence "
        f"(worst {worst:+.2f} s)"])
