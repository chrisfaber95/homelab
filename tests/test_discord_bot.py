"""The Discord bot (H-016) against a fake Discord layer: no discord.py, no network. The fake `Ctx` records what the
bot sends; the fake API records what it asked the inbox and search to do."""
import asyncio
import json
import os
import re
import sys
import tempfile
import time
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "discord-bot"))
sys.path.insert(0, os.path.join(ROOT, "bin"))

import bot_core as core  # noqa: E402
from bot_scrub import REMOVED, SECRET_RE  # noqa: E402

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


class OwnerOnly(BotTest):
    async def test_other_account_and_other_place_do_nothing_and_are_logged(self):
        for ctx in (FakeCtx(user=1), FakeCtx(dm=False), FakeCtx(user=1, dm=False)):
            with self.assertLogs("discord-bot", "WARNING") as logs:
                await self.bot.on_message(ctx, "what is the port?")
                await self.bot.on_message(ctx, "!task auto do it")
                await self.bot.on_command(ctx, "status")
                await self.bot.on_button(ctx, "ab:H-016")
            self.assertEqual(ctx.sent, [])
            self.assertEqual(len(logs.records), 4)
        self.assertEqual(self.api.calls, [])
        self.assertEqual(self.api.appended, [])

    def test_the_place_is_the_dm_or_only_the_configured_channel(self):
        self.assertTrue(core.in_place(None, 5, True))        # no channel configured: the DM
        self.assertFalse(core.in_place(None, 9, False))      # ... and no server channel
        self.assertTrue(core.in_place(9, 9, False))          # channel configured: that channel
        self.assertFalse(core.in_place(9, 8, False))         # ... not another one
        self.assertFalse(core.in_place(9, 5, True))          # ... and not the DM any more

    async def test_log_has_who_and_where_but_not_the_content(self):
        with self.assertLogs("discord-bot", "WARNING") as logs:
            await self.bot.on_message(FakeCtx(user=77, dm=False), "secret plan")
        self.assertIn("77", logs.output[0])
        self.assertNotIn("secret plan", logs.output[0])


class Questions(BotTest):
    async def test_plain_message_is_answered_from_search_with_citation_and_task_button(self):
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "which port does the inbox use?")
        self.assertIn(("ask", "which port does the inbox use?"), self.api.calls)
        self.assertIn("It is on port 8105.", ctx.texts)
        self.assertIn("[1] homelab/docs/inbox.md (Ports) <https://x/y>", ctx.texts)
        self.assertEqual([b.label for b in ctx.sent[-1]["buttons"]], ["Make this a task"])
        self.assertEqual(self.api.did("task"), [])  # a question never starts a task by itself
        self.assertEqual(ctx.worked, 1)

    async def test_a_home_command_is_answered_by_the_inbox_and_not_searched(self):
        self.api.replies["message"] = (200, {"handled": True, "reply": "Turned Desk lamp off.", "home_off": False})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "desk lamp off")
        self.assertIn(("message", {"text": "desk lamp off"}), self.api.calls)
        self.assertIn("Turned Desk lamp off.", ctx.texts)
        self.assertNotIn("ask", [c[0] for c in self.api.calls])
        self.assertEqual(ctx.sent[-1]["buttons"], [])

    async def test_a_message_that_is_not_a_home_command_is_searched(self):
        self.api.replies["message"] = (200, {"handled": False, "reply": "", "home_off": False})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "why did the lights brief get parked?")
        self.assertIn("It is on port 8105.", ctx.texts)

    async def test_with_the_local_model_down_the_notice_comes_first_and_the_search_still_answers(self):
        self.api.replies["message"] = (200, {"handled": False, "reply": "Home commands are off for now: x", "home_off": True})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "lights on")
        self.assertTrue(ctx.sent[0]["text"].startswith("Home commands are off for now"))
        self.assertIn("It is on port 8105.", ctx.texts)

    async def test_nothing_found_says_so_and_still_offers_the_task_button(self):
        self.api.search = (200, {"found": False, "answer": "x", "citations": []})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "unknown thing?")
        self.assertIn("Nothing relevant found", ctx.texts)
        self.assertEqual(len(ctx.sent[-1]["buttons"]), 1)

    async def test_search_down_says_so(self):
        self.api.search = (0, {"error": "not reachable"})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "hello?")
        self.assertIn("could not answer", ctx.texts)

    async def test_button_turns_the_message_into_an_auto_task_once(self):
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "please fix the thing")
        cid = ctx.sent[-1]["buttons"][0].cid
        press = FakeCtx()
        await self.bot.on_button(press, cid)
        self.assertEqual(self.api.did("task"), [{"repo": "auto", "text": "please fix the thing"}])
        self.assertIn("Task #7", press.texts)
        again = FakeCtx()
        await self.bot.on_button(again, cid)
        self.assertEqual(len(self.api.did("task")), 1)
        self.assertIn("expired", again.texts)

    async def test_task_button_expires(self):
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "later")
        self.now += core.TASK_BUTTON_TTL + 1
        press = FakeCtx()
        await self.bot.on_button(press, ctx.sent[-1]["buttons"][0].cid)
        self.assertEqual(self.api.did("task"), [])

    async def test_answer_is_scrubbed(self):
        self.api.search = (200, {"found": True, "answer": f"the key is {FAKE_TOKEN}", "citations": []})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "key?")
        self.assertNotIn(FAKE_TOKEN, ctx.texts)
        self.assertIn(REMOVED, ctx.texts)

    async def test_approve_in_free_text_starts_nothing(self):
        ctx = FakeCtx()
        for text in ("approve H-016", "Approve & build H-016", "yes, build it without me"):
            await self.bot.on_message(ctx, text)
        self.assertEqual(self.api.did("approve") + self.api.did("confirm") + self.api.did("task"), [])


