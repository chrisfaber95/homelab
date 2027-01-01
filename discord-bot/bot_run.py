"""Connects bot_core.Bot and bot_relay.Relay to Discord (discord.py). Only connects outward: no server, no listening port.
Settings come from the environment (systemd: docs/discord.md); the two tokens come from systemd credentials."""
import io
import logging
import os
import sys
import time

import discord
from discord import app_commands

from bot_client import Api
from bot_core import Bot
from bot_ctx import Ctx, in_place
from bot_relay import Cursor, Relay
from bot_scrub import scrub

log = logging.getLogger("discord-bot")
STYLES = {"primary": discord.ButtonStyle.primary, "danger": discord.ButtonStyle.danger}
NO_MENTIONS = discord.AllowedMentions.none()


def is_dm(channel, guild_id):
    return guild_id is None and getattr(channel, "type", None) == discord.ChannelType.private


class DiscordCtx(Ctx):
    def __init__(self, bot, *, user, channel, home=None, message=None, interaction=None):
        self.bot, self.message, self.interaction, self.home = bot, message, interaction, home
        self.user_id = user.id
        guild = (message.guild if message else interaction.guild)
        dm = is_dm(channel, guild.id if guild else None)
        self.in_place = in_place(home, getattr(channel, "id", None), dm)
        self.where = "a DM" if dm else f"channel {getattr(channel, 'id', '?')}"
        self.channel, self.deferred = channel, False

    async def working(self):
        if self.interaction and not self.interaction.response.is_done():
            await self.interaction.response.defer()
            self.deferred = True
        elif self.message:
            await self.channel.typing()  # one typing indicator while the slow part runs

    def view(self, buttons):
        if not buttons:
            return discord.utils.MISSING
        view = discord.ui.View(timeout=3600)
        for b in buttons:
            item = discord.ui.Button(label=b.label, custom_id=b.cid, style=STYLES.get(b.style))

            async def callback(inter, cid=b.cid):
                await self.bot.on_button(DiscordCtx(self.bot, user=inter.user, channel=inter.channel,
                                                    home=self.home, interaction=inter), cid)
            item.callback = callback
            view.add_item(item)
        return view

    async def send(self, text, buttons=None, file=None):
        kw = dict(content=text or None, view=self.view(buttons), allowed_mentions=NO_MENTIONS)
        if file:
            kw["file"] = discord.File(io.BytesIO(file[1]), filename=file[0])
        if self.interaction is None:
            return await self.channel.send(**kw)
        if self.interaction.response.is_done():
            return await self.interaction.followup.send(**kw)
        await self.interaction.response.send_message(**kw)


