"""The Discord bot (H-016) against a fake Discord layer (discord_box.py): no discord.py, no network. Its relay is in
test_discord_relay.py."""
import os
import re
import unittest

from discord_box import FAKE_TOKEN, OWNER, ROOT, BotTest, FakeCtx, core

from bot_scrub import REMOVED, SECRET_RE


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
