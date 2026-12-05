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

The backend's address for it (for example `VOICE_URL=http://127.0.0.1:8132` in `config/inbox.conf`) belongs to the task that
runs voice turns in the backend; it must stay a loopback address.

## On the homelab page: the Kitt voice section (H-033)

The section **Kitt voice** on the overview (`#kitt-voice`, next to Kitt) controls the settings a voice turn reads. They are read
fresh on every turn and every call of kitt's `GET /api/clients/kitt`, so a change needs no restart of any service.

| Setting | Stored as | Default | Effect |
|---|---|---|---|
| **Voice** | `kv` `switch:kitt_voice` | on | off: `voice.enabled` is false for kitt, which hides its mic button; the turn that runs voice must treat it as off. Off also while the Kitt switch is off |
| **Approve by voice** | `kv` `switch:kitt_voice_approve` | **off** | off: kitt says approvals by voice are off and nothing changes. Only counts while Voice is on |
| **Voice** picker | `kv` `kitt:voice` | the service's `default_voice` | the Piper voice id the turn passes as `voice` to `/v1/speak` |

The switches post to `/discord/kitt_voice/(on|off)` and `/discord/kitt_voice_approve/(on|off)` (the page's ordinary switch
forms; `ConversationStore.SWITCHES`). The picker is `frontend/src/pages/voice.ts`:

- `GET /api/voice`: the English voices (language `en*`, so at least the four above) from the voice service, each with a sample
  URL, the chosen voice and both switches. With the voice service down it answers `reachable: false` and the page says so.
- `GET /api/voice/<id>/sample`: the sample (`audio/wav`) through the inbox, so the browser never talks to the voice service.
  A "Play sample" button sits by every voice.
- `POST /api/voice/choose` (`voice=<id>`): stores the choice. An id that is not on the list is a 400. Choosing is the radio button.

The backend's address for the service is `VOICE_URL` in `config/inbox.conf` (loopback). For a voice turn, read
`ConversationStore.kittVoice()`: `{enabled, approve, voice}` (`approve` is false whenever `enabled` is). The turn itself
(routing, the spoken approval, progress) is another task of H-033; this section only holds the settings it reads. Voice in
Discord or on the homelab page itself is out of scope.
