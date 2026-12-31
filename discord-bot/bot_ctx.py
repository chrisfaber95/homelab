"""What the bot knows of one incoming event, without any Discord import: bot_run.py fills it in, a test uses a fake."""


def in_place(home_channel_id, channel_id, is_dm):
    """Is this the bot's one place? Without a configured channel that is the DM with the owner; with one
    (DISCORD_CHANNEL_ID) it is that server channel and nothing else, so the DM is then ignored too."""
    return channel_id == home_channel_id if home_channel_id else bool(is_dm)


class Ctx:
    """One incoming event. user_id, in_place and where are set by the Discord layer. `working()` shows that a slow answer
    is coming (defer or typing); `send()` delivers text, optional buttons and an optional (filename, bytes) file."""
    user_id = None
    in_place = False
    where = "?"

    async def working(self): ...
    async def send(self, text, buttons=None, file=None): ...


class Button:
    def __init__(self, label, cid, style="primary"):
        self.label, self.cid, self.style = label, cid, style
