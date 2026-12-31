"""The bot's behaviour, without any Discord import: the owner-only check, and which part handles a message, command or
button. bot_run.py connects it to discord.py; the tests connect it to a fake.

The bot keeps no history: only a cursor file (the last conversation entry delivered) and a few short-lived buttons in
memory."""
import logging
import re

from bot_approval import CONFIRM, Approvals
from bot_buttons import PendingButtons
from bot_commands import APPROVE, APPROVE_ALONE, HELP, all_commands
from bot_questions import MAKE_TASK, Questions

log = logging.getLogger("discord-bot")
TASK_MARK = re.compile(r"\(task (\d+)\)")


class Bot:
    def __init__(self, api, owner_id, clock):
        self._owner_id = int(owner_id)
        self._buttons = PendingButtons(clock)
        self._questions, self._approvals = Questions(api, self._buttons), Approvals(api, self._buttons)
        self._commands = all_commands(api, self._approvals)

    async def on_message(self, ctx, text, reply_to_text=None):
        if not self._guard(ctx, "message"):
            return
        text = (text or "").strip()
        if not text:
            return
        if text.startswith("!"):
            name, _, args = text[1:].partition(" ")
            await self._command(ctx, name.lower(), args.strip())
        elif reply_to_text and (m := TASK_MARK.search(reply_to_text)):
            await self._questions.answer(ctx, int(m.group(1)), text)
        else:
            await self._questions.ask(ctx, text)

    async def on_command(self, ctx, name, args=""):
        if self._guard(ctx, f"command {name}"):
            await self._command(ctx, name, args)

    async def on_button(self, ctx, cid):
        kind, _, brief = cid.partition(":")
        if not self._guard(ctx, f"button {kind}"):
            return
        await ctx.working()
        if kind in (APPROVE, APPROVE_ALONE):
            return await self._approvals.ask(ctx, brief, "build" if kind == APPROVE else "without-me")
        if kind not in (MAKE_TASK, CONFIRM):
            return await ctx.send("That button is not known any more.")
        data = self._buttons.take(cid)
        if data is None:
            return await ctx.send("This button has expired. " + (
                "Nothing was approved; ask again." if kind == CONFIRM else "Send the message again to get a new one."))
        if kind == MAKE_TASK:
            await self._questions.make_task(ctx, cid, data)
        else:
            await self._approvals.confirm(ctx, data)

    def _guard(self, ctx, what):
        """Owner and place (the DM, or the one configured server channel), checked on every message, command and
        button. Anything else does nothing and is logged (who and where, never the content)."""
        if ctx.user_id == self._owner_id and ctx.in_place:
            return True
        log.warning("ignored %s from user %s in %s", what, ctx.user_id, ctx.where)
        return False

    async def _command(self, ctx, name, args):
        if name == "help":
            return await ctx.send(HELP)
        await ctx.working()
        command = self._commands.get(name)
        if command:
            await command.run(ctx, args)
        else:
            await ctx.send(f"Unknown command `{name}`. {HELP}")
