#!/usr/bin/env bash
# homelab: H-033, the voice service (docs/voice.md): speech-to-text (faster-whisper, a multilingual Whisper model on the
# CPU) and text-to-speech (Piper), on the box, loopback only (127.0.0.1:8132, config/voice.json). Audio stays in memory and is
# never written to a file; the unit has no writable path and no network beyond loopback (systemd/homelab-voice.service).
# Creates the account homelab-voice (no login), a venv in /var/lib/homelab-voice/venv (voice/requirements.txt, exact
# versions), downloads the Whisper model at the pinned revision, the Piper voices (English and Dutch) at the pinned revision and
# Kokoro-82M (H-037, English only: the model and voices file of the pinned release) (all sha256 checked),
# installs the code and the config next to the other homelab programs, starts the service and checks it: the voice list
# answers, the samples play (each is transcribed back through the service, in a pipe: no audio file), the listener is
# 127.0.0.1 only. Re-running keeps downloaded models and only fetches what is missing or changed.
# Needs the network for the downloads (PyPI, huggingface.co); the running service needs none. No ufw rule: nothing here opens a port.
# Run as: sudo bash <homelab-repo>/scripts/31-voice.sh
# homelab-rerun: root voice config/voice.json systemd/homelab-voice.service
set -euo pipefail

REPO="$(dirname "$(dirname "$(readlink -f "$0")")")"
DEST=/usr/local/lib/homelab
STATE=/var/lib/homelab-voice
SERVICE=homelab-voice
CONF="$REPO/config/voice.json"

if [[ $EUID -ne 0 ]]; then
  echo "Run with sudo." >&2
  exit 1
fi
cfg() { python3 -I -c "import json,sys;d=json.load(open(sys.argv[1]));print(eval(sys.argv[2]))" "$CONF" "$1"; }
PORT=$(cfg 'd["port"]')
python3 -c 'import venv, ensurepip' 2>/dev/null || { echo "python3-venv is missing (config/machine.conf lists python3.12-venv)" >&2; exit 1; }

echo "== Account $SERVICE"
id "$SERVICE" >/dev/null 2>&1 || useradd -r -d "$STATE" -M -s /usr/sbin/nologin -U "$SERVICE"
# Owned by root, readable by the service: the service itself can write nothing here.
install -d -m 755 -o root -g root "$STATE" "$STATE/models" "$STATE/voices"

echo "== Python environment"
[[ -x $STATE/venv/bin/python ]] || python3 -m venv "$STATE/venv"
"$STATE/venv/bin/pip" install -q --disable-pip-version-check -r "$REPO/voice/requirements.txt"

echo "== Speech-to-text model: $(cfg 'd["stt"]["repo"]') at $(cfg 'd["stt"]["revision"]')"
MODEL_DIR="$STATE/models/$(cfg 'd["stt"]["model"]')"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
if [[ ! -s $MODEL_DIR/model.bin || $(cat "$MODEL_DIR/.revision" 2>/dev/null || true) != "$(cfg 'd["stt"]["revision"]')" ]]; then
  HF_HOME="$WORK/hf" "$STATE/venv/bin/python" - "$(cfg 'd["stt"]["repo"]')" "$(cfg 'd["stt"]["revision"]')" "$MODEL_DIR" <<'PY'
import sys
from huggingface_hub import snapshot_download
repo, revision, target = sys.argv[1:4]
snapshot_download(repo, revision=revision, local_dir=target)
PY
  cfg 'd["stt"]["revision"]' > "$MODEL_DIR/.revision"
fi
for f in model.bin config.json tokenizer.json vocabulary.txt; do [[ -s $MODEL_DIR/$f ]] || { echo "model file $f is missing" >&2; exit 1; }; done
# a multilingual model only: an English-only one would shut out Dutch later
[[ $(cfg 'd["stt"]["repo"]') != *.en ]] || { echo "the speech-to-text model must be multilingual, not .en" >&2; exit 1; }

echo "== Piper voices (revision $(cfg 'd["tts"]["revision"]'))"
REV=$(cfg 'd["tts"]["revision"]')
while IFS='|' read -r id path sha jsonsha; do
  for ext in onnx onnx.json; do
    want=$sha; [[ $ext == onnx.json ]] && want=$jsonsha
    file="$STATE/voices/$id.$ext"
    if [[ ! -s $file ]] || [[ $(sha256sum "$file" | cut -d' ' -f1) != "$want" ]]; then
      curl -fsSL -o "$WORK/$id.$ext" "https://huggingface.co/rhasspy/piper-voices/resolve/$REV/$path/$id.$ext"
      [[ $(sha256sum "$WORK/$id.$ext" | cut -d' ' -f1) == "$want" ]] || { echo "sha256 of $id.$ext does not match config/voice.json" >&2; exit 1; }
      install -m 644 -o root -g root "$WORK/$id.$ext" "$file"
    fi
  done
  echo "voice $id ok"
