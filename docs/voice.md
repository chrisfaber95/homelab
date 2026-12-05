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

Piper (`piper-tts`), the voices in `/var/lib/homelab-voice/voices`, loaded on first use.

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

All from `rhasspy/piper-voices` at a pinned revision, checked by sha256 in `config/voice.json`. Add a voice by adding an entry
there and re-running the script. Dutch voices are for the later brief.

## Install and operate

`sudo bash /var/lib/homelab/repo/scripts/31-voice.sh` (first time by hand: a new script gets only a baseline from
`homelab-admin`). It needs the network once (PyPI and huggingface.co), creates the account `homelab-voice`, the venv and
`/var/lib/homelab-voice/{models,voices}` (root-owned, read-only for the service), installs the unit, and checks the service: the
voice list, every sample played back through the recogniser (piped, no file) and that only loopback listens. It runs again
after a merge that changes `voice/`, `config/voice.json` or the unit.

Memory: about 1 GB (the unit caps it at 3 GB); the recogniser and Piper each run one request at a time and the service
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
| `POST /api/voice/turn` | body = one recording (up to 8 MB). 202 `{"turn": n}`; 403 when voice is off or kitt may not ask; 413 when too big |
| `GET /api/voice/audio/<turn>/<n>` | one spoken sentence as WAV, from memory, for five minutes (never written to a file) |
| `GET /api/voice/state` | `{"enabled": bool, "voice": id or null}`; the same object is `voice` in `GET /api/clients/kitt`, so kitt can hide the mic |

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
   answer starts at its first sentence. The chosen voice is read on every turn. Typed questions never speak.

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
| `voice:voice` | chosen Piper voice id; empty = the voice service's default | empty |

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
model answered. `VoiceTurnTest` runs them through the real turn (fakes only for the voice service, local model, Home Assistant,
Claude, search and ntfy). Add a phrase there when a case is found.

## On the homelab page: the Kitt voice section (H-033)

The section **Kitt voice** on the overview (`#kitt-voice`, next to Kitt) controls the settings a voice turn reads. They are read
fresh on every turn and every call of kitt's `GET /api/clients/kitt`, so a change needs no restart of any service.

| Setting | Stored as | Default | Effect |
|---|---|---|---|
| **Voice** | `kv` `voice:enabled` | on | off: `voice.enabled` is false for kitt, which hides its mic button; uploads are refused. Off also while the Kitt switch is off |
| **Approve by voice** | `kv` `voice:approve` | **off** | off: kitt says approvals by voice are off and nothing changes. Only counts while Voice is on |
| **Voice** picker | `kv` `voice:voice` | the service's `default_voice` | the Piper voice id the turn passes as `voice` to `/v1/speak` |

The switches post to `/discord/kitt_voice/(on|off)` and `/discord/kitt_voice_approve/(on|off)` (the page's ordinary switch
forms; the route maps them to `VoiceSettings`' `voice:enabled` and `voice:approve`). The picker is `frontend/src/pages/voice.ts`:

- `GET /api/voice`: the English voices (language `en*`, so at least the four above) from the voice service, each with a sample
  URL, the chosen voice and both switches. With the voice service down it answers `reachable: false` and the page says so.
- `GET /api/voice/<id>/sample`: the sample (`audio/wav`) through the inbox, so the browser never talks to the voice service.
  A "Play sample" button sits by every voice.
- `POST /api/voice/choose` (`voice=<id>`): stores the choice. An id that is not on the list is a 400. Choosing is the radio button.

The backend's address for the service is `VOICE_URL` in `config/inbox.conf` (loopback). The voice turn reads the same keys through
`VoiceSettings` on every turn. Voice in Discord or on the homelab page itself is out of scope.
