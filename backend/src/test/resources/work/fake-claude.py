#!/usr/bin/env python3
"""A fake `claude` in stream-json mode for the working-session tests (H-041). Never a real session.

usage: fake-claude.py <state-dir> <conversation> act|read <session> new|resume   (the launcher's arguments follow the base)
Reads one user message per line on stdin; a control_request with subtype interrupt aborts the step in progress. The text
of a message holds directives separated by ';':
  tool:<Name>:<argument>   emits an assistant event with one tool_use block
  wait                     blocks until <state>/release exists or an interrupt arrives
  limit:<epoch>            ends the turn with the usage-limit result
  crash                    exits with code 3 at once
  spawn                    starts two `sleep` children (a process tree) and goes on
  trap                     starts a child that ignores SIGTERM and starts a new process every 0.1 s (the kill-tree test)
Anything else is the text of the answer. Context (what Chris said) is kept per session in <state>/ctx-<session>.json, so
a resumed session remembers; `recall` answers with the first thing it was told.
"""
import json, os, queue, subprocess, sys, threading, time

state, conv, mode, session, how = sys.argv[1:6]
os.makedirs(state, exist_ok=True)
with open(os.path.join(state, "starts"), "a") as f:
    f.write(json.dumps({"pid": os.getpid(), "conv": conv, "mode": mode, "session": session, "how": how}) + "\n")
ctx_file = os.path.join(state, "ctx-" + session + ".json")
ctx = json.load(open(ctx_file)) if how == "resume" and os.path.exists(ctx_file) else []
inbox = queue.Queue()
children = []


def out(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


def reader():
    for line in sys.stdin:
        try:
            inbox.put(json.loads(line))
        except ValueError:
            pass
    inbox.put(None)


threading.Thread(target=reader, daemon=True).start()
out({"type": "system", "subtype": "init", "session_id": session})
release = os.path.join(state, "release")


def result(text, error=False, subtype="success"):
    out({"type": "result", "subtype": subtype, "is_error": error, "result": text, "session_id": session})


pending = []
while True:
    msg = pending.pop(0) if pending else inbox.get()
    if msg is None:
        break
    if msg.get("type") == "control_request":
        continue
    text = msg["message"]["content"]
    ctx.append(text)
    json.dump(ctx, open(ctx_file, "w"))
    answer = []
    interrupted = False
    for part in text.split(";"):
        part = part.strip()
        if part.startswith("tool:"):
            _, name, arg = part.split(":", 2)
            key = "command" if name == "Bash" else "file_path"
            out({"type": "assistant", "message": {"content": [{"type": "tool_use", "name": name, "input": {key: arg}}]}})
        elif part == "wait":
            while not os.path.exists(release) and not interrupted:
                try:
                    m = inbox.get(timeout=0.05)
                except queue.Empty:
                    continue
                if m is None:
                    sys.exit(0)
                if m.get("type") == "control_request" and m["request"]["subtype"] == "interrupt":
                    interrupted = True
                    pending.clear()
                elif m.get("type") == "user":
                    pending.append(m)
        elif part.startswith("limit:"):
            result("Claude AI usage limit reached|" + part.split(":", 1)[1], True, "error_during_execution")
            interrupted = None
            break
        elif part == "crash":
            os._exit(3)
        elif part == "spawn":
            children += [subprocess.Popen(["sleep", "300"]), subprocess.Popen(["sleep", "300"])]
        elif part == "trap":
            subprocess.Popen(["sh", "-c", "trap '' TERM; while true; do sleep 0.1; done"])
        elif part == "recall":
            answer.append("first=" + ctx[0])
        elif part:
            answer.append(part)
        if interrupted:
            break
    if interrupted is None:
        continue
    if interrupted:
        result("interrupted", True, "error_during_execution")
    else:
        result("pid=%d %s" % (os.getpid(), " ".join(answer)))