class Commands(BotTest):
    async def test_task_command(self):
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!task homelab add a thing")
        self.assertEqual(self.api.did("task"), [{"repo": "homelab", "text": "add a thing"}])
        self.assertIn("http://h/task/7", ctx.texts)
        ctx = FakeCtx()
        await self.bot.on_command(ctx, "task", "auto")
        self.assertIn("Usage", ctx.texts)

    async def test_daily_cap_is_told_clearly(self):
        self.api.replies["task"] = (429, {"error": "daily limit reached: 10 task(s) per day may start from Discord; "
                                                   "nothing was started"})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!task auto more")
        self.assertIn("Daily limit reached", ctx.texts)
        self.assertIn("nothing was started", ctx.texts)

    async def test_status_jobs_run(self):
        self.api.replies["state"] = (200, {"tasks": [{"id": 3, "status": "running", "repo": "homelab", "what": "x",
                                                      "source": "page", "url": "http://h/task/3"}]})
        self.api.replies["jobs"] = (200, {"jobs": [{"name": "nightly", "kind": "claude", "when": "03:00",
                                                    "paused": False, "error": None}]})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!status")
        await self.bot.on_message(ctx, "!jobs")
        await self.bot.on_message(ctx, "!run nightly")
        self.assertIn("#3 running [homelab] x <http://h/task/3>", ctx.texts)
        self.assertIn("nightly (claude, 03:00)", ctx.texts)
        self.assertEqual(self.api.did("run_job"), [{"job": "nightly"}])

    async def test_research_command_defaults_to_quick_and_takes_deep(self):
        self.api.replies["research"] = (200, {"run": 5, "mode": "quick", "url": "http://h/research"})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!research what is tailscale serve?")
        await self.bot.on_command(ctx, "research", "deep compare X and Y")
        self.assertEqual(self.api.did("research"), [{"question": "what is tailscale serve?", "mode": "quick"},
                                                    {"question": "compare X and Y", "mode": "deep"}])
        self.assertIn("Research started", ctx.texts)
        self.assertIn("http://h/research", ctx.texts)

    async def test_research_needs_a_question_and_reports_refusals(self):
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!research deep")
        self.assertIn("Usage: `!research", ctx.texts)
        self.assertEqual(self.api.did("research"), [])
        self.api.replies["research"] = (429, {"error": "daily limit reached: 10 Claude runs today"})
        await self.bot.on_message(ctx, "!research why?")
        self.assertIn("Daily limit reached", ctx.texts)

    async def test_research_from_a_stranger_does_nothing(self):
        await self.bot.on_message(FakeCtx(user=1), "!research why?")
        self.assertEqual(self.api.did("research"), [])

    async def test_inbox_down(self):
        self.api.replies["state"] = (0, {"error": "x"})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!status")
        self.assertIn("not reachable", ctx.texts)

    async def test_reply_to_a_question_continues_the_task(self):
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "use postgres", reply_to_text="**Question**\nWhich db?\n(task 12) reply")
        self.assertEqual(self.api.did("answer"), [{"task": 12, "text": "use postgres"}])
        self.assertEqual([c for c in self.api.calls if c[0] == "ask"], [])  # not a search question

    async def test_reply_to_a_task_that_is_not_waiting(self):
        self.api.replies["answer"] = (409, {"error": "x"})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "late", reply_to_text="(task 5)")
        self.assertIn("not waiting", ctx.texts)


