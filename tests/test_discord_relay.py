"""The Discord bot's relay (H-016, H-031): entries of the conversation arrive once, over one open stream. The stream and
Discord are fakes."""
import asyncio
import json
import time
import unittest

from discord_box import FAKE_TOKEN, OWNER, BotTest, core, entry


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


if __name__ == "__main__":
    unittest.main()