done < <(cfg '"\n".join("|".join([v["id"],v["path"],v["sha256"],v["json_sha256"]]) for v in d["tts"]["voices"] if v.get("engine","piper")=="piper")')
[[ $(cfg 'len([v for v in d["tts"]["voices"] if v["language"].startswith("en_") and v.get("engine","piper")=="piper"])') -ge 3 ]] || { echo "fewer than 3 English voices in config/voice.json" >&2; exit 1; }
[[ $(cfg 'len([v for v in d["tts"]["voices"] if v["language"].startswith("nl_")])') -ge 1 ]] || { echo "no Dutch (nl_NL) voice in config/voice.json" >&2; exit 1; }
[[ $(cfg 'len([v for v in d["tts"]["voices"] if v["id"]=="en_GB-alan-medium"])') -eq 1 ]] || { echo "en_GB-alan-medium (kitt's English voice) is missing from config/voice.json" >&2; exit 1; }

echo "== Kokoro-82M (English voices; release $(cfg 'd["tts"]["kokoro"]["release"]'))"
KDIR="$STATE/kokoro"
install -d -m 755 -o root -g root "$KDIR"
for kind in model voices; do
  kfile=$(cfg "d['tts']['kokoro']['${kind}_file']"); want=$(cfg "d['tts']['kokoro']['${kind}_sha256']")
  if [[ ! -s $KDIR/$kfile ]] || [[ $(sha256sum "$KDIR/$kfile" | cut -d' ' -f1) != "$want" ]]; then
    curl -fsSL -o "$WORK/$kfile" "$(cfg 'd["tts"]["kokoro"]["base_url"]')/$kfile"
    [[ $(sha256sum "$WORK/$kfile" | cut -d' ' -f1) == "$want" ]] || { echo "sha256 of $kfile does not match config/voice.json" >&2; exit 1; }
    install -m 644 -o root -g root "$WORK/$kfile" "$KDIR/$kfile"
  fi
  echo "kokoro $kfile ok"
done
"$STATE/venv/bin/python" -c 'import kokoro_onnx' || { echo "kokoro-onnx is not installed in the venv" >&2; exit 1; }
[[ $(cfg 'len([v for v in d["tts"]["voices"] if v.get("engine")=="kokoro"])') -ge 1 ]] || { echo "no Kokoro voice in config/voice.json" >&2; exit 1; }
[[ $(cfg 'len([v for v in d["tts"]["voices"] if v.get("engine")=="kokoro" and not v["language"].startswith("en_")])') -eq 0 ]] || { echo "Kokoro voices are English only (Dutch stays on Piper)" >&2; exit 1; }

echo "== Programs and unit"
install -d -m 755 "$DEST/voice" "$DEST/config"
install -m 644 "$REPO/voice/voice_engine.py" "$REPO/voice/voice_server.py" "$DEST/voice/"
install -m 644 "$CONF" "$DEST/config/voice.json"
install -m 644 "$REPO/systemd/$SERVICE.service" "/etc/systemd/system/$SERVICE.service"
grep -q "^Environment=VOICE_PORT=$PORT\$" "/etc/systemd/system/$SERVICE.service" || { echo "VOICE_PORT in the unit differs from config/voice.json" >&2; exit 1; }
systemctl daemon-reload
systemctl enable "$SERVICE.service"
systemctl restart "$SERVICE.service"

echo "== Check"
for _ in $(seq 20); do curl -fsS "http://127.0.0.1:$PORT/health" >/dev/null 2>&1 && break; sleep 1; done
curl -fsS "http://127.0.0.1:$PORT/health"; echo
listeners=$(ss -Htln "sport = :$PORT" | awk '{print $4}')
[[ -n $listeners ]] && ! grep -qvE '^(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]|\[::1\]):' <<<"$listeners" \
  || { echo "the voice service must listen on loopback only, got: $listeners" >&2; exit 1; }
# Each voice's sample goes straight into the recogniser through a pipe, so no audio file exists at any point.
# A Dutch voice reads a Dutch line, so it is transcribed back in Dutch and checked against the Dutch phrase.
for id in $(curl -fsS "http://127.0.0.1:$PORT/v1/voices" | python3 -I -c 'import json,sys;print(*[v["id"] for v in json.load(sys.stdin)["voices"]])'); do
  lang=en; [[ $id == nl_* ]] && lang=nl
  heard=$(curl -fsS "http://127.0.0.1:$PORT/v1/voices/$id/sample" | curl -fsS -X POST --data-binary @- "http://127.0.0.1:$PORT/v1/transcribe?language=$lang" \
    | python3 -I -c 'import json,sys;d=json.load(sys.stdin);print(d["text"] if d["understood"] else "")')
  [[ $heard == *"$(cfg "d['tts']['sample_check']['$lang']")"* ]] || { echo "voice $id: the sample was not understood back (heard '$heard')" >&2; exit 1; }
  echo "voice $id: sample ok"
done
echo "voice service ready on 127.0.0.1:$PORT"
