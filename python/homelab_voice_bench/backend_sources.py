"""What the bench takes from the backend's own sources, so it measures the same prompts and phrases."""
import json
import re

# The ticked items of the fake box the test phrases are written for (phrases.json "_comment").
ITEMS = 'Items:\n- light.desk "Desk lamp" light\n- scene.movie "Movie" scene\n- automation.night "Night mode" automation\n'


class BackendSources:
    def __init__(self, repo):
        java = repo / "backend/src/main/java/dev/homelab/inbox"
        self.home_intent, self.answerer = java / "home/HomeIntent.java", java / "voice/ClaudeVoiceAnswerer.java"
        self._phrases = repo / "backend/src/test/resources/voice/phrases.json"

    def intent_prompt(self):
        return java_text_block(self.home_intent, "SYSTEM")

    def claude_prompt(self):
        return java_text_block(self.answerer, "SYSTEM")

    def phrases(self, group):
        """The recorded test phrases of one kind of turn (home, status)."""
        turns = json.loads(self._phrases.read_text())["turns"]
        wanted = [t for t in turns if t["group"] == group and "unclear" not in t["id"] and "missing" not in t["id"]]
        if group == "home":
            wanted = [t for t in wanted if t["model"]["result"] == "command"]
        return wanted


def java_text_block(path, name):
    """The text block assigned to `name` in a Java file, with Java's indentation stripping (no escapes are used there)."""
    src = path.read_text()
    m = re.search(r'String\s+' + name + r'\s*=\s*"""\n(.*?)"""', src, re.S)
    if not m:
        raise SystemExit(f"cannot find {name} in {path}")
    lines = m.group(1).split("\n")  # the last element is the closing delimiter's indentation
    indent = min(len(line) - len(line.lstrip()) for line in lines if line.strip() or line is lines[-1])
    return "\n".join(line[indent:].rstrip() for line in lines[:-1]) + "\n"
