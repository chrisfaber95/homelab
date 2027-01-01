"""A new SSH key for Chris's account: requested on the homelab page, added only after a confirmation."""
import re
import secrets
import subprocess
from dataclasses import dataclass
from datetime import datetime

from homelab_shared.clock import has_passed

from .errors import Refused

STATE = "keys"
PREFIX = "key-"
# Who may request one: only the service behind the homelab page, which checks with tailscale whois that it comes from
# a device of the owner. Not claude and not inbox: a key for this account is sudo.
REQUESTER = "inbox-runner"
MAX_WAITING = 3
TYPES = {"ssh-ed25519", "sk-ssh-ed25519@openssh.com", "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384",
         "ecdsa-sha2-nistp521", "sk-ecdsa-sha2-nistp256@openssh.com", "ssh-rsa"}
LABEL_RE = re.compile(r"[A-Za-z0-9._@-]{1,40}")


@dataclass(frozen=True)
class PublicKey:
    line: str  # for authorized_keys
    fingerprint: str

    @classmethod
    def parse(cls, text, label):
        """One public key without options (command=, from=, ...), with its own name as the comment."""
        kind, key = cls._parts(text)
        if not LABEL_RE.fullmatch(label):
            raise Refused("geef de sleutel een naam: letters, cijfers en . _ @ -, hooguit 40 tekens")
        line = f"{kind} {key} {label} (homelab-pagina {datetime.now().astimezone():%Y-%m-%d})"
        done = subprocess.run(["ssh-keygen", "-l", "-E", "sha256", "-f", "/dev/stdin"], input=line,
                              capture_output=True, text=True, timeout=10)
        found = re.match(r"(\d+) (SHA256:\S+) .* \((\S+)\)$", done.stdout.strip())
        if done.returncode != 0 or not found:
            raise Refused("ssh-keygen herkent dit niet als een geldige publieke sleutel")
        if found.group(3) == "RSA" and int(found.group(1)) < 2048:
            raise Refused(f"RSA-sleutel van {found.group(1)} bits is te zwak; gebruik ed25519")
        return cls(line, found.group(2))

    @staticmethod
    def _parts(text):
        if "PRIVATE KEY" in text:
            raise Refused("dit is een privésleutel; die deel je nooit. Plak het .pub-bestand")
        lines = [line.strip() for line in text.strip().splitlines() if line.strip()]
        if len(lines) != 1:
            raise Refused("plak precies één publieke sleutel (één regel)")
        parts = lines[0].split()
        if len(parts) < 2 or parts[0] not in TYPES:
            raise Refused("geen publieke sleutel: de regel begint met ssh-ed25519, ecdsa-sha2-... of ssh-rsa "
                          "(opties zoals command= of from= kan de pagina niet toevoegen)")
        if not re.fullmatch(r"[A-Za-z0-9+/]{16,16384}={0,3}", parts[1]):
            raise Refused("de sleutel zelf (het lange stuk na het type) is beschadigd")
        return parts[0], parts[1]


class SshKeyRequests:
    def __init__(self, user, machine, store, change_log, buttons, lock):
        self._user, self._machine, self._notifier = user, machine, machine.notifier
        self._store, self._log, self._buttons, self._lock = store, change_log, buttons, lock

    def waiting(self):
        return self._store.load(STATE, {})

    def request(self, text, label, device, by):
        """Adds nothing yet, only sends the question to the phone. Returns (id, what is remembered of it)."""
        key = PublicKey.parse(text, label)
        device = re.sub(r"[^\w .@-]", "", device)[:60].strip() or "onbekend apparaat"
        with self._lock:
            waiting = self.waiting()
            self._check_new(key, waiting)
            request_id = PREFIX + secrets.token_hex(4)
            item = {**self._buttons.new(), "summary": f"SSH-sleutel {label} voor {self._user}", "line": key.line,
                    "fingerprint": key.fingerprint, "device": device}
            self._store.save(STATE, {**waiting, request_id: item})
            self._log.record(kind="sshkey", change=request_id, summary=item["summary"], ok=True, user=by,
                             result=f"aangevraagd vanaf {device}, wacht op bevestiging ({key.fingerprint})")
        self._notifier.send(
            f"New SSH key for {self._user}: confirm within {self._buttons.minutes} min",
            f"Name: {label}\n{key.fingerprint}\nRequested on the homelab page from {device}.\n"
            f"Compare the fingerprint with ssh-keygen -lf <file>.pub. Didn't do this yourself? Don't confirm: "
            f"then nothing happens.\nVia SSH: sudo homelab-admin confirm {request_id}",
            actions=self._buttons.actions(request_id, item["key"]), priority=5)
        return request_id, item

    def confirm(self, request_id, by):
        with self._lock:
            waiting = self.waiting()
            item = waiting.pop(request_id, None)
            if not item:
                return False
            self._store.save(STATE, waiting)
            ok, result = self._add(item["line"])
            self._log.record(kind="sshkey", change=request_id, summary=item["summary"], ok=ok, user=by,
                             result=f"{result} ({item['fingerprint']})")
        self._notifier.send(f"{item['summary']}: {'added' if ok else 'failed'}", f"{item['fingerprint']}\n{result}",
                            priority=2 if ok else 4)
        return ok

    def expire(self):
        with self._lock:
            for request_id, item in self.waiting().items():
                if has_passed(item["deadline"]):
                    self._drop(request_id, item)

    def _drop(self, request_id, item):
        self._store.save(STATE, {name: other for name, other in self.waiting().items() if name != request_id})
        self._log.record(kind="sshkey", change=request_id, summary=item["summary"], ok=False, user=REQUESTER,
                         result=f"niet bevestigd binnen de tijd; niet toegevoegd ({item['fingerprint']})")

    def _check_new(self, key, waiting):
        if self._machine.authorized_keys(self._user).has(key.line):
            raise Refused(f"deze sleutel staat al bij {self._user}")
        if any(item["line"].split()[1] == key.line.split()[1] for item in waiting.values()):
            raise Refused("deze sleutel wacht al op bevestiging; kijk op je telefoon")
        if len(waiting) >= MAX_WAITING:
            raise Refused(f"er wachten al {len(waiting)} sleutels op bevestiging; "
                          "bevestig die of wacht tot ze verlopen")

    def _add(self, line):
        """Returns (ok, result)."""
        try:
            keys = self._machine.authorized_keys(self._user)
            if keys.has(line):
                return True, "stond er al"
            keys.add(line)
            return True, f"toegevoegd aan authorized_keys van {self._user}"
        except Exception as e:
            return False, f"mislukt: {e}"