class DiscordBot(discord.Client):
    def __init__(self, bot, relay, owner_id, channel_id=None):
        intents = discord.Intents.default()  # DMs carry their text without the message-content intent
        if channel_id:
            # A server channel does not: without this privileged intent (switched on in the Developer Portal too,
            # docs/discord.md) a plain message arrives empty.
            intents.message_content = True
        super().__init__(intents=intents)
        self.core, self.relay, self.owner_id, self.tree = bot, relay, owner_id, app_commands.CommandTree(self)
        self.channel_id, self.place = channel_id, None
        self._commands()

    def _commands(self):
        def command(name, description):
            def wrap(fn):
                fn = app_commands.allowed_contexts(guilds=bool(self.channel_id), dms=not self.channel_id,
                                                   private_channels=False)(fn)
                return self.tree.command(name=name, description=description)(fn)
            return wrap

        async def run(inter, name, args=""):
            ctx = DiscordCtx(self.core, user=inter.user, channel=inter.channel, home=self.channel_id,
                             interaction=inter)
            await self.core.on_command(ctx, name, args)

        @command("task", "Start a task on a repo or auto")
        async def task(inter: discord.Interaction, repo: str, text: str):
            await run(inter, "task", f"{repo} {text}")

        @command("status", "Show what is running and queued")
        async def status(inter: discord.Interaction):
            await run(inter, "status")

        @command("new", "Start a fresh conversation (earlier messages are no longer used as context)")
        async def new(inter: discord.Interaction):
            await run(inter, "new")

        @command("jobs", "List the jobs")
        async def jobs(inter: discord.Interaction):
            await run(inter, "jobs")

        @command("runjob", "Run a job now")
        async def runjob(inter: discord.Interaction, job: str):
            await run(inter, "run", job)

        @command("research", "Ask a research question: a report with sources comes back here")
        @app_commands.describe(question="What to look up", mode="quick (a few minutes) or deep")
        @app_commands.choices(mode=[app_commands.Choice(name="quick", value="quick"),
                                    app_commands.Choice(name="deep", value="deep")])
        async def research(inter: discord.Interaction, question: str, mode: str = "quick"):
            await run(inter, "research", f"{mode} {question}")

        @command("drafts", "Draft briefs, with approve buttons")
        async def drafts(inter: discord.Interaction):
            await run(inter, "drafts")

        @command("approve", "Approve a draft brief (asks for a confirm)")
        async def approve(inter: discord.Interaction, brief: str, without_me: bool = False):
            await run(inter, "approve", f"{brief} without-me" if without_me else brief)

    async def setup_hook(self):
        await self.tree.sync()
        self.loop.create_task(self.relay_loop())  # one long-lived stream, see Relay.run

    async def on_message(self, message):
        if message.author.id == self.user.id:
            return
        ctx = DiscordCtx(self.core, user=message.author, channel=message.channel, home=self.channel_id,
                         message=message)
        replied = None
        if message.reference and message.reference.message_id:
            try:
                ref = message.reference.resolved or await message.channel.fetch_message(message.reference.message_id)
                replied = getattr(ref, "content", None)
            except discord.HTTPException:
                pass
        await self.core.on_message(ctx, message.content, replied)

    async def send_place(self, text, file=None):
        """The relay: to the configured server channel, or else to the DM with the owner."""
        if self.place is None and self.channel_id:
            self.place = self.get_channel(self.channel_id) or await self.fetch_channel(self.channel_id)
        elif self.place is None:
            self.place = await (await self.fetch_user(self.owner_id)).create_dm()
        kw = {"content": text, "allowed_mentions": NO_MENTIONS}
        if file:
            kw["file"] = discord.File(io.BytesIO(file[1]), filename=file[0])
        await self.place.send(**kw)

    async def relay_loop(self):
        await self.wait_until_ready()
        # Not a poll: the inbox pushes each entry over one open stream. The only wait in the loop is the delay before
        # a reconnect (1 s growing to 30 s). Push is impossible for it: with no connection there is nothing to push on.
        await self.relay.run(self.send_place, stop=self.is_closed)


class TokenFilter(logging.Filter):
    """Nothing that looks like a secret, and never the bot's own token, reaches the log."""
    def __init__(self, secrets_):
        super().__init__()
        self.secrets = [s for s in secrets_ if s]

    def filter(self, record):
        msg = record.getMessage()
        for s in self.secrets:
            msg = msg.replace(s, "[token]")
        record.msg, record.args = scrub(msg), None
        return True


def credential(name, env):
    path = os.path.join(os.environ.get("CREDENTIALS_DIRECTORY", ""), name)
    path = os.environ.get(env) or path
    with open(path) as f:
        return f.read().strip()


def main():
    token, chat_token = credential("discord-token", "DISCORD_TOKEN_FILE"), credential("chat-token", "CHAT_TOKEN_FILE")
    handler = logging.StreamHandler(sys.stdout)
    handler.addFilter(TokenFilter([token, chat_token]))
    handler.setFormatter(logging.Formatter("%(levelname)s %(name)s: %(message)s"))
    logging.basicConfig(level=logging.INFO, handlers=[handler])
    try:
        owner = int(os.environ["DISCORD_OWNER_ID"])
    except (KeyError, ValueError):
        sys.exit("DISCORD_OWNER_ID is not set (see docs/discord.md)")
    try:
        channel = int(os.environ.get("DISCORD_CHANNEL_ID", "").strip() or 0) or None
    except ValueError:
        sys.exit("DISCORD_CHANNEL_ID is not a channel id (see docs/discord.md)")
    state = os.path.join(os.environ.get("STATE_DIRECTORY", "."), "cursor.json")
    api = Api(os.environ.get("INBOX_URL", "http://127.0.0.1:8105"), chat_token,
              os.environ.get("SEARCH_URL", "http://127.0.0.1:8019"))
    DiscordBot(Bot(api, owner, time.monotonic), Relay(api, Cursor(state)), owner, channel).run(token, log_handler=None)


if __name__ == "__main__":
    main()
