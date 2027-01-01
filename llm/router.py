#!/usr/bin/env python3
"""homelab: LLM router (H-012). One place to send an LLM request.

A request carries a caller and a tier. config/router.json maps the tier to a backend: the local model (the F-017
core in jobs.py) or the `claude` CLI (Pro subscription; no API key is used or stored, and the key variables are
removed from the environment of the CLI). Per tier the config says what happens on failure or timeout: fail, or
escalate to the other backend. Every request is logged in PostgreSQL (request_log.py); a request never fails because
the log cannot be written.

  POST /v1/route     {"caller", "tier", "messages" | "prompt", "system"?, "job"?, "timeout"?}
  GET  /v1/tiers     the tier table
  POST /v1/feedback  {"request_id", "note"?}   thumbs-down on a logged answer
  GET  /v1/usage?days=7
  GET  /v1/limit     is Chris's own Claude usage limit reached, and when does it reset (what the inbox backend knows)
  POST /v1/limit/check                         the same after one tiny Claude call, at most every 5 minutes
  GET  /usage?days=7                           the same as a page (tailnet only, like the rest)
  GET  /health       also says whether the log can be written, and how many rows were lost since the start

Stdlib and psycopg2. Overridable for tests: ROUTER_CONFIG, ROUTER_DSN, ROUTER_PORT.
"""
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import uuid
from http.server import BaseHTTPRequestHandler
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE), str(HERE.parent / "python")]
import claude_limit  # noqa: E402
import jobs  # noqa: E402
import log_db  # noqa: E402
import request_log  # noqa: E402
import usage_view  # noqa: E402
from homelab_shared.tailnet import TailnetServer, client_allowed  # noqa: E402
from tiers import NAME_RE, OTHER, config_path, load_tiers  # noqa: E402

MAX_BODY = 1_000_000
# The claude CLI must run on the subscription: these would switch it to API billing.
API_ENV = ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN")


class RouterError(Exception):
    def __init__(self, status, message, code, request_id=None):
        super().__init__(message)
        self.status, self.code, self.request_id = status, code, request_id


# --- Log: the service's role may add and read rows, nothing else (llm/sql/001_logs.sql)

LOG = request_log.RequestLog(log_db.LogDatabase(os.environ.get("ROUTER_DSN") or "dbname=llm user=llm_router"))


def add_feedback(request_id, note=None):
    """Thumbs-down on a logged answer."""
    if not isinstance(request_id, str) or not request_id.strip():
        raise RouterError(400, "request_id is verplicht.", "bad_request")
    if note is not None and (not isinstance(note, str) or len(note) > 1000):
        raise RouterError(400, "note moet tekst zijn, tot 1000 tekens.", "bad_request")
    try:
        return LOG.thumbs_down(request_id, (note or "").replace("\0", "").strip() or None)
    except request_log.UnknownRequest:
        raise RouterError(404, f"Geen gelogd verzoek met id {request_id!r}.", "unknown_request")
    except request_log.NoAnswer:
        raise RouterError(400, "Dat verzoek gaf geen antwoord; er valt niets af te keuren.", "no_answer")


# --- Claude usage limit (HL-7): the inbox backend knows it (claude_limit.py, docs/router.md "Usage limit")

LIMIT = claude_limit.LimitClient()


def ask_claude():
    try:
        BACKENDS["claude"]({"prompt": "Reply with the single word: ok"}, 60)
    except jobs.JobError:
        pass  # run_claude has reported what it came to


PROBE = claude_limit.Probe(ask_claude)


def usage(days):
    since = log_db.since(days)
    totals = LOG.totals(since)
    try:
        conf = load_tiers()
    except (OSError, ValueError):  # the view must still work on a broken table
        conf = {"default_backend": "claude", "tiers": {}}
    return usage_view.summary(days, log_db.stamp(since), totals, conf)


# --- Backends: (request, timeout) -> (text, prompt_tokens, completion_tokens); errors are jobs.JobError