class Approvals(BotTest):
    def setUp(self):
        super().setUp()
        self.api.replies["approve"] = (200, {"confirm": "tok123", "brief": "H-016", "mode": "build",
                                             "title": "Chat", "expires_in": 300})
        self.api.replies["confirm"] = (200, {"task": 9, "url": "http://h/task/9"})

    async def test_command_needs_confirm_and_confirm_starts_the_build(self):
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!approve H-016 without-me")
        self.assertEqual(self.api.did("approve"), [{"brief": "H-016", "mode": "without-me"}])
        self.assertEqual(self.api.did("confirm"), [])
        self.assertIn("5 min", ctx.texts)
        press = FakeCtx()
        await self.bot.on_button(press, ctx.sent[-1]["buttons"][0].cid)
        self.assertEqual(self.api.did("confirm"), [{"confirm": "tok123"}])
        self.assertIn("build #9", press.texts)

    async def test_confirm_expires_and_is_single_use(self):
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!approve H-016")
        cid = ctx.sent[-1]["buttons"][0].cid
        self.now += 301
        late = FakeCtx()
        await self.bot.on_button(late, cid)
        self.assertEqual(self.api.did("confirm"), [])
        self.assertIn("expired", late.texts)
        await self.bot.on_message(ctx, "!approve H-016")
        cid = ctx.sent[-1]["buttons"][0].cid
        await self.bot.on_button(FakeCtx(), cid)
        await self.bot.on_button(FakeCtx(), cid)
        self.assertEqual(len(self.api.did("confirm")), 1)

    async def test_a_question_is_answered_by_claude_with_the_conversation_and_not_by_the_search(self):
        self.api.replies["ask_claude"] = (200, {"answered": True, "answer": "The other one is on port 8121."})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "and the other one?")
        self.assertIn("The other one is on port 8121.", ctx.texts)
        self.assertEqual([c for c in self.api.calls if c[0] == "ask"], [])

    async def test_a_message_handed_to_the_working_session_is_answered_by_the_relay_not_here(self):
        self.api.replies["ask_claude"] = (200, {"answered": True, "handed": True, "queued": False})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "check the PR")
        self.assertEqual(ctx.sent, [])
        self.assertEqual([c for c in self.api.calls if c[0] == "ask"], [])

    async def test_a_message_while_a_run_is_busy_says_it_is_queued_and_waits_for_the_answer(self):
        self.api.replies["ask_claude"] = (200, {"answered": True, "handed": True, "queued": True})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "and then the logs")
        self.assertEqual(len(ctx.sent), 1)
        self.assertIn("queued", ctx.sent[0]["text"])
        self.assertEqual([c for c in self.api.calls if c[0] == "ask"], [])

    async def test_discord_has_no_interrupt(self):
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!interrupt")
        self.assertIn("Unknown command", ctx.texts)
        self.assertNotIn("interrupt", [c[0] for c in self.api.calls])
        self.assertNotIn("interrupt", core.HELP.lower())

    async def test_the_box_answer_stored_for_discord_is_not_relayed_back(self):
        echo = {"client": "discord", "kind": "answer", "ref": "ask"}
        self.assertTrue(self.bot.own_echo(echo))
        self.assertFalse(self.bot.own_echo({"client": "discord", "kind": "answer", "ref": "task:3"}))

    async def test_new_starts_a_fresh_conversation(self):
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!new")
        self.assertEqual(self.api.did("new_conversation"), [{}])
        self.assertIn("fresh conversation", ctx.texts)
        self.api.replies["new_conversation"] = (403, {"error": "refused: no permission 'write'"})
        denied = FakeCtx()
        await self.bot.on_message(denied, "!new")
        self.assertNotIn("fresh conversation", denied.texts)

    async def test_stop_stops_the_idea_run(self):
        self.api.replies["idea_stop"] = (200, {"stopped": True, "say": "The idea run is stopped. No result will come from it."})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!stop")
        self.assertEqual(self.api.did("idea_stop"), [{}])
        self.assertIn("The idea run is stopped. No result will come from it.", ctx.texts)
        self.api.replies["idea_stop"] = (403, {"error": "refused: no permission 'write'"})
        denied = FakeCtx()
        await self.bot.on_message(denied, "!stop")
        self.assertNotIn("stopped", " ".join(denied.texts))

    async def test_drafts_have_both_buttons_and_each_asks_for_confirm(self):
        self.api.replies["drafts"] = (200, {"briefs": [{"id": "H-016", "title": "Chat"}]})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!drafts")
        labels = [b.label for b in ctx.sent[0]["buttons"]]
        self.assertEqual(labels, ["Approve & build", "Approve & build without me"])
        await self.bot.on_button(FakeCtx(), ctx.sent[0]["buttons"][1].cid)
        self.assertEqual(self.api.did("approve"), [{"brief": "H-016", "mode": "without-me"}])
        self.assertEqual(self.api.did("confirm"), [])

    async def test_approvals_off_is_told(self):
        self.api.replies["approve"] = (403, {"error": "refused: approvals from Discord are off"})
        ctx = FakeCtx()
        await self.bot.on_button(ctx, "ab:H-016")
        self.assertIn("switched off", ctx.texts)
        self.assertEqual(self.api.did("confirm"), [])

    async def test_cap_at_confirm_is_told(self):
        self.api.replies["confirm"] = (409, {"error": "daily limit reached: 10 task(s)"})
        ctx = FakeCtx()
        await self.bot.on_message(ctx, "!approve H-016")
        press = FakeCtx()
        await self.bot.on_button(press, ctx.sent[-1]["buttons"][0].cid)
        self.assertIn("daily limit reached", press.texts)


