# Voice service (H-033)

Speech-to-text and text-to-speech for kitt's voice mode, on the box. A small Python service that listens on
**127.0.0.1:8132** only. The homelab backend runs each voice turn and calls this service; kitt never talks to it directly.
The backend's side (routing, approvals, progress), kitt's button and the HTTPS gate are other tasks of H-033.

Code: `voice/voice_engine.py` (decoding, the "was there speech" check, recogniser, Piper), `voice/voice_server.py` (HTTP),
`voice/requirements.txt`. Config: `config/voice.json`. Unit: `systemd/homelab-voice.service`. Installer:
`scripts/31-voice.sh`. Tests: `tests/test_voice.py`.

## Rules

- **Loopback only.** The server binds `127.0.0.1` (`VOICE_HOST`; it exits on any other host), answers only clients on
  loopback (403 otherwise), has no ufw rule and no tailnet port. The unit adds `IPAddressDeny=any` with
  `IPAddressAllow=localhost`: the process can't reach anything but the box itself, so audio can't leave it.
  `bin/homelab-exposure` checks the unit, the port in `config/voice.json`, that the script opens no port and (once the unit is
  installed) that only `127.0.0.1:8132` listens.
- **Audio is deleted right after transcription: it is never written to a file.** An upload is read into memory, decoded
  from memory and dropped when the request ends, on success and on every failure. The unit has no `ReadWritePaths`
  (`ProtectSystem=strict`, `PrivateTmp=yes`, `PrivateDevices=yes`), so the process can't write anywhere that outlives it, and
  nothing is kept to tune recognition. The log has the request line, the clip's length and the verdict, never audio or text.
  `tests/test_voice.py` runs 10 uploads (speech, silence, too short, noise, junk) plus a failing recognition and checks that no
  file was opened for writing, the temp directory and the data directory are empty, and the unit and code contain nothing
  that could write.
- **No cloned voices.** Only the stock Piper voices below.

## Speech-to-text

`faster-whisper` on the CPU, model `Systran/faster-whisper-small` (multilingual, int8, 4 threads) at a pinned revision. It is
**not** an `.en` model, so Dutch needs no new engine: pass `?language=nl`. `default_language` is `en` (fixed language skips
detection, which saves about 1.5 s); `?language=auto` detects it.

Measured on this laptop (8 threads available, a 1 s command clip, model loaded): `small` with a fixed language about 1.5 s
(2.8 s with detection), `base` about 0.5 s but it misheard "Lights red" as "Light's red". `small` was chosen; the model,
threads and compute type are in `config/voice.json`. On the GTX 1080 a follow-up decides whether to move it to the GPU.

```
POST /v1/transcribe[?language=en|nl|auto]    body: one audio clip (webm/opus from a browser, ogg, mp4, wav ...)
```

Always 200 with a verdict:

```
{"understood": true,  "text": "lights red", "language": "en", "duration_s": 1.1, "ms": 1480}
{"understood": false, "reason": "silence", "message": "I did not hear anything.", "text": "", ...}
```

`reason` is one of `too_short` (under `min_seconds`, 0.5 s), `silence` (no frame above `silence_rms`, or under
`min_voiced_seconds` of sound), `noise` (sound, but the recogniser found no words, using its voice-activity filter) and
`unreadable` (not audio). The first two never reach the model. The caller must treat any `understood: false` as "say so
and do nothing". A crash of the engine is HTTP 500 with `"understood": false`; a bad `language` is 400; over 8 MB is 413.
Decoding webm/opus uses PyAV (installed with faster-whisper): no ffmpeg binary is needed.

## Speech

Two engines, both on the CPU, both loaded on first use: Piper (`piper-tts`, the voices in `/var/lib/homelab-voice/voices`) and,
for the English voices that say `"engine": "kokoro"` in `config/voice.json`, Kokoro-82M (H-037, below). Piper stays for Dutch and
for any language Kokoro lacks.

```
GET  /v1/voices                  {"default": id, "voices": [{id, name, language, description, sample_url}]}
GET  /v1/voices/<id>/sample      audio/wav, the voice saying a fixed line (made on first request, kept in memory)
POST /v1/speak                   {"text": "...", "voice": "<id>"}                 -> one audio/wav
POST /v1/speak                   {"text": "...", "voice": "<id>", "stream": true} -> NDJSON, one line per sentence:
                                 {"index": 0, "text": "First sentence.", "audio": "<base64 WAV>"}
```