def _messages(req):
    if req.get("messages"):
        return req["messages"]
    return [{"role": "user", "content": req["prompt"]}]


def run_local(req, timeout):
    job = req.get("job")
    if job:
        text, resp = jobs.run_job(job, {**req, "messages": _messages(req)}, timeout)
    else:
        text, resp = jobs.run_chat(_messages(req), timeout, req.get("system"))
    return text, resp.get("prompt_eval_count"), resp.get("eval_count")


def claude_prompt(req):
    parts = []
    system = req.get("system")
    schema = None
    if req.get("job"):
        system, schema = jobs.job_system(req["job"], req)
    if system:
        parts.append(system)
    msgs = _messages(req)
    if len(msgs) == 1 and msgs[0].get("role", "user") == "user":
        parts.append(msgs[0].get("content") or "")
    else:
        parts += [f"{m.get('role', 'user')}: {m.get('content') or ''}" for m in msgs]
    return "\n\n".join(parts), schema


def parse_claude_output(raw):
    """(text, prompt_tokens, completion_tokens) from `claude -p --output-format json`; tokens None if absent."""
    try:
        data = json.loads(raw)
    except ValueError:
        raise jobs.JobError(502, f"claude gaf geen JSON: {raw[:200]!r}", "claude_error")
    if isinstance(data, list):  # newer CLIs may print the event list: take the result event
        data = next((e for e in reversed(data) if isinstance(e, dict) and e.get("type") == "result"), {})
    if not isinstance(data, dict) or data.get("is_error") or not isinstance(data.get("result"), str):
        raise jobs.JobError(502, f"claude meldde een fout: {str(data.get('result') if isinstance(data, dict) else data)[:300]}",
                            "claude_error")
    u = data.get("usage") if isinstance(data.get("usage"), dict) else {}
    prompt = sum(u.get(k) or 0 for k in ("input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens"))
    completion = u.get("output_tokens")
    return data["result"].strip(), (prompt if u else None), completion


def run_claude(req, timeout):
    conf = load_tiers()["claude"]
    prompt, schema = claude_prompt(req)
    # --tools "": a request is text in, text out. Prompt injection must not reach tools (Bash, file access).
    cmd = [conf["command"], "-p", "--output-format", "json", "--tools", ""]
    if conf.get("model"):
        cmd += ["--model", conf["model"]]
    cmd += list(conf.get("extra_args") or [])
    env = {k: v for k, v in os.environ.items() if k not in API_ENV}
    with tempfile.TemporaryDirectory(prefix="router-") as cwd:  # a plain question needs no repo
        try:
            out = subprocess.run(cmd, input=prompt, capture_output=True, text=True, timeout=timeout, cwd=cwd, env=env)
        except subprocess.TimeoutExpired:
            raise jobs.JobError(504, f"De job duurde langer dan {timeout:.0f} s (timeout).", "timeout")
        except OSError as e:
            raise jobs.JobError(503, f"claude is niet te starten: {e}", "claude_unavailable")
    try:
        if out.returncode != 0:
            raise jobs.JobError(502, f"claude stopte met code {out.returncode}: {(out.stderr or out.stdout)[:300]}",
                                "claude_error")
        text, pt, ct = parse_claude_output(out.stdout)
    except jobs.JobError as e:
        if LIMIT.hit(out.stdout, out.stderr, out.returncode):
            raise jobs.JobError(429, f"Chris's Claude usage limit is reached: {e}", "claude_limit")
        raise
    LIMIT.answered()
    if schema:
        try:
            value = json.loads(re.sub(r"^```(?:json)?\s*|\s*```$", "", text.strip()))
            jobs.validate(value, schema)
            text = json.dumps(value, ensure_ascii=False)
        except ValueError as e:
            raise jobs.JobError(502, f"ongeldige JSON van claude: {e}", "invalid_output")
    if not text:
        raise jobs.JobError(502, "claude gaf een leeg antwoord", "invalid_output")
    return text, pt, ct