class Splitting(unittest.TestCase):
    def test_parts_are_complete_and_within_the_limit(self):
        text = "\n\n".join(f"paragraph {i} " + "word " * 120 for i in range(12))
        parts = core.split_text(text)
        self.assertTrue(all(len(p) <= core.LIMIT for p in parts))
        self.assertEqual("".join(parts), text)
        long_word = "x" * 5000
        self.assertEqual("".join(core.split_text(long_word)), long_word)


class FakeStream:
    """The inbox's `GET /api/chat/stream`: a state event, entries above the resume id, then pushed entries. Lines
    are the wire format. `entries()` counts any request for entries (the old polling call)."""
    def __init__(self):
        self.data, self.conns, self.opened, self.entry_requests, self.status = [], [], [], 0, 200

    def entries(self, after, limit=200):
        self.entry_requests += 1
        return 200, {"entries": [], "next": after}

    def stream(self, after):
        self.opened.append(after)
        if self.status != 200:
            return self.status, {"error": "refused"}
        q = asyncio.Queue()
        last = self.data[-1]["id"] if self.data else 0
        q.put_nowait(self.state(last))
        if after is not None:
            for e in self.data:
                if e["id"] > after:
                    q.put_nowait(self.wire(e))
        self.conns.append(q)
        return 200, self.lines(q)

    @staticmethod
    def state(last):
        return [f"event: state\n", f"data: {json.dumps({'last': last, 'delivering': True})}\n", "\n"]

    @staticmethod
    def wire(e):
        return [f"id: {e['id']}\n", "event: entry\n", f"data: {json.dumps(e)}\n", "\n"]

    @staticmethod
    async def lines(q):
        while True:
            item = await q.get()
            if item is None:  # the connection drops
                return
            for line in item:
                yield line

    def push(self, e):
        self.data.append(e)
        for q in self.conns:
            q.put_nowait(self.wire(e))

    def keep_alive(self):
        for q in self.conns:
            q.put_nowait([":keep-alive\n", "\n"])

    def drop(self):
        for q in self.conns:
            q.put_nowait(None)
        self.conns = []


