---
name: voice-audio
description: "Rules for the audio side of kitt's voice mode (H-033): audio stays on the box and is deleted right after transcription, the loopback-only voice service, HTTPS for kitt, the latency budget and how to measure each step, the test recordings, and the voices offered on the homelab page. Use when building or changing the voice service, recording or playback in kitt, voice choice, or the speed and privacy tests."
---

# Voice audio: privacy, speed and voices

Written for brief H-033 (`kitt/briefs/H-033-voice-mode.md` in the `product` repo) and its stack decision
(`kitt/research/stack-decision.md` there, "Voice mode (H-033)"). They are the source. Facts they do not give (model
size, port of the voice service, file paths, the names of Piper voices) are for the build to decide and document,
not for this skill to invent.

## Audio never leaves the box
- Speech-to-text and speech run on the box, in a new voice service in homelab that listens on loopback only. The
  exposure checker must pass.
- Kitt's browser test records no request to any host other than kitt during a voice turn.
- Audio is deleted right after transcription. Test: after 10 voice turns, no audio file of them exists anywhere on the
  box. Audio is never kept to tune recognition.
- Only the transcript text goes to Claude, and only for non-home requests (`voice-intents`).

## Stack (decided; do not reopen)
- Speech-to-text on the CPU while the box is the laptop, with a model that also knows Dutch (not an `.en` model).
  Moving it to the GPU on the GTX 1080 is a later config change, decided in a follow-up.
- Piper speaks.
- Kitt sends one upload on release. The turn's progress comes over kitt's SSE stream (H-032); the reply audio is
  streamed sentence by sentence. Needs H-032 built first.

## HTTPS for kitt
Browsers only allow the microphone on HTTPS.
- The gate serves kitt over HTTPS with a Tailscale certificate, at its tailnet name on its own port (8121 in the stack
  decision), never on a Funnel port (443, 8443, 10000).
- The old HTTP address no longer answers. The gate still answers only Chris's devices.
- The certificate renews by itself, and the docs say how it is renewed.

## In kitt
- A mic button on every screen that has chat: hold to record, release to send. On desktop, holding a key does the same
  while no text field has focus.
- Works in Chrome on Chris's Pixel, in a desktop browser and in a tablet browser.
- Shows a listening state while held, and a thinking state (the KITT scanner) until the answer starts.
- A spoken question gets a spoken answer; a typed question gets text only.
- A mute toggle stops all speech and is remembered on that device.
- Long answers start speaking at their first sentence, before the whole answer is ready.
- Pressing the button again while kitt speaks stops the speech and starts a new recording.
- Voice has an on/off switch for kitt on the homelab page; with it off, the mic button is hidden.

## Latency budget and how to measure it
- Measure each step of a home turn and a status turn on the box as it is now: upload, speech-to-text, intent, action
  or answer, first sound. Report the medians in the PR.
- Target on the current box (laptop): a home command's first sound within 4 s of releasing the button, median of 10.
- The 2 s target for home and status is not expected on the laptop; it is an open question for the move to the
  GTX 1080, not something to chase here.
- While voice runs, the local model's own speed for home commands from typed chat must not get worse by more than 10%:
  measure before and after, and report both.

## Test recordings
- Keep recorded English test phrases in the repo for the tests (the phrase set in `voice-intents`), including noise,
  silence and a too-short clip, which must lead to "not understood" and no action.
- They are test fixtures only, never recordings of real turns.

## Voices
- The homelab page offers at least 3 English voices (the stack decision says 3 or 4 Piper voices), each with a sample
  to play.
- The choice changes kitt's voice without a restart.
- Never clone or imitate a real person's voice.
- English only for now; the engine must already support Dutch for a later brief.