BACKENDS = {"local": run_local, "claude": run_claude}  # tests replace entries with fakes


# --- Route

def parse_request(req):
    if not isinstance(req, dict):
        raise RouterError(400, "De body is geen JSON-object.", "bad_request")
    caller, tier = req.get("caller"), req.get("tier")
    if not isinstance(caller, str) or not NAME_RE.match(caller):
        raise RouterError(400, "caller is verplicht (letters, cijfers, . _ : -, tot 64 tekens).", "bad_request")
    if not isinstance(tier, str) or not tier:
        raise RouterError(400, "tier is verplicht.", "bad_request")
    if not (isinstance(req.get("prompt"), str) and req["prompt"].strip()) and not (
            isinstance(req.get("messages"), list) and req["messages"]):
        raise RouterError(400, "prompt of messages is verplicht.", "bad_request")
    if req.get("job") not in (None, *jobs.JOBS):
        raise RouterError(400, f"Onbekende job {req.get('job')!r}; kies uit {', '.join(jobs.JOBS)}.", "bad_request")
    return caller, tier


def route(req):
    """Run one request. Returns the result dict; raises RouterError (already logged, except bad requests).
    Both carry a request id, the handle for feedback (bad requests get one too, but are not logged)."""
    rid = uuid.uuid4().hex[:12]
    try:
        return {**_route(req, rid), "request_id": rid}
    except RouterError as e:
        e.request_id = rid
        raise


def _route(req, rid):
    caller, tier = parse_request(req)
    try:
        conf = load_tiers()
    except (OSError, ValueError) as e:
        raise RouterError(500, f"router.json is onbruikbaar: {e}", "bad_config")
    if tier not in conf["tiers"]:
        raise RouterError(400, f"Onbekende tier {tier!r}; kies uit {', '.join(conf['tiers'])}.", "unknown_tier")
    t = conf["tiers"][tier]
    try:
        timeout = float(req.get("timeout") or t["timeout"])
    except (TypeError, ValueError):
        raise RouterError(400, "timeout moet een getal (seconden) zijn.", "bad_request")
    if not 0 < timeout <= jobs.MAX_TIMEOUT:
        raise RouterError(400, f"timeout moet tussen 0 en {jobs.MAX_TIMEOUT} s liggen.", "bad_request")

    start = time.monotonic()
    attempts = [t["backend"]]
    errors = []
    result = None
    while True:
        name = attempts[-1]
        try:
            result = BACKENDS[name](req, timeout)
            break
        except jobs.JobError as e:
            err = e
        except Exception as e:  # a backend bug must still end in a logged, visible failure
            err = jobs.JobError(500, f"Interne fout: {e}", "internal")
        errors.append(f"{name}: {err.code}: {err}")
        # A bad request is the caller's fault: another backend would not help.
        if t.get("on_failure", "fail") == "escalate" and len(attempts) == 1 and err.code != "bad_request":
            attempts.append(OTHER[name])
            continue
        break

    row = {"id": rid, "caller": caller, "tier": tier, "backend": attempts[-1],
           "escalated_from": attempts[0] if len(attempts) > 1 else None,
           "duration_ms": int((time.monotonic() - start) * 1000)}
    if result is None:
        row |= {"outcome": "failed", "error": " | ".join(errors)}
        _log(row)
        raise RouterError(err.status, " | ".join(errors) if len(errors) > 1 else str(err), err.code)
    text, pt, ct = result
    row |= {"outcome": "escalated" if len(attempts) > 1 else "ok", "error": errors[0] if errors else None,
            "prompt_tokens": pt, "completion_tokens": ct}
    _log(row)
    return {"output": text, "caller": caller, "tier": tier, "backend": row["backend"], "outcome": row["outcome"],
            "escalated_from": row["escalated_from"], "duration_ms": row["duration_ms"],
            "usage": {"prompt_tokens": pt, "completion_tokens": ct}}


def _log(row):
    try:
        LOG.add(**row)
    except Exception as e:  # the answer matters more than the log line, but say so
        sys.stderr.write(f"router-log schrijven mislukt: {e}\n")