class Relay(BotTest):
    def setUp(self):
        super().setUp()
        self.out, self.delays, self.stop = [], [], False
        self.srv = FakeStream()
        self.api = self.srv

        async def send(text, file=None):
            self.out.append((text, file))
        self.send = send
        self.bot = self.make_bot(self.cursor)

    def make_bot(self, cursor, idle=35):
        async def sleep(d):
            self.delays.append(d)
            await asyncio.sleep(0)
        return core.Bot(self.srv, OWNER, cursor, clock=lambda: self.now, sleep=sleep, idle_timeout=idle)

    async def run_until(self, cond, bot=None, timeout=2.0):
        task = asyncio.ensure_future((bot or self.bot).run_stream(self.send, stop=lambda: self.stop))
        try:
            async with asyncio.timeout(timeout):
                while not cond():
                    await asyncio.sleep(0.01)
        finally:
            self.stop = True
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
            self.stop = False

    def texts(self):
        return [t.split("\n")[1] for t, _ in self.out]

    async def test_first_start_skips_history_then_new_entries_arrive_once(self):
        self.srv.data = [entry(1), entry(2)]
        task = asyncio.ensure_future(self.bot.run_stream(self.send, stop=lambda: self.stop))
        await asyncio.sleep(0.05)
        self.assertEqual(self.out, [])
        self.assertEqual(self.cursor.load(), 2)
        self.srv.push(entry(3, "build done", link="http://h/task/3"))
        await asyncio.sleep(0.05)
        self.stop = True
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        self.assertEqual(len(self.out), 1)
        self.assertIn("<http://h/task/3>", self.out[0][0])
        self.assertEqual(self.cursor.load(), 3)
        self.assertEqual(self.srv.opened, [None])

    async def test_no_entry_requests_while_connected(self):
        self.cursor.save(0)
        task = asyncio.ensure_future(self.bot.run_stream(self.send, stop=lambda: self.stop))
        for i in range(1, 6):
            await asyncio.sleep(0.02)
            self.srv.push(entry(i, f"n{i}"))
            self.srv.keep_alive()
        await asyncio.sleep(0.05)
        self.stop = True
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        self.assertEqual(self.texts(), [f"n{i}" for i in range(1, 6)])
        self.assertEqual(len(self.srv.opened), 1)  # one connection, no repeated requests
        self.assertEqual(self.srv.entry_requests, 0)
        self.assertEqual(self.delays, [])

    async def test_an_entry_is_delivered_within_2_seconds(self):
        self.cursor.save(0)
        task = asyncio.ensure_future(self.bot.run_stream(self.send, stop=lambda: self.stop))
        await asyncio.sleep(0.05)
        t0 = time.monotonic()
        self.srv.push(entry(1, "now"))
        while not self.out:
            await asyncio.sleep(0.005)
            self.assertLess(time.monotonic() - t0, 2)
        self.stop = True
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        self.assertLess(time.monotonic() - t0, 2)

    async def test_exactly_once_across_a_reconnect(self):
        self.cursor.save(0)
        self.srv.data = [entry(1, "a")]
        task = asyncio.ensure_future(self.bot.run_stream(self.send, stop=lambda: self.stop))
        await asyncio.sleep(0.05)
        self.srv.drop()
        self.srv.data.append(entry(2, "b"))  # written while disconnected
        await asyncio.sleep(0.05)
        self.srv.push(entry(3, "c"))
        await asyncio.sleep(0.05)
        self.stop = True
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        self.assertEqual(self.texts(), ["a", "b", "c"])
        self.assertEqual(self.srv.opened, [0, 1])
        self.assertEqual(self.cursor.load(), 3)

    async def test_exactly_once_across_a_restart(self):
        self.srv.data = [entry(1, "a")]
        await self.run_until(lambda: self.cursor.load() == 1)  # first start: cursor at the newest, nothing relayed
        self.srv.push(entry(2, "b"))
        await self.run_until(lambda: self.cursor.load() == 2)  # delivered; the bot stops (a restart)
        self.srv.data += [entry(3, "c"), entry(4, "d")]  # written while it is down
        bot2 = self.make_bot(core.Cursor(self.cursor.path))
        await self.run_until(lambda: len(self.out) == 3, bot=bot2)
        self.assertEqual(self.texts(), ["b", "c", "d"])
        self.assertEqual(self.srv.opened[-1], 2)

    async def test_failed_delivery_reconnects_from_the_last_delivered_entry(self):
        self.cursor.save(0)
        self.srv.data = [entry(1, "a"), entry(2, "b")]
        fail = {"on": True}

        async def flaky(text, file=None):
            if fail["on"] and text.split("\n")[1] == "b":
                fail["on"] = False
                raise RuntimeError("discord down")
            self.out.append((text, file))
        self.send = flaky
        with self.assertLogs("discord-bot", "WARNING"):
            await self.run_until(lambda: len(self.out) == 2)
        self.assertEqual(self.texts(), ["a", "b"])

    async def test_backoff_grows_to_30_seconds_and_resets(self):
        self.assertEqual([core.backoff_delay(n) for n in range(1, 9)], [1, 2, 4, 8, 16, 30, 30, 30])
        self.cursor.save(0)
        self.srv.status = 0
        with self.assertLogs("discord-bot", "WARNING"):
            await self.run_until(lambda: len(self.delays) >= 8)
        self.assertEqual(self.delays[:8], [1, 2, 4, 8, 16, 30, 30, 30])

    async def test_backoff_starts_over_after_a_connection_that_worked(self):
        self.cursor.save(0)
        self.srv.status = 0
        task = asyncio.ensure_future(self.bot.run_stream(self.send, stop=lambda: self.stop))
        while len(self.delays) < 4:
            await asyncio.sleep(0.01)
        self.srv.status = 200
        while not self.srv.conns:
            await asyncio.sleep(0.01)
        self.delays.clear()
        self.srv.drop()
        while not self.delays:
            await asyncio.sleep(0.01)
        self.stop = True
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        self.assertEqual(self.delays[0], 1)

    async def test_a_silent_connection_is_noticed_and_replaced(self):
        self.cursor.save(0)
        bot = self.make_bot(self.cursor, idle=0.1)
        with self.assertLogs("discord-bot", "WARNING") as logs:
            await self.run_until(lambda: len(self.srv.opened) >= 2, bot=bot)
        self.assertTrue(any("silent" in m for m in logs.output))
        self.assertEqual(self.srv.opened, [0, 0])

    async def test_keep_alives_keep_a_quiet_connection(self):
        self.cursor.save(0)
        bot = self.make_bot(self.cursor, idle=0.2)
        task = asyncio.ensure_future(bot.run_stream(self.send, stop=lambda: self.stop))
        for _ in range(8):
            await asyncio.sleep(0.05)
            self.srv.keep_alive()
        self.stop = True
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        self.assertEqual(len(self.srv.opened), 1)

    async def test_long_entry_is_split_complete_and_very_long_is_an_attachment(self):
        self.cursor.save(0)
        body = "\n".join(f"line {i} " + "x" * 50 for i in range(60))  # ~3.5k characters
        self.srv.data = [entry(1, body, link="http://h/task/1")]
        await self.run_until(lambda: self.cursor.load() == 1)
        self.assertGreater(len(self.out), 1)
        self.assertIn(body, "".join(t for t, _ in self.out))
        self.assertTrue(self.out[-1][0].rstrip().endswith("<http://h/task/1>"))
        self.out.clear()
        huge = "y" * 30000
        self.srv.data.append(entry(2, huge, link="http://h/task/2"))
        await self.run_until(lambda: self.cursor.load() == 2)
        (text, file), = self.out
        self.assertEqual(file[1].decode(), huge)
        self.assertIn("<http://h/task/2>", text)
        self.assertLessEqual(len(text), core.LIMIT)

    async def test_questions_carry_the_reply_marker_and_own_echoes_are_skipped(self):
        self.cursor.save(0)
        self.srv.data = [entry(1, "Which db?", kind="question", client="inbox", ref="task:12"),
                         entry(2, "[auto] x", kind="message", client="discord", ref="task:13"),
                         entry(3, "Approved", kind="approval", client="discord"),
                         entry(4, "from the page", kind="message", client="page")]
        await self.run_until(lambda: self.cursor.load() == 4)
        self.assertEqual(len(self.out), 2)
        self.assertEqual(core.TASK_MARK.search(self.out[0][0]).group(1), "12")

    async def test_announcements_kitt_showed_are_not_posted_but_the_others_are(self):
        self.cursor.save(0)
        self.srv.data = [entry(1, "Deploy of homelab succeeded.", kind="notification", client="announcer", ref="announce:a1-1:kitt"),
                         entry(2, "Welcome back. All quiet.", kind="notification", client="announcer", ref="greeting:2026-12-08:kitt"),
                         entry(3, "The deploy of kitt failed.", kind="notification", client="announcer", ref="announce:a2-2:discord",
                               link="https://h/?announcement=a2-2")]
        await self.run_until(lambda: self.cursor.load() == 3)
        (text, _), = self.out
        self.assertIn("The deploy of kitt failed.", text)
        self.assertIn("<https://h/?announcement=a2-2>", text)

    async def test_progress_lines_are_not_posted_but_the_final_answer_and_results_are(self):
        self.cursor.save(0)
        step = entry(2, "Bash: gh pr checks 11", kind="notification", client="kitt", ref="progress")
        marked = dict(entry(3, "Read: README.md", kind="notification", client="kitt"), progress=True)
        self.srv.data = [entry(1, "Looking.", kind="notification", client="kitt", ref="progress"), step, marked,
                         entry(4, "The PR is green.", kind="answer", client="kitt", ref="work"),
                         entry(5, "CI on pixel-quest#11 passed.", kind="notification", client="inbox", ref="result:ci:1")]
        await self.run_until(lambda: self.cursor.load() == 5)
        joined = "\n".join(t for t, _ in self.out)
        self.assertEqual(len(self.out), 2)
        self.assertIn("The PR is green.", joined)
        self.assertIn("CI on pixel-quest#11 passed.", joined)
        self.assertNotIn("Bash:", joined)
        self.assertNotIn("Read:", joined)

    async def test_an_idea_run_result_is_posted_complete_and_split_whatever_the_hour(self):
        # H-038: IdeaDelivery writes the full result as a kitt answer, ref idea:<run>; kitt's announcement filter
        # (client announcer, ref :kitt) does not touch it, and the bot has no quiet hours of its own.
        self.cursor.save(0)
        body = "\n".join(f"{i}. An idea with its reasons " + "x" * 80 for i in range(1, 41))  # over 3k characters
        self.srv.data = [entry(1, body, kind="answer", client="kitt", ref="idea:r1")]
        await self.run_until(lambda: self.cursor.load() == 1)
        self.assertGreater(len(self.out), 1)
        self.assertIn(body, "".join(t for t, _ in self.out))
        self.assertTrue(all(len(t) <= core.LIMIT for t, _ in self.out))

    async def test_relayed_text_is_scrubbed(self):
        self.cursor.save(0)
        self.srv.data = [entry(1, f"leaked {FAKE_TOKEN}")]
        await self.run_until(lambda: self.out)
        self.assertNotIn(FAKE_TOKEN, self.out[0][0])

    async def test_switched_off_inbox_is_waited_out_with_one_log_line(self):
        self.cursor.save(0)
        self.srv.status = 403
        with self.assertLogs("discord-bot", "WARNING") as logs:
            await self.run_until(lambda: len(self.delays) >= 3)
        self.assertEqual(len(logs.output), 1)
        self.assertEqual(self.out, [])


class Filter(unittest.TestCase):
    def test_token_never_in_a_log_line(self):
        import importlib.util
        if importlib.util.find_spec("discord") is None:
            self.skipTest("discord.py is not installed here (it lives in the bot's venv)")
        import logging
        import bot_run as run
        rec = logging.LogRecord("x", logging.INFO, "", 0, "login with MY.DISCORD.TOKEN ok", None, None)
        run.TokenFilter(["MY.DISCORD.TOKEN"]).filter(rec)
        self.assertNotIn("MY.DISCORD.TOKEN", rec.getMessage())


class NoListener(unittest.TestCase):
    def test_no_server_code(self):
        d = os.path.join(ROOT, "discord-bot")
        for f in os.listdir(d):
            if f.endswith(".py"):
                with open(os.path.join(d, f)) as fh:
                    src = fh.read()
                self.assertIsNone(re.search(r"\.listen\(|\.bind\(|HTTPServer|TCPSite|run_app|start_server|web\.Application",
                                            src), f)


if __name__ == "__main__":
    unittest.main()
