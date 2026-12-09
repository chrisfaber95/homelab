---
name: voice-latency
description: "How to measure delay to first sound on the laptop for Piper and Kokoro-82M (H-037): same sentences, cold and warm, at least 10 runs each, medians, and how to report them in the PR, plus the rule for making Kokoro the English default. Use when adding Kokoro, comparing voices, or reporting speech speed."
---

# Voice latency: Piper against Kokoro

Written for brief H-037 (`kitt/briefs/H-037-kitt-converses-and-always-speaks.md` in the `product` repo). The brief and
`docs/voice.md` (homelab) are the source. Facts they do not give (Kokoro's package, model files, revision and hashes,
voice ids) are for the build to decide and document, not for this skill to invent.

In this repo: the voice service (`voice/`, `config/voice.json`), `bin/homelab-voice-bench` and the homelab page's voice list.

## What is measured
- Delay to first sound: from the speak request to the end of the call that returns the first sentence's audio (as
  `bin/homelab-voice-bench` does for `sound`). Playback start in the browser is not included; say so in the report.
- Engines: Kokoro-82M and Piper `en_GB-alan-medium` (Alan, the current English default). Piper stays for Dutch and for
  any language Kokoro lacks; Dutch is not measured here.

## How
- Run on the laptop, on the box's own voice service (loopback), with nothing else started on purpose. Name the laptop's
  CPU, GPU and the voice service's settings in the report.
- The same fixed sentences for both engines: a one-sentence reply, a medium reply, and the first sentence of a long
  reply. Keep them in the repo so the run can be repeated.
- Cold: the first request after the engine was just loaded or after it sat idle (restart the service or wait for the
  unload). Warm: after one warm-up request, with the model loaded.
- At least 10 runs per engine, per condition and per sentence. Report the median of each (not the mean) and the min and
  max. Extend `bin/homelab-voice-bench` rather than writing a second tool; it needs no audio on disk (everything in
  memory, as `docs/voice.md` requires).
- Also check that, while Kokoro runs, the box's other services still pass their health checks (`bin/homelab-health`).

## Report in the PR
- One table: engine, condition (cold, warm), sentence, runs, median, min, max in seconds. State the date and the
  commit measured.
- Say plainly what was not measured.
- Kokoro becomes the English default only if Chris prefers it after listening to the samples AND its warm median first
  sound is at most 1 s slower than Piper's. Otherwise Piper stays the default and Kokoro stays pickable. Choosing by
  ear is only Chris's: mark that criterion as not checked.
