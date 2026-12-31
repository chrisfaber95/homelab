"""The Discord bot's parts and a fake Discord layer: no discord.py, no network. The fake `Ctx` records what the bot
sends; the fake API records what it asked the inbox and search to do."""
import os
import sys
import tempfile
import time
import unittest
from types import SimpleNamespace

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "discord-bot"))

import bot_commands  # noqa: E402
import bot_core  # noqa: E402
import bot_ctx  # noqa: E402
import bot_questions  # noqa: E402
import bot_relay  # noqa: E402
import bot_text  # noqa: E402


class WholeBot(bot_core.Bot):
    """The bot and its relay as one, as bot_run.py runs them."""
    own_echo = staticmethod(bot_relay.own_echo)

    def __init__(self, api, owner_id, cursor, clock=time.monotonic, **relay_options):
        super().__init__(api, owner_id, clock)
        self.run_stream = bot_relay.Relay(api, cursor, **relay_options).run


# The names that the tests use, from the parts they are in.
core = SimpleNamespace(
    Bot=WholeBot, TASK_MARK=bot_core.TASK_MARK, Ctx=bot_ctx.Ctx, in_place=bot_ctx.in_place, HELP=bot_commands.HELP,
    TASK_BUTTON_TTL=bot_questions.TASK_BUTTON_TTL, Cursor=bot_relay.Cursor, backoff_delay=bot_relay.backoff_delay,
    LIMIT=bot_text.LIMIT, split_text=bot_text.split_text)

OWNER = 4242
FAKE_TOKEN = "ghp_" + "a" * 30


class FakeCtx(core.Ctx):
    def __init__(self, user=OWNER, dm=True):
        self.user_id, self.in_place, self.where = user, dm, "a DM" if dm else "channel 9"
        self.sent, self.worked = [], 0

    async def working(self):
        self.worked += 1

    async def send(self, text, buttons=None, file=None):
        self.sent.append({"text": text, "buttons": buttons or [], "file": file})

    @property
    def texts(self):
        return "\n".join(s["text"] for s in self.sent)


class FakeApi:
    """Answers like the inbox door; `replies` maps an action to (status, body)."""
    def __init__(self):
        self.calls, self.replies, self.entries_data, self.appended = [], {}, [], []
        self.search = (200, {"found": True, "answer": "It is on port 8105.", "citations": [
            {"n": 1, "path": "homelab/docs/inbox.md", "location": "Ports", "link": "https://x/y", "cited": True}]})

    def action(self, action, **kw):
        self.calls.append((action, kw))
        return self.replies.get(action, (200, {"task": 7, "url": "http://h/task/7", "tasks": [], "jobs": [],
                                               "briefs": [], "job": kw.get("job")}))

    def ask_claude(self, text):
        self.calls.append(("ask_claude", text))
        return self.replies.get("ask_claude", (200, {"answered": False}))

    def ask(self, q):
        self.calls.append(("ask", q))
        return self.search

    def append(self, kind, text, ref=None):
        self.appended.append((kind, text))
        return 200, {}

    def entries(self, after, limit=200):
        es = [e for e in self.entries_data if e["id"] > after][:limit]
        return 200, {"entries": es, "next": es[-1]["id"] if es else after}

    def did(self, name):
        return [kw for a, kw in self.calls if a == name]


def entry(i, text="hello", kind="notification", client="inbox", link=None, ref=None):
    return {"id": i, "time": "2026-11-14T10:00:00+00:00", "author": "box", "client": client, "kind": kind,
            "text": text, "link": link, "ref": ref}


class BotTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.api = FakeApi()
        self.cursor = core.Cursor(os.path.join(self.tmp.name, "cursor.json"))
        self.now = 1000.0
        self.bot = core.Bot(self.api, OWNER, self.cursor, clock=lambda: self.now)
