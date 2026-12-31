"""The commands that come in on the socket: who may ask what, and the answer."""
import json
from dataclasses import dataclass

from .changes_report import changes_text
from .errors import Refused
from .ssh_keys import REQUESTER

MAX_REQUEST = 65536


@dataclass(frozen=True)
class Peer:
    name: str
    admin: bool  # root or in the group sudo


class RequestHandler:
    def __init__(self, direct_path, key_requests, confirm_desk, approved_main, status_report, change_log):
        self._direct_path, self._key_requests, self._confirm_desk = direct_path, key_requests, confirm_desk
        self._approved_main, self._status_report, self._log = approved_main, status_report, change_log
        self._commands = {"instant": self._instant, "sshkey": self._sshkey, "confirm": self._confirm,
                          "skip-ci": self._skip_ci, "status": self._status, "changes": self._changes}

    def serve(self, connection, peer):
        """One request, a line of JSON, and one answer: {"ok", "text", ...}."""
        raw = b""
        while not raw.endswith(b"\n") and len(raw) < MAX_REQUEST:
            chunk = connection.recv(4096)
            if not chunk:
                break
            raw += chunk
        connection.sendall(json.dumps(self._answer(raw, peer), ensure_ascii=False).encode() + b"\n")

    def _answer(self, raw, peer):
        try:
            request = json.loads(raw)
            if not isinstance(request, dict):
                raise Refused("ongeldig verzoek")
            command = self._commands.get(str(request.get("cmd")))
            if not command:
                raise Refused("onbekend verzoek")
            return command(request, peer)
        except Refused as e:
            return {"ok": False, "text": f"geweigerd: {e}"}
        except Exception as e:
            return {"ok": False, "text": f"fout: {e}"}

    def _instant(self, request, peer):
        action, args = request.get("action"), request.get("args") or []
        try:
            # inbox: the inbox's tasks (F-021) follow the same list as claude.
            if peer.name not in ("claude", "inbox") and not peer.admin:
                raise Refused("alleen claude, inbox en beheerders")
            ok, text = self._direct_path.perform(action, args, (request.get("reason") or "").strip(), peer.name)
            return {"ok": ok, "text": text}
        except Refused as e:
            self._refused(peer, action, request.get("args"), request.get("reason"), e)
            raise

    def _sshkey(self, request, peer):
        if peer.name != REQUESTER and not peer.admin:
            e = Refused(f"een SSH-sleutel aanvragen kan alleen de homelab-pagina ({REQUESTER}), niet claude of inbox")
            self._refused(peer, "sshkey", [], "", e)
            raise e
        text, label, device = (str(request.get(name) or "") for name in ("key", "label", "by"))
        request_id, item = self._key_requests.request(text, label.strip(), device, peer.name)
        return {"ok": True, "text": f"{request_id} wacht op bevestiging tot {item['deadline']}", "id": request_id,
                "fingerprint": item["fingerprint"], "deadline": item["deadline"]}

    def _confirm(self, request, peer):
        if not peer.admin:
            raise Refused("bevestigen kan alleen de gebruiker (sudo homelab-admin confirm), niet Claude")
        ok = self._confirm_desk.confirm(str(request.get("change")), peer.name)
        return {"ok": ok, "text": "bevestigd" if ok else "die wijziging wacht niet op bevestiging "
                "(of toevoegen mislukte: zie homelab-admin changes)"}

    def _skip_ci(self, request, peer):
        commit = str(request.get("commit") or "")
        try:
            if not peer.admin:
                raise Refused("only a sudo user can skip CI (sudo homelab-admin skip-ci), not Claude")
            reason = (request.get("reason") or "").strip()
            if len(reason) < 5:
                raise Refused("give a reason (--reason), at least a few words")
            try:
                self._approved_main.let_through(commit, peer.name, reason)
            except ValueError as e:
                raise Refused(str(e))
            return {"ok": True, "text": f"{commit} runs without waiting for CI, once it is the newest on main"}
        except Refused as e:
            self._refused(peer, "skip-ci", [str(request.get("commit"))], request.get("reason"), e)
            raise

    def _status(self, request, peer):
        ok, text = self._status_report.read()
        return {"ok": ok, "text": text}

    def _changes(self, request, peer):
        return {"ok": True, "text": changes_text(self._log.entries(), int(request.get("n") or 0))}

    def _refused(self, peer, action, args, reason, error):
        self._log.record(kind="refused", user=peer.name, action=action, args=args, reason=reason, ok=False,
                         result=str(error))
