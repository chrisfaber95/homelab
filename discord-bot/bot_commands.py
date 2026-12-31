"""The commands, one class each: `!name arguments`, or the slash command with the same name."""
import asyncio

from bot_ctx import Button
from bot_failure import failure
from bot_text import deliver

APPROVE, APPROVE_ALONE = "ab", "as"  # the kinds of the buttons under a draft brief
HELP = ("Send a message to ask a question: Claude answers with the whole conversation so far (kitt's too), else your private search answers, with sources.\n"
        "Commands: `!task <repo|auto> <text>`, `!status`, `!jobs`, `!run <job>`, `!drafts`, "
        "`!new` (start a fresh conversation: earlier messages are no longer used as context), "
        "`!stop` (stop kitt's idea run; no result comes from it), "
        "`!research [quick|deep] <question>` (a report with sources, one Claude run), `!approve <brief> [without-me]` (also as slash commands). Reply to a question from Claude to answer it. "
        "Approving always asks for a confirm button; a message like \"approve H-016\" does nothing.")


class Command:
    name = ""

    def __init__(self, api):
        self._api = api

    async def run(self, ctx, args):
        raise NotImplementedError

    async def _ask_inbox(self, ctx, action, **fields):
        """The inbox's answer, or None when it refused: Chris has then been told."""
        status, body = await asyncio.to_thread(self._api.action, action, **fields)
        if status == 200:
            return body
        await ctx.send(failure(status, body))
        return None


class TaskCommand(Command):
    name = "task"

    async def run(self, ctx, args):
        repo, _, text = args.partition(" ")
        if not repo or not text.strip():
            return await ctx.send("Usage: `!task <repo|auto> <text>`")
        body = await self._ask_inbox(ctx, "task", repo=repo, text=text.strip())
        if body is not None:
            await ctx.send(f"Task #{body['task']} started on {repo}: {body['url']}")


class NewCommand(Command):
    name = "new"

    async def run(self, ctx, args):
        if await self._ask_inbox(ctx, "new_conversation") is not None:
            await ctx.send("Started a fresh conversation. What was said before stays readable in kitt, "
                           "but is no longer used as context.")


class StopCommand(Command):
    name = "stop"

    async def run(self, ctx, args):
        body = await self._ask_inbox(ctx, "idea_stop")
        if body is not None:
            await ctx.send(body.get("say", "Stopped."))


class StatusCommand(Command):
    name = "status"

    async def run(self, ctx, args):
        body = await self._ask_inbox(ctx, "state")
        if body is not None:
            rows = [f"#{t['id']} {t['status']} [{t['repo']}] {t['what']} <{t['url']}>" for t in body["tasks"]]
            await deliver(ctx, "\n".join(rows) or "Nothing is running or queued.")


class JobsCommand(Command):
    name = "jobs"

    async def run(self, ctx, args):
        body = await self._ask_inbox(ctx, "jobs")
        if body is not None:
            rows = [f"{j['name']} ({j['kind']}, {j['when'] or 'manual'})" + (" paused" if j["paused"] else "")
                    + (f" ERROR {j['error']}" if j["error"] else "") for j in body["jobs"]]
            await deliver(ctx, "\n".join(rows) or "No jobs.")


class RunCommand(Command):
    name = "run"

    async def run(self, ctx, args):
        if not args:
            return await ctx.send("Usage: `!run <job>`")
        body = await self._ask_inbox(ctx, "run_job", job=args)
        if body is not None:
            await ctx.send(f"Job {body['job']} started.")


class ResearchCommand(Command):
    name = "research"

    async def run(self, ctx, args):
        mode, _, rest = args.partition(" ")
        mode, question = (mode.lower(), rest.strip()) if mode.lower() in ("quick", "deep") else ("quick", args)
        if not question:
            return await ctx.send("Usage: `!research [quick|deep] <question>` (quick is the default)")
        body = await self._ask_inbox(ctx, "research", question=question, mode=mode)
        if body is not None:
            await ctx.send(f"Research started ({body['mode']}). The report comes back here when it is done "
                           f"(quick takes a few minutes): <{body['url']}>")


class DraftsCommand(Command):
    name = "drafts"

    async def run(self, ctx, args):
        body = await self._ask_inbox(ctx, "drafts")
        if body is None:
            return
        for b in body["briefs"]:
            await ctx.send(f"{b['id']}: {b['title']}", [
                Button("Approve & build", f"{APPROVE}:{b['id']}"),
                Button("Approve & build without me", f"{APPROVE_ALONE}:{b['id']}")])
        if not body["briefs"]:
            await ctx.send("No draft briefs.")


class ApproveCommand(Command):
    name = "approve"

    def __init__(self, approvals):
        self._approvals = approvals

    async def run(self, ctx, args):
        brief, _, rest = args.partition(" ")
        if not brief or rest.strip() not in ("", "without-me"):
            return await ctx.send("Usage: `!approve <brief> [without-me]`")
        await self._approvals.ask(ctx, brief, "without-me" if rest.strip() else "build")


def all_commands(api, approvals):
    """{name: Command}."""
    simple = (TaskCommand, NewCommand, StopCommand, StatusCommand, JobsCommand, RunCommand, ResearchCommand, DraftsCommand)
    return {command.name: command for command in [*(kind(api) for kind in simple), ApproveCommand(approvals)]}
