"""The relay: every new entry of the conversation goes to Discord once, except what Chris saw already."""
import asyncio
import json
import logging
import os
import re

from bot_events import KEEP_ALIVE, events
from bot_text import deliver_entry

log = logging.getLogger("discord-bot")
# The backend sends a keep-alive comment every 10 s; 35 s of silence means the connection is dead (and keeps an open
# page's recovery inside the brief's 35 s too).
IDLE_TIMEOUT = 35
MAX_BACKOFF = 30


class Cursor:
    """The id of the last conversation entry delivered, in a small file. Written after every delivered entry."""
    def __init__(self, path):
        self.path = path

    def load(self):
        try:
            with open(self.path) as f:
                return int(json.load(f)["cursor"])
        except (OSError, ValueError, KeyError, TypeError):
            return None

    def save(self, n):
        tmp = f"{self.path}.tmp"
        with open(tmp, "w") as f:
            json.dump({"cursor": int(n)}, f)
        os.replace(tmp, self.path)


class Relay:
    def __init__(self, api, cursor, sleep=asyncio.sleep, idle_timeout=IDLE_TIMEOUT):
        self._api, self._cursor, self._sleep, self._idle_timeout = api, cursor, sleep, idle_timeout
        self._reported_off = False

    async def run(self, send, stop=lambda: False):
        """Receive conversation entries over the inbox's server-sent events (`GET /api/chat/stream`) and deliver each
        through `send(text, file)`. One connection stays open; nothing asks for entries while it lives. The cursor (id of
        the last entry delivered) is sent as Last-Event-ID, so after a reconnect or restart every entry arrives once.
        A failed or ended connection is retried after 1, 2, 4 ... s, at most 30 s; a connection that sends nothing
        (not even the keep-alive comment) for `idle_timeout` s is dropped and replaced."""
        failures = 0
        while not stop():
            got = False
            try:
                after = await asyncio.to_thread(self._cursor.load)
                status, lines = await asyncio.to_thread(self._api.stream, after)
                if status == 200:
                    got = await self._consume(send, lines)
                elif not self._reported_off:
                    log.warning("conversation not readable (%s): %s", status, (lines or {}).get("error"))
                    self._reported_off = True
            except asyncio.TimeoutError:
                log.warning("stream silent for %s s; reconnecting", self._idle_timeout)
            except Exception as ex:  # noqa: BLE001  the loop must survive anything; the next connect retries
                log.warning("stream failed (%s); reconnecting", type(ex).__name__)
            failures = 0 if got else failures + 1
            await self._sleep(backoff_delay(failures))

    async def _consume(self, send, lines):
        """Handle one connection until it ends or dies. Returns True once the server has answered with an event."""
        got = False
        async for event, data in events(lines, self._idle_timeout):
            if event == KEEP_ALIVE:
                continue
            got = True
            try:
                body = json.loads(data)
            except ValueError:
                log.warning("unreadable %s event on the stream", event)
                continue
            if event == "state":
                await self._start(body)
            elif event == "entry":
                await self._deliver(send, body)
            elif event == "error":
                log.warning("conversation not readable: %s", body.get("error"))
                return got
        return got

    async def _start(self, state):
        if await asyncio.to_thread(self._cursor.load) is None:
            # First start: the history is not replayed; start after the newest entry.
            await asyncio.to_thread(self._cursor.save, int(state.get("last", 0)))
            log.info("first start: cursor at %s", state.get("last", 0))
        self._reported_off = False

    async def _deliver(self, send, entry):
        """Relay one entry and move the cursor after it. Raises when Discord refuses it: the cursor stays, so the
        stream is reopened from the last entry delivered."""
        if not (own_echo(entry) or shown_in_kitt(entry) or is_progress(entry)):
            await deliver_entry(send, *render(entry))
        await asyncio.to_thread(self._cursor.save, entry["id"])


def own_echo(e):
    """Entries the bot's own commands wrote: Chris just saw the answer to those where he typed them."""
    return e["client"] == "discord" and (e["kind"] in ("message", "question", "approval", "approval_request")
                                         or (e["kind"] == "answer" and e.get("ref") == "ask"))


def shown_in_kitt(e):
    """An announcement (or greeting) the inbox delivered to an open kitt tab (H-035): ref `announce:<id>:kitt`.
    Kitt showed it, so Discord does not get it as well. One delivered to Discord (`:discord`) is posted."""
    return e.get("client") == "announcer" and (e.get("ref") or "").endswith(":kitt")


def is_progress(e):
    """One tool call of kitt's working session (H-041), ref `progress`: Discord gets the answer and results, not the steps."""
    return bool(e.get("progress")) or (e.get("ref") or "") == "progress"


def render(e):
    """(head, text, foot). The foot of a question holds the mark that bot_core finds back in a reply to it."""
    head = f"**{e['kind'].replace('_', ' ').capitalize()}** · {e['time'][:16].replace('T', ' ')} UTC"
    foot = ["<" + e["link"] + ">"] if e.get("link") else []
    m = re.fullmatch(r"task:(\d+)", e.get("ref") or "")
    if m and e["kind"] in ("question", "answer"):
        foot.append(f"(task {m.group(1)}) reply to this message to answer")
    return head, e["text"], "\n".join(foot)


def backoff_delay(failures):
    """Seconds to wait before the next connect: 1 s after a connection that worked, then 1, 2, 4, 8, 16, 30 s."""
    return min(MAX_BACKOFF, 2 ** max(0, failures - 1))
