"""A plain message: a home command, or a question for Claude or the private search. Never a task by itself: that is the
button under the answer."""
import asyncio

from bot_ctx import Button
from bot_failure import failure
from bot_text import deliver

MAKE_TASK = "mk"  # the kind of the button "Make this a task"
TASK_BUTTON_TTL = 3600


class Questions:
    def __init__(self, api, buttons):
        self._api, self._buttons = api, buttons

    async def ask(self, ctx, text):
        await ctx.working()
        await asyncio.to_thread(self._api.append, "question", text)  # for the thread; the answer matters more
        if await self._home_command(ctx, text) or await self._claude(ctx, text):
            return
        status, body = await asyncio.to_thread(self._api.ask, text)
        await deliver(ctx, search_answer(status, body), [self._task_button(text)], title="Answer")

    async def answer(self, ctx, task, text):
        """A reply to a question that Claude asked about a task."""
        await ctx.working()
        status, body = await asyncio.to_thread(self._api.action, "answer", task=task, text=text)
        if status == 200:
            return await ctx.send(f"Sent as your answer to task {task}: {body['url']}")
        await ctx.send(failure(status, body) if status != 409 else f"Task {task} is not waiting for an answer.")

    async def make_task(self, ctx, cid, text):
        """The button: `text` is the message it stood under."""
        status, body = await asyncio.to_thread(self._api.action, "task", repo="auto", text=text)
        if status != 200:
            self._buttons.hold_again(cid, text, TASK_BUTTON_TTL)
            return await ctx.send(failure(status, body))
        await ctx.send(f"Task #{body['task']} started on auto: {body['url']}")

    async def _home_command(self, ctx, text):
        """The local model reads it first (H-019): a home command is done and answered by the inbox, which also writes
        the reply to the conversation. True when that settles it."""
        status, body = await asyncio.to_thread(self._api.action, "message", text=text)
        if status == 200 and body.get("handled"):
            await deliver(ctx, body["reply"], [], title="Home")
            return True
        if status == 200 and body.get("home_off"):
            await ctx.send(body["reply"])
        return False

    async def _claude(self, ctx, text):
        """Claude answers with the whole shared conversation (kitt's messages too). False when it gives no answer."""
        status, body = await asyncio.to_thread(self._api.ask_claude, text)
        if status != 200 or not body.get("answered"):
            return False
        if not body.get("handed"):
            await deliver(ctx, body["answer"], [self._task_button(text)], title="Answer")
        elif body.get("queued"):
            # kitt's working session has the message (H-041). Its final answer comes back through the relay; while a run
            # is busy the message waits until that run is done. No interrupt from here.
            await ctx.send("Kitt is busy with a run. Your message is queued and answered when that run is done.")
        return True

    def _task_button(self, text):
        return Button("Make this a task", self._buttons.hold(MAKE_TASK, text, TASK_BUTTON_TTL))


def search_answer(status, body):
    if status != 200:
        return f"The search could not answer: {(body or {}).get('error', status)}."
    if not body.get("found"):
        return "Nothing relevant found in your private search for that question."
    cites = "\n".join(f"[{c['n']}] {c['path']} ({c['location']})" + (f" <{c['link']}>" if c.get("link") else "")
                      for c in body.get("citations", []))
    return f"{body['answer']}\n\n**Sources**\n{cites}" if cites else body["answer"]