# --- HTTP

class Handler(BaseHTTPRequestHandler):
    server_version = "homelab-router/1"

    def log_message(self, fmt, *args):
        sys.stderr.write(f"{self.client_address[0]} {fmt % args}\n")

    def send_json(self, status, obj, content_type="application/json; charset=utf-8", request_id=None):
        data = obj.encode() if isinstance(obj, str) else json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        if request_id:
            self.send_header("X-Request-Id", request_id)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def send_error_json(self, status, message, code, request_id=None):
        error = {"message": message, "type": code, "code": code}
        if request_id:
            error["request_id"] = request_id
        self.send_json(status, {"error": error}, request_id=request_id)

    def allowed(self):
        if client_allowed(self.client_address[0]):
            return True
        self.send_error_json(403, "Alleen vanaf het tailnet.", "forbidden")
        return False

    def do_GET(self):
        if not self.allowed():
            return
        path, _, query = self.path.partition("?")
        if path == "/v1/tiers":
            try:
                conf = load_tiers()
            except (OSError, ValueError) as e:
                return self.send_error_json(500, str(e), "bad_config")
            self.send_json(200, {"tiers": conf["tiers"]})
        elif path in ("/v1/usage", "/usage"):
            params = dict(p.split("=", 1) for p in query.split("&") if "=" in p)
            try:
                days = min(90, max(1, int(params.get("days", 7))))
            except ValueError:
                return self.send_error_json(400, "days moet een getal zijn.", "bad_request")
            try:
                numbers = usage(days)
            except log_db.LogUnavailable as e:
                return self.send_error_json(503, f"The log cannot be read: {e}", "log_unavailable")
            if path == "/usage":
                self.send_json(200, usage_view.page(numbers), "text/html; charset=utf-8")
            else:
                self.send_json(200, numbers)
        elif path == "/v1/limit":
            self.send_json(200, LIMIT.state())
        elif path == "/health":
            try:
                self.send_json(200, {"ok": True, "tiers": list(load_tiers()["tiers"]), "log": LOG.state()})
            except (OSError, ValueError) as e:
                self.send_json(503, {"ok": False, "error": str(e)})
        else:
            self.send_error_json(404, f"Onbekend pad {path}.", "not_found")

    def do_POST(self):
        if not self.allowed():
            return
        path = self.path.partition("?")[0]
        if path == "/v1/limit/check":
            PROBE.run()
            return self.send_json(200, LIMIT.state())
        if path not in ("/v1/route", "/v1/feedback"):
            return self.send_error_json(404, f"Onbekend pad {self.path}.", "not_found")
        try:
            length = int(self.headers.get("Content-Length") or 0)
            if length > MAX_BODY:
                raise RouterError(413, "De body is te groot.", "too_large")
            try:
                body = json.loads(self.rfile.read(length) or b"{}")
            except ValueError:
                raise RouterError(400, "De body is geen JSON.", "bad_request")
            if path == "/v1/feedback":
                if not isinstance(body, dict):
                    raise RouterError(400, "De body is geen JSON-object.", "bad_request")
                return self.send_json(200, add_feedback(body.get("request_id"), body.get("note")))
            result = route(body)
            self.send_json(200, result, request_id=result["request_id"])
        except RouterError as e:
            self.send_error_json(e.status, str(e), e.code, e.request_id)
        except log_db.LogUnavailable as e:
            self.send_error_json(503, f"The log cannot be used: {e}", "log_unavailable")
        except Exception as e:
            self.send_error_json(500, f"Interne fout: {e}", "internal")


def main():
    port = int(os.environ.get("ROUTER_PORT") or jobs.CONF["router_port"])
    load_tiers()  # refuse to start on a broken table
    server = TailnetServer(("::", port), Handler)
    sys.stderr.write(f"llm-router op poort {port}, tabel {config_path()}\n")
    server.serve_forever()


if __name__ == "__main__":
    main()
