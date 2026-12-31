"""One line per event, for the journal."""


def log(name, message):
    print(f"{name}: {message}", flush=True)