With `stream` the response is chunked and the first line is sent as soon as the first sentence is synthesised, so a caller
can start playing it while the rest is made. A caller that receives an answer in pieces can also send one sentence per
`/v1/speak` call. Markdown marks are not read out; abbreviations and decimals are not sentence ends; sentences over 300
characters are cut at a comma. No `voice` means `default_voice`; an unknown one is 404. Text is limited to 5000 characters.
Without a restart, the voice is just a parameter of each call.

| id | voice |
|---|---|
| `en_US-lessac-medium` (default) | American English, female, clear and even |
| `en_US-ryan-medium` | American English, male, warm |
| `en_GB-alan-medium` | British English, male, calm |
| `en_GB-alba-medium` | Scottish English, female, bright |
| `nl_NL-pim-medium` | Dutch, male, clear: kitt's Dutch default (H-035) |
| `nl_NL-ronnie-medium` | Dutch, male, warm (H-035) |

All from `rhasspy/piper-voices` at a pinned revision, checked by sha256 in `config/voice.json` (the `.onnx` and the `.onnx.json`).
Add a voice by adding an entry there and re-running the script; the script refuses to finish without at least three English
voices, one Dutch voice and `en_GB-alan-medium`. A Dutch voice reads a Dutch sample line (`sample_text_nl`) and `scripts/31-voice.sh`
transcribes it back in Dutch and looks for the phrase in `sample_check.nl`.

**The Dutch candidates (H-035).** The build played three of the four stock `nl_NL` medium voices of the pinned revision (`pim`, `ronnie`, `mls`;
`alex` was not tried) on the box's own Piper and transcribed each back through the recogniser, in memory only. `ronnie` came back
word for word; `pim` with one slip ("voorlijst" for "voorlees"); `mls` was garbled and is not installed. I can't listen, so how they
sound is for Chris to judge in the picker (the voice choice is one tap).
The first candidate, `pim`, is the Dutch default. `alex`, `mls` and the `mls_*` low voices are left out until Chris asks for them.

## Kokoro-82M, a second English engine (H-037)

A more natural English voice. Kokoro has no Dutch, so Piper keeps Dutch (and anything Kokoro lacks); the script refuses a Kokoro
voice that is not English.

- **How it runs:** `kokoro-onnx` (pinned in `voice/requirements.txt`, ONNX Runtime on the CPU, no torch, no GPU). The model and voices
  file are `kokoro-v1.0.onnx` (fp32; the int8 file was no faster on this CPU) and `voices-v1.0.bin` of the GitHub release
  `model-files-v1.0` of `thewh1teagle/kokoro-onnx` (Kokoro-82M v1.0, Apache-2.0). `tts.kokoro` in `config/voice.json` pins the release and the
  sha256 of both files; `scripts/31-voice.sh` downloads them into `/var/lib/homelab-voice/kokoro` (root-owned) and refuses a mismatch,
  as for the Piper voices. The model loads on the first Kokoro request and stays loaded (about 0.5 GB more memory).
- **Voices:** `kokoro-af_heart` (Heart), `kokoro-af_bella`, `kokoro-am_michael`, `kokoro-bf_emma`, `kokoro-bm_george`, `kokoro-bm_daniel`.
  They are listed on the homelab page's Kitt voice section next to the Piper voices, each with a sample that plays (the same
  `/api/voice/<id>/sample` route as H-034; the description says Kokoro-82M). Add one by adding an entry with `"engine": "kokoro"` and the
  name of a voice inside `voices-v1.0.bin` as `kokoro_voice`.
- **Resource limits:** `tts.kokoro.threads` (2) caps the ONNX threads, and the unit has `CPUQuota=300%`, `Nice=5` and `MemoryMax=3G`, so
  Kokoro cannot take the whole CPU from the box's other services. See the PR for `bin/homelab-health` while Kokoro speaks.
- **Checked:** `scripts/31-voice.sh` transcribes every Kokoro sample back through the recogniser like the Piper ones;
  `bin/homelab-voice-check` call `kokoro` needs at least one `kokoro-*` voice in the list (and no odd ids) and compares the sha256 of
  the model and voices file on disk with `config/voice.json` (`VOICE_CHECK_KOKORO=0` skips it).
- **Piper stays the English default.** The default is one line in `config/inbox.conf`: `VOICE_DEFAULT_EN="en_GB-alan-medium"`
  (kitt uses it until Chris picks a voice on the page; a pick always wins). To make Kokoro the default change that line to
  e.g. `VOICE_DEFAULT_EN="kokoro-bm_george"` and restart the backend. Do it only when **both** hold: Chris prefers Kokoro after
  listening to the samples, and Kokoro's warm median first sound is at most 1 s slower than Piper Alan's (measure with the command below).
