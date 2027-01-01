"""Approving a draft brief, in two steps: nothing is approved until the Confirm button is pressed."""
import asyncio

from bot_ctx import Button
from bot_failure import failure

CONFIRM = "cf"  # the kind of the Confirm button


class Approvals:
    def __init__(self, api, buttons):
        self._api, self._buttons = api, buttons

    async def ask(self, ctx, brief, mode):
        """`mode`: build or without-me."""
        status, body = await asyncio.to_thread(self._api.action, "approve", brief=brief, mode=mode)
        if status != 200:
            return await ctx.send(failure(status, body))
        what = "Approve & build without me" if mode == "without-me" else "Approve & build"
        minutes = max(1, body["expires_in"] // 60)
        cid = self._buttons.hold(CONFIRM, {"token": body["confirm"], "brief": brief, "what": what}, body["expires_in"])
        await ctx.send(f"{what}: {brief} ({body['title']}). Press Confirm within {minutes} min to start it; "
                       "after that this expires and nothing starts.", [Button("Confirm", cid, "danger")])

    async def confirm(self, ctx, data):
        """`data`: what ask() put behind the button."""
        status, body = await asyncio.to_thread(self._api.action, "confirm", confirm=data["token"])
        if status != 200:
            return await ctx.send(failure(status, body))
        await ctx.send(f"{data['what']} confirmed for {data['brief']}: build #{body['task']} started: {body['url']}")
