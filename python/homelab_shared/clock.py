"""Times as the programs store them: ISO, UTC, whole seconds."""
from datetime import datetime, timedelta, timezone


def now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def in_seconds(seconds):
    return (datetime.now(timezone.utc) + timedelta(seconds=seconds)).isoformat(timespec="seconds")


def has_passed(moment):
    return datetime.now(timezone.utc) >= datetime.fromisoformat(moment)


def seconds_since(moment):
    return (datetime.now(timezone.utc) - datetime.fromisoformat(moment)).total_seconds()