- **Measured (2026-12-09).** The box is the laptop for now (i7-7700HQ, 8 threads, 24 GB, GTX 1050 not used by speech; both engines on the CPU), so the
  voice service on the box is the one on the laptop. First sound = the time from the speak request to the end of the call that returns the first
  sentence's audio, 10 runs per voice, condition and sentence, seconds (`bin/homelab-voice-bench tts --runs 10`, commit 70a213f plus the Kokoro work;
  Kokoro voice `kokoro-bm_george`, 2 ONNX threads). Playback start in the browser is not included, and nothing else was started on purpose.

  | voice | condition | sentence | runs | median | min | max |
  |---|---|---|---|---|---|---|
  | Alan | cold | short | 10 | 0.63 | 0.58 | 0.92 |
  | Alan | cold | medium | 10 | 0.90 | 0.69 | 1.11 |
  | Alan | cold | long first | 10 | 0.97 | 0.88 | 1.31 |
  | Alan | warm | short | 10 | 0.08 | 0.06 | 0.09 |
  | Alan | warm | medium | 10 | 0.21 | 0.19 | 0.30 |
  | Alan | warm | long first | 10 | 0.34 | 0.32 | 0.38 |
  | Kokoro | cold | short | 10 | 2.37 | 2.30 | 2.45 |
  | Kokoro | cold | medium | 10 | 4.10 | 3.97 | 4.49 |
  | Kokoro | cold | long first | 10 | 5.83 | 5.73 | 5.97 |
  | Kokoro | warm | short | 10 | 0.96 | 0.94 | 1.00 |
  | Kokoro | warm | medium | 10 | 2.70 | 2.66 | 2.80 |
  | Kokoro | warm | long first | 10 | 4.50 | 4.42 | 4.59 |

  Warm median, Kokoro minus Alan: +0.88 s (short), +2.49 s (medium), +4.16 s (long first): not within 1 s on two of three sentences, so
  **Piper stays the default**. Memory after the warm runs: Alan 355 MB, Kokoro 869 MB. Not measured: other Kokoro voices, int8, the GPU, browser playback.
- **Measuring:** `bin/homelab-voice-bench tts [--runs 10] [--voices en_GB-alan-medium,kokoro-bm_george] [--json FILE]` starts its own
  throwaway voice service on a free loopback port and times one `/v1/speak` per fixed sentence (`voice/latency-sentences.json`: a short
  one, a medium one, the first sentence of a long reply), cold (a fresh service per run, so the model load is included) and warm (after a
  warm-up request); it prints a table of median, min and max and whether the warm median gap is within 1 s. The time ends when the first
  sentence's audio is returned; playback start in the browser is not included. Nothing is written to a file but the optional JSON of timings.

## Install and operate

`sudo bash /var/lib/homelab/repo/scripts/31-voice.sh` (first time by hand: a new script gets only a baseline from
`homelab-admin`). It needs the network once (PyPI and huggingface.co), creates the account `homelab-voice`, the venv and
`/var/lib/homelab-voice/{models,voices}` (root-owned, read-only for the service), installs the unit, and checks the service: the
voice list, every sample played back through the recogniser (piped, no file) and that only loopback listens. It runs again
after a merge that changes `voice/`, `config/voice.json` or the unit.

Memory: about 1 GB (the unit caps it at 3 GB; about 1.5 GB once Kokoro has been used); the recogniser and Piper each run one request at a time and the service
runs at `Nice=5`, so it yields to the local model.

```
curl -s http://127.0.0.1:8132/health
curl -s http://127.0.0.1:8132/v1/voices/en_GB-alan-medium/sample | curl -s -X POST --data-binary @- http://127.0.0.1:8132/v1/transcribe
python3 -m unittest tests.test_voice                          # fake engines, no model needed
VOICE_TEST_DATA=/var/lib/homelab-voice python3 -m unittest tests.test_voice   # also the real engines (use the service's venv)
```

The backend's address for it is `VOICE_URL` in `config/inbox.conf` (default `http://127.0.0.1:8132`); the backend refuses a
non-loopback address.

## The voice turn (backend)

The backend runs each turn (`backend/.../voice/VoiceTurns.java`); kitt only records, uploads and plays. Kitt's door
(`KittDoorFilter`, same peer check as every kitt route) has three routes, handled by `door/VoiceDoor.java`:

