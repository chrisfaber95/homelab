"""Long texts in Discord's short messages: several messages, or an attachment. Everything is scrubbed here."""
from bot_scrub import scrub

LIMIT = 2000        # characters in one Discord message
MAX_PARTS = 5       # a text needing more messages than this goes as an attachment instead


def split_text(text, limit=LIMIT):
    """Cut at a paragraph, line or space where possible, else hard. Nothing is dropped: the parts join into the text."""
    parts = []
    while len(text) > limit:
        cut = max((text.rfind(sep, 0, limit) + len(sep) for sep in ("\n\n", "\n", " ") if text.rfind(sep, 0, limit) > 0),
                  default=0)
        cut = cut if cut > limit // 2 else limit
        parts.append(text[:cut])
        text = text[cut:]
    return parts + [text] if text or not parts else parts


async def deliver(ctx, text, buttons=None, title=None):
    """An answer, complete: one message, several, or (over MAX_PARTS messages) a short message plus an attachment."""
    text = scrub(text)
    parts = split_text(text)
    if len(parts) <= MAX_PARTS:
        for i, part in enumerate(parts):
            await ctx.send(part, buttons if i == len(parts) - 1 else None)
        return
    head = scrub(title or "")[:LIMIT - 100]
    await ctx.send(f"{head}\nThe full text ({len(text)} characters) is attached.".strip(), buttons, attachment(text))


async def deliver_entry(send, head, text, foot):
    """An entry of the conversation, complete, through `send(text, file)`. The foot (link and reply hint) goes in the
    last message, or in the short message beside the attachment."""
    parts = split_text(scrub(join(head, text, foot)))
    if len(parts) <= MAX_PARTS:
        for part in parts:
            await send(part, None)
        return
    note = f"The full text ({len(text)} characters) is attached."
    await send(scrub(join(head, note, foot)), attachment(scrub(text)))


def join(*lines):
    return "\n".join(line for line in lines if line)


def attachment(text):
    return "message.txt", text.encode()
