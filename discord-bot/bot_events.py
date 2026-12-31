"""Reading server-sent events from a stream of lines."""
import asyncio

KEEP_ALIVE = "keep-alive"


async def events(lines, idle_timeout):
    """Yields (event, data); a comment line (the keep-alive) gives (KEEP_ALIVE, None). `lines` is a sync or an async
    iterator. Each line must arrive within `idle_timeout` seconds, else TimeoutError: the connection is dead."""
    next_line = reader(lines)
    event, data = None, []
    while True:
        try:
            line = await asyncio.wait_for(next_line(), idle_timeout)
        except StopAsyncIteration:
            return
        line = line.rstrip("\r\n")
        if line.startswith(":"):
            yield KEEP_ALIVE, None
        elif line == "":
            if event or data:
                yield event or "message", "\n".join(data)
            event, data = None, []
        else:
            field, _, value = line.partition(":")
            value = value.removeprefix(" ")
            if field == "event":
                event = value
            elif field == "data":
                data.append(value)


def reader(lines):
    """A coroutine function for the next line; StopAsyncIteration at the end."""
    if hasattr(lines, "__aiter__"):
        return lines.__aiter__().__anext__
    iterator, done = iter(lines), object()

    async def next_line():
        line = await asyncio.to_thread(next, iterator, done)
        if line is done:
            raise StopAsyncIteration
        return line
    return next_line