| Route | What |
|---|---|
| `POST /api/voice/turn[?language=en\|nl\|auto]` | body = one recording (up to 8 MB). 202 `{"turn": n}`; 403 when voice is off or kitt may not ask; 413 when too big; 400 for another `language`. `language` is passed to `/v1/transcribe` (`auto` detects it, about 1.5 s slower); without it the service's `default_language` (`en`) is used, so Dutch speech is heard as English |
| `GET /api/voice/audio/<turn>/<n>` | one spoken sentence as WAV, from memory, for five minutes (never written to a file) |
| `GET /api/voice/state` | `{"enabled": bool, "voice": id or null}`; the same object is `voice` in `GET /api/clients/kitt`, so kitt can hide the mic |
| `GET /api/voice/voices`, `GET /api/voice/voices/<id>/sample` | the homelab page's voice list and one sample (`audio/wav`), on kitt's door with the same peer check, so `bin/homelab-voice-check` can reach them without any loopback exemption on the front door. Not the choice (`POST /api/voice/choose` stays on the page) |

`GET /api/voice` is not on this door: it is only the homelab page's voice list.

A turn:

1. The upload goes to the voice service (`/v1/transcribe`) and is dropped.
2. Not understood (silence, noise, too short, unreadable): kitt says so, spoken, and nothing else happens (no conversation
   entry, nothing run).
3. The transcript is written to the conversation (author `chris`, client `kitt`, kind `question`, `ref = "voice"`; kitt's
   entries carry `"spoken": true`, Discord shows it like any message). The answer is written after it as kind `answer`.
4. Routing:
   - Every transcript is read by the local model first, exactly like typed chat (`ChatActions.plainMessage`, H-019): a home
     command is carried out and the reply says what was done to which items (or asks which one, changing nothing).
   - If it is not a home command it goes to Claude as text (`ClaudeVoiceAnswerer`). Claude runs without tools (the router's
     `route` runner); its prompt holds the transcript, the monitor's health checks, the running/waiting tasks, the draft
     briefs waiting for approval and the private search's answer. Audio never reaches it. Voice runs use ids from
     `r900000` up in `share/` so they never meet a router run. Claude changes nothing itself.
   - **Approval requests go to Claude too, and Claude may approve on a voice request.** When Chris orders "approve H-033"
     (not a question about approving), Claude answers exactly `APPROVE H-033`; that starts the approval. A question about
     approving is answered in words. Claude's answer only starts the rails below (the setting, a draft brief, the read-back,
     a spoken yes); it never approves by itself.
5. Speech: the answer is cut into sentences and each is made with `/v1/speak` and announced before the next is made, so a long
   answer starts at its first sentence. The chosen voice is read on every turn. A question typed in kitt speaks too when voice mode is on (below). A voice turn continues the box's conversation like a typed one: Claude gets what was said earlier (`docs/conversation.md`, "Continued conversations").

### Typed questions speak (H-037)

With voice mode on, the answer to a question **typed in kitt** is spoken in the tab where it was typed, and only there. The text
answer is unchanged (it goes to the conversation and the screen as before). This is the box side; playing the audio is kitt's.

