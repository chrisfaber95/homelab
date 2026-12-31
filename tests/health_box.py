"""A pretend box for bin/homelab-health: every program it asks is a small script, every file is in a temporary folder.
It starts healthy; a test breaks one thing and reads the lines."""
import json
import os
import shutil
import subprocess
import tempfile
from datetime import datetime, timedelta, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
KERNEL = "6.8.0-1-generic"
HEALTHY = {
    "nvidia-smi": "echo 'Test GPU, 1000, 10, 550.1'",
    "dpkg-query": "echo 'install ok installed'",
    "ip": 'case "$*" in *route*) echo "default via 10.0.0.1 dev enp1 proto dhcp";; '
          '*) echo "2: enp1    inet 10.0.0.2/24 scope global enp1";; esac',
    "getent": "echo 140.82.121.4 github.com",
    "tailscale": """echo '{"BackendState":"Running","Self":{"DNSName":"box."},"TailscaleIPs":["100.1.1.1"]}'""",
    "ss": "echo LISTEN",
    "df": "printf 'Filesystem 1024-blocks Used Available Capacity Mounted\\n/dev/x 100 50 50000000 50%% /\\n'",
    "uname": f"echo {KERNEL}",
    "homelab-deploy": "echo fine",
}


def ago(**time):
    return (datetime.now(timezone.utc) - timedelta(**time)).isoformat(timespec="seconds")


class HealthBox:
    def __init__(self):
        self.root = Path(tempfile.mkdtemp(prefix="health-box-"))
        for folder in ("lib/bin", "lib/config", "fakes", "state", "backup", "answers",
                       "sys/boot", "sys/proc", "sys/run", "sys/etc/systemd/system"):
            (self.root / folder).mkdir(parents=True)
        shutil.copy(ROOT / "bin" / "homelab-health", self.root / "lib" / "bin")
        for program, body in HEALTHY.items():
            self.program(program, body)
        self.stopped()
        # curl: the answer for a URL is a file named after it: the status, then the body. No file: no connection.
        self.program("curl", f'''url="${{@: -1}}"; code=0; fail=0; write=0; quiet=0
for a in "$@"; do case $a in http*) url=$a;; -w) write=1;; -fsS) fail=1;; /dev/null) quiet=1;; esac; done
file="{self.root}/answers/${{url//\\//_}}"
[[ -e $file ]] && code=$(head -n1 "$file")
if (( write )); then printf '%03d' "$code"; elif (( code && ! quiet )); then tail -n +2 "$file"; fi
(( code )) || exit 7
(( fail && code >= 400 )) && exit 22; exit 0''')
        self.config("health.conf", 'EXPECTED_GPU="Test GPU, 1000 MiB"\nDISK_WARN_PCT=80\nDISK_FAIL_PCT=90\n')
        self.config("llm.conf", "LLM_PORT=8017\n")
        self.config("inbox.conf", 'INBOX_PORT=8105\nFORGE_URL="http://forge"\n')
        self.config("backup.conf", f'BACKUP_STATUS="{self.root}/backup.json"\nBACKUP_DIR="{self.root}/backup"\n'
                                   "BACKUP_MAX_AGE_HOURS=26\nBACKUP_MIN_FREE_PCT=10\n")
        (self.root / "sys/boot" / f"vmlinuz-{KERNEL}").touch()
        (self.root / "sys/proc/meminfo").write_text("SwapTotal: 4194304 kB\n")
        self.answer("https://github.com")
        self.answer("http://127.0.0.1:8017/health", body={"model": "small"})
        self.answer("http://app/")
        self.answer("http://web/")
        self.forge(paused=False)
        self.write("backup.json", ok=True, last_ok=ago(hours=1), file="backup.tar")
        self.write("voice.json", ok=True, at=ago(hours=1), calls=[{"name": "list", "ok": True}])
        self.write("state/_loop.json", poll_seconds=600)
        self.app("app", "service", url="http://app/")
        self.app("web", "compose", url="http://web/", running=True, running_at=ago(minutes=1), running_detail="2 containers")
        self.app("forge", "service")

    def close(self):
        shutil.rmtree(self.root, ignore_errors=True)

    def program(self, name, body):
        path = self.root / "fakes" / name
        path.write_text(f"#!/usr/bin/env bash\n{body}\n")
        path.chmod(0o755)

    def stopped(self, *units):
        """systemctl: every unit runs, except these."""
        down = "|".join(f"*{unit}*" for unit in units) or "-"
        self.program("systemctl", f'''state=active; case "$*" in {down}) state=failed;; esac
[[ "$*" == *--quiet* ]] || echo $state
[[ $state == active ]]''')

    def config(self, name, text):
        (self.root / "lib" / "config" / name).write_text(text)

    def write(self, file, /, **fields):
        (self.root / file).write_text(json.dumps(fields))

    def answer(self, url, status=200, body=None):
        (self.root / "answers" / url.replace("/", "_")).write_text(f"{status}\n{json.dumps(body or {})}\n")

    def silence(self, url):
        (self.root / "answers" / url.replace("/", "_")).unlink()

    def app(self, name, kind, url=None, status=None, **fields):
        health = {"url": url, "status": status} if url else None
        self.write(f"state/{name}.json", name=name, kind=kind, health=health, **fields)

    def forge(self, **state):
        self.answer("http://forge/api/state", body={"status": "building", "log": [], **state})

    def run(self):
        """(exit code, {check: (status, text)})."""
        env = os.environ | {"PATH": f"{self.root}/fakes:{os.environ['PATH']}", "HEALTH_SYS_ROOT": f"{self.root}/sys",
                            "STATE_DIR": f"{self.root}/state", "VOICE_CHECK_RESULT": f"{self.root}/voice.json"}
        out = subprocess.run(["bash", str(self.root / "lib/bin/homelab-health")], env=env, capture_output=True, text=True)
        lines = [line.split(None, 2) for line in out.stdout.splitlines()]
        return out.returncode, {name: (status, text) for status, name, text in lines}