**API for the kitt frontend** (kitt's door, same peer check):

1. Open the chat stream with a tab id: `GET /api/chat/stream?tab=<id>`, where `<id>` is a random string the tab makes once
   (letters, digits, `-`). A stream without `tab` never gets typed speech.
2. Send the question with the same id: `POST /api/conversation` with `{"kind": "question", "text": "...", "tab": "<id>"}`.
   Without `tab` nothing is spoken.
3. When the answer is ready the box sends `event: voice` on that tab's stream only, in the shape of a spoken turn's
   (`audio` per sentence, `{"turn": n, "stage": "audio", "index": i, "text": "...", "url": "/api/voice/audio/<n>/<i>", "last": bool}`),
   each with `"typed": true`, then `{"stage": "done", "outcome": "spoken"}`. Fetch each `url` (WAV, from memory, five minutes) and
   play them in order. If speaking fails, the event is `speech_failed` and the text answer stands. Typed events have no
   `heard`/`thinking` stages and make no conversation entry.

**When nothing is spoken:** voice mode off (the Voice switch or kitt's own switch); kitt's mute (the "Kitt speaks up" switch off); quiet
hours (23:00 to 07:00 by default, `quiet_start`/`quiet_end`) or the quiet control (1 hour, tomorrow); no `tab`; any question typed in
Discord (Discord's answers go through `ask` and never reach kitt's speech); a task. These are the settings that silence
announcements (`AnnounceSettings`), read on every answer. A spoken turn's reply is not held back by them (Chris just spoke); kitt's own mute button is a
client-side control and kitt should simply not play audio while muted.

**Long answers.** An answer of more than 5 sentences or about 60 words is spoken as a short version of at most 3 sentences, made by Claude
(the quick-answer model, no tools) in kitt's character (`Persona`) and the language of kitt's picker, keeping names, ids and what failed.
If Claude gives nothing usable or more than 3 sentences, the first 3 sentences of the answer are spoken. The full text is on the screen.
In Java: `VoiceTurns.speakTyped`, `KittDoor.answerQuestion(question, tab)`, `KittStreams.progressTo`. Tests: `TypedSpeechTest`, `KittStreamsTest`.

### One voice per language (H-035)

Kitt has two voices, one per language, each the same every time: English is **Alan** (`en_GB-alan-medium`) unless another English
voice is chosen, Dutch is **Pim** (`nl_NL-pim-medium`) unless another Dutch voice is chosen. The choices are `voice:en` and
`voice:nl` (above), read on every call (`VoiceSettings.voice(language)`), so a change needs no restart. `GET /api/voice/state` and
`voice` in `GET /api/clients/kitt` carry `{enabled, voice, voices: {en, nl}}`; `voice` is the English one, as before.

Which language a spoken reply is read in: Dutch text always gets the Dutch voice. The text decides first (`Languages.speak`: more Dutch
than English function words means Dutch, the other way round English); when it can't tell (a one-word reply), the language of the
turn decides: the `?language=` kitt asked for, or the language the recogniser detected with `auto`. Fixed English lines (the voice
service's "I did not hear anything.") are read by the English voice.

### Speech outside a voice turn (H-035)

`POST /api/voice/speak` on kitt's door (same peer check; needs `ask`; refused while voice is off) makes speech for things kitt says by
itself: an announcement, the greeting and the briefing. Body `{"text": "...", "language": "en"|"nl"}` (`language` optional: without
it the text's own language; any other value is a 400; text up to 3000 characters). Answer:

```
{"speech": 12, "language": "nl", "voice": "nl_NL-pim-medium",
 "clips": [{"index": 0, "text": "Goedemorgen.", "url": "/api/voice/audio/12/0", "last": false}, ...]}
```

Each clip is fetched like a turn's (`GET /api/voice/audio/<speech>/<n>`, WAV, from memory, five minutes, never a file). There is no
conversation entry and no progress event. This only makes the sound: whether kitt may speak (the `spoken` flag, quiet hours, the cap, the
"Kitt speaks up" switch) is the announcer's decision (`docs/announcer.md`). In Java: `VoiceTurns.say(text, language)`.

### Approving by voice

Own setting `approve` (below), **off by default**, read on every turn.

- Off: "Approving by voice is off. Nothing was changed."
- On: the backend starts the normal two-step approval as client kitt in plain mode `build` (never "without me", which does
  not exist by voice), and kitt reads back the id and title ("Approve and build H zero one six, Chat? Say yes to confirm.").
  The next upload within 30 seconds is the answer. Only a whole answer that is a yes ("yes", "yeah", "yep", "yes please",
  "confirm", "do it", ...) approves; "yes, without me", "no", another request, noise, or the switch turned off meanwhile cancels.
  After 30 seconds without an answer the backend cancels by itself and kitt says so (a turn of its own).
- An approval needs kitt's `approve` permission as well. It is logged (conversation entry kind `approval`, "Approved H-033
  from Kitt by voice and started the build"), the brief's commit says "approved by voice from kitt by Chris", and ntfy is sent
  as for every approval. Deny by voice is not built.

### Settings (read on every turn, no restart)

Stored in the inbox database table `kv` (`ConversationStore.voiceSetting`), read through `VoiceSettings`:

| Key | Meaning | Default |
|---|---|---|
| `voice:enabled` | voice for kitt; kitt's own switch off also turns it off. Off: uploads are refused (403) | on |
| `voice:approve` | approving by voice | off |
| `voice:en` | chosen Piper voice for English (H-035); empty = Alan | `en_GB-alan-medium` |
| `voice:nl` | chosen Piper voice for Dutch (H-035); empty = the Dutch default | `nl_NL-pim-medium` |
| `voice:voice` | the single choice before H-035; only read, as the English choice, while `voice:en` is empty | empty |

The Kitt voice section of the homelab page (below) writes these keys.

### Progress events

On kitt's existing chat stream (`GET /api/chat/stream`, H-032) the backend sends `event: voice` with a JSON body
`{"turn": n, "stage": ..., ...}`. They go through the same sender as the conversation entries, so the order is the order they
happened. Stages in turn order:

| stage | fields | when |
|---|---|---|
| `transcribing` | | the upload was accepted (kitt shows the thinking scanner) |
| `not_understood` | `reason`, `message` | nothing usable was heard; `message` is spoken |
| `heard` | `text` | the transcript |
| `thinking` | | the request is being read and answered |
| `confirming` | `brief`, `title`, `expires_in` | an approval was read back; the next upload answers it |
| `answering` | `text` | the answer starts (it is already in the conversation) |
| `audio` | `index`, `text`, `url`, `last` | one sentence is ready at `url`; play them in order |
| `speech_failed` | `message` | speaking failed; the text answer stands |
| `cancelled` | `reason` (`not_yes`, `timeout`, `switched_off`) | an approval was cancelled |
| `failed` | `message` | the turn broke (voice service down) |
| `done` | `outcome` | last event: `home`, `answered`, `not_understood`, `approval_read_back`, `approved`, `cancelled`, `approval_off`, `approval_refused`, `failed` |

A stream that is still sending its snapshot misses an event; the turn's outcome is in the conversation.

### Test phrases

`backend/src/test/resources/voice/phrases.json` holds the English phrases (home commands, questions that only mention lights or
briefs, status, unclear clips) and the approval dialogs (switch off, yes, other answers, no answer in 30 s, answer too late,
"without me", unknown brief, switch turned off in between), each with what it must lead to. `say` is the transcript the
recogniser returned for the recorded phrase (the clip's audio is not stored: audio is never kept); `model` is what the local
model answered. `VoiceTurnTest` and `VoiceApprovalTest` run them through the real turn (fakes only for the voice service, local model, Home Assistant,
Claude, search and ntfy). Add a phrase there when a case is found.

## On the homelab page: the Kitt voice section (H-033)

The section **Kitt voice** on the overview (`#kitt-voice`, next to Kitt) controls the settings a voice turn reads. They are read
fresh on every turn and every call of kitt's `GET /api/clients/kitt`, so a change needs no restart of any service.

| Setting | Stored as | Default | Effect |
|---|---|---|---|
| **Voice** | `kv` `voice:enabled` | on | off: `voice.enabled` is false for kitt, which hides its mic button; uploads are refused. Off also while the Kitt switch is off |
| **Approve by voice** | `kv` `voice:approve` | **off** | off: kitt says approvals by voice are off and nothing changes. Only counts while Voice is on |
| **Voice** picker | `kv` `voice:en`, `voice:nl` | Alan, Pim | the Piper voice id passed as `voice` to `/v1/speak` for that language |

The switches post to `/discord/kitt_voice/(on|off)` and `/discord/kitt_voice_approve/(on|off)` (the page's ordinary switch
forms; the route maps them to `VoiceSettings`' `voice:enabled` and `voice:approve`). The picker is `frontend/src/pages/voice.ts`:

- `GET /api/voice`: the English and Dutch voices (language `en*` and `nl*`) from the voice service, each with a sample
  URL, `chosen` (the voice in use per language: `{en, nl}`; `voice` is the English one) and both switches. The page shows two
  groups, English and Dutch, with one radio choice each. With the voice service down it answers `reachable: false` and the page says so.
- `GET /api/voice/<id>/sample`: the sample (`audio/wav`) through the inbox, so the browser never talks to the voice service.
  A "Play sample" button sits by every voice.
  The page's Content-Security-Policy has `media-src 'self'` for this: without it (`default-src 'none'`) the browser blocks
  the sample audio and Play sample does nothing, although the route answers 200 (H-034). When the voice service is down
  `GET /api/voice` answers `reachable: false` and the page says the voices can't be reached, not "no voices".
- `POST /api/voice/choose` (`voice=<id>`): stores the choice for that voice's own language (`voice:en` or `voice:nl`). An id that is not
  on the list is a 400. Choosing is the radio button; choosing a Dutch voice leaves the English one alone.

The backend's address for the service is `VOICE_URL` in `config/inbox.conf` (loopback). The voice turn reads the same keys through
`VoiceSettings` on every turn. Voice in Discord or on the homelab page itself is out of scope.

## Deployed check (H-034)

`bin/homelab-voice-check` calls the **real deployed routes** (never mocks) and exits non-zero, naming the call that failed and
what came back:

1. `kitt-voice-state`: `GET /api/voice/state` on the door, made the way kitt makes it: from kitt's service account (`setpriv`, root
   only; from another account the door's 403 is the answer, and is reported), with `X-Homelab-Client: kitt` and the owner's login.
2. `voice-list`: `GET /api/voice/voices` on the door, the same way as call 1 (the front door refuses the box's own address, and gets no loopback exemption); fails when the list is empty or marked `reachable: false`.
3. `sample:<id>`: `GET /api/voice/voices/<id>/sample` on the door for every listed voice. Passes only with a 2xx status, `audio/*` and a body over a WAV header.

```
homelab-voice-check [--wait SECONDS] [--json]    # one command; --wait first waits for the inbox and voice service
python3 -m unittest tests.test_voice_check       # the script against a stand-in server (checks no file is left behind)
```

4. `event-stream` (H-035): the fake event feed to kitt's announcement stream. The check opens `GET /api/announcements/stream` as kitt,
   waits for its `snapshot`, then sends a `deploy_ok` test event with `POST /internal/events/fake` on the backend (loopback
   `VOICE_CHECK_BACKEND_URL`, default `VOICE_CHECK_BASE` (`http://127.0.0.1:8105`; the backend is the inbox since the cut-over), with the facade secret from `VOICE_CHECK_SECRET_FILE`, default
   `/var/lib/homelab-inbox/backend-secret`, readable by root only, sent through stdin, never as an argument), and passes only when an
   `update` naming the event's id arrives on the stream within `VOICE_CHECK_EVENT_WAIT` seconds (20). The event carries `"flush": true`:
   the announcer delivers a flagged test event at once instead of after the 2-minute window, and leaves the real events waiting
   for theirs. Test events are never spoken, counted, written to the conversation or sent to Discord, so the check is invisible to
   Chris. It fails with its own message when the stream gives no snapshot (nothing was sent then), when the fake route refuses, and
   when the event is sent but never arrives.

5. `own-*` (H-036): kitt's own actions through the adapter's test-only scope, one action, one announcement, one log entry, then the test permission is removed and the real switch is unchanged. Details and the contract kitt must provide: `docs/kitt.md`, "Own actions on the box". Settings: `VOICE_CHECK_OWN` (0 skips), `VOICE_CHECK_OWN_URL`, `VOICE_CHECK_GATE_SECRET_FILE`.

It records no audio and writes no file: bodies stay in shell variables. Settings (environment): `VOICE_CHECK_BASE` (default
`http://127.0.0.1:8105`), `VOICE_CHECK_KITT_ACCOUNT`, `VOICE_CHECK_OWNER`, `VOICE_CHECK_TIMEOUT`, `VOICE_CHECK_BACKEND_URL`, `VOICE_CHECK_SECRET_FILE`, `VOICE_CHECK_EVENT_WAIT`.

**After every homelab and kitt deploy.** `homelab-deploy` (account `deploy`, which cannot act as kitt) touches
`/srv/homelab/state/_voice-check-request` when the homelab repo's deploy lands, and when a kitt deploy has started the service
successfully (`request_voice_check`; a failed kitt deploy requests nothing, the deploy failure itself shows). That starts
`homelab-voice-check.path` and so `homelab-voice-check.service` (root, oneshot, waits up to 90 s for the services), which writes the
result to `/var/lib/homelab-voice-check/last.json` (the one file that stays: the JSON result, no audio). `bin/homelab-health` reads
it as the check `voice`, so it shows in `homelab-overview` and `homelab-monitor` alerts like every other check. Both deploys use the same request file, so
there is nothing more to install for kitt. Install: `sudo bash
/var/lib/homelab/repo/scripts/33-voice-check.sh` (first time by hand: a new script gets only a baseline from `homelab-admin`).

**Ordering after a backend deploy.** The check must test the new jar, not the one still running. `--wait` therefore also waits until
the backend was started after the installed jar was written (`ActiveEnterTimestamp` of `homelab-inbox-backend` against the jar's
mtime; settings `VOICE_CHECK_BACKEND_JAR`, `VOICE_CHECK_BACKEND_UNIT`). If that does not happen within the wait (for example
`27-backend.sh` postponed the restart because a task was running), the check adds a failing call `backend-current` instead of
passing against the old code. `scripts/27-backend.sh` starts `homelab-voice-check.service` again once the new backend
answers, after a run that was still busy has ended (a touch of the request file is lost while the service runs). The voice list of call 2 now holds the Dutch voices as well, so call 3 plays a sample of each. Calls 2 and 3 go through kitt's door as kitt's account, so there is no longer a limit from the
homelab page refusing the box, and the front door has no loopback exemption.

**Triage when the `voice` check is red (2026-12-20).** Look at `/var/lib/homelab-voice-check/last.json` first and only the calls with
`ok: false`. On 2026-12-20 the voice service (STT, all 12 voices incl. Kokoro, port 8132, model files) was healthy and every
call passed except `backend-current`: `27-backend.sh` had postponed the backend restart because a task was running, so the backend
still ran the old jar. Nothing retries a postponed restart, so the check stays red until someone restarts it. Fix: when the task
queue is idle run `sudo systemctl restart homelab-inbox-backend` (it touches no voice file) and `touch /srv/homelab/state/_voice-check-request`.
Do not reinstall the voice service for that. Running `homelab-voice-check` as a non-root account fails calls 1, 2, 4 and 5 by design.

## Measuring speed (`bin/homelab-voice-bench`)

Brief H-033's speed criteria are measured with `bin/homelab-voice-bench` (Python stdlib only; run it on the box, as `inbox`,
`claude` or any account that can reach the services; it switches nothing and writes no audio or text to disk;
the code is in `python/homelab_voice_bench/`):

```
bin/homelab-voice-bench turns --runs 10 [--kinds home,status] [--json out.json]   # per-step medians of a home and a status turn
bin/homelab-voice-bench llm   --runs 10 [--voice-pause 8] [--json out.json]       # typed home commands, voice idle vs voice busy
python3 -m unittest tests.test_voice_bench                                        # the script's own checks (no services)
```

`turns` speaks the recorded test phrases (`phrases.json`) with the box's Piper (in memory only) and times, from the release of
the button: **upload** (the clip POSTed to a throwaway loopback receiver; the phone's own network leg is not included),
**stt** (`/v1/transcribe`), **intent** (the local model, with the prompt and options of `HomeIntent`/`OllamaModel`, read from the
Java source; every transcript goes through it, status turns included), **action** (home turns: one unauthenticated round trip to
Home Assistant's address, because the token is root-only and no light may be switched; it times the network leg only),
**answer** (status turns: the box notes, i.e. `bin/homelab-health` and the private search's `/v1/ask`, plus the Claude run through
`homelab-inbox-task route` with a throwaway runner home) and **sound** (`/v1/speak` for the first sentence; the end of that call is
the first sound; playback start in the browser is not included). One warm-up call runs first, so the numbers are for a loaded
recogniser and model (Ollama unloads the model after 5 idle minutes; the first turn after that is slower).

`llm` sends typed home commands straight to Ollama (same prompt and options), 10 times while voice is idle and 10 times while a
background loop does speech-to-text and speech (`--voice-pause 0`, the default, is nonstop: the worst case; `--voice-pause 8`
is a turn about every 8 s plus its own length), and compares the generation speed (Ollama's own `eval_count/eval_duration`) and
the request's wall time. Targets: a home command's first sound within 4 s of release (median of 10), and no more than 10% worse
typed home-command speed while voice runs.

### Measured on the laptop (2026-12-05, GTX 1050, `faster-whisper-small` int8 on 4 threads, `llama3.1:8b`)

Medians of 10, seconds from release of the button:

| turn | upload | stt | intent | action | answer | first sound | total |
|---|---|---|---|---|---|---|---|
| home | 0.00 | 1.60 | 4.98 | 0.00 | | 0.09 | **6.68** |
| status | 0.00 | 1.59 | 10.53 | | 34.98 | 0.22 | **49.02** |

The 4 s target for a home command's first sound is **missed** (6.68 s). The slowest step is the intent: the local model writes
about 25 tokens at 4 to 6 tokens/s on the CPU. Speech-to-text is 1.6 s. A status turn is slow because every status turn pays for
the private search's cited answer (about 40 s of the answer step, run on the same local model) before Claude is asked.

Typed home commands, voice idle against voice busy (generation speed / wall time): voice work nonstop 5.3 to 3.4 tokens/s
(-35.8%) and 5.37 to 8.24 s (+53.5%); a voice turn about every 8 s 5.4 to 5.2 tokens/s (-3.3%) and 4.87 to 5.72 s (+17.3%).
The 10% limit is **missed** on wall time (and on speed when voice runs nonstop); the recogniser and the model compete for the
same CPU cores. Not tuned here; the follow-up for the GTX 1080 decides whether speech-to-text moves to the GPU.

Tried and ruled out on 2026-12-05: offloading more of `llama3.1:8b` to the 2 GiB GPU (`num_gpu` 10 gave 5.9 against 5.3
tokens/s; 16 layers or more failed with out of memory next to the search embedder), so the intent step stays near 5 s here. What
would reach the 4 s target: a smaller local model for intent (`HOME_INTENT_MODEL`, needs a model pulled and the test phrases
re-run), a shorter answer from the intent prompt (about 27 tokens today), or the GTX 1080. Each changes the home-command code or
the box and is a decision for the follow-up, not part of measuring.
