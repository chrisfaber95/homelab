"""The command line of homelab-deploy. Everything is imported here, so `--help` already fails when a part can't load:
scripts/lib/shared-python.sh does not install such a version."""
import argparse
import os
import sys

from .config import DeployConfig
from .service import DeployService


def main(program):
    """`program`: the start file in bin/, with config/ next to that folder."""
    config = DeployConfig.load(program.parent.parent / "config", os.environ)
    options = parser().parse_args()
    service = DeployService(config)
    if options.cmd == "run":
        service.loop.run(options.once)
    elif options.cmd == "hint":
        sys.exit(hint(service.repo_list, service.hints, options.repo))
    else:
        sys.exit(status(service.report))


def parser():
    top = argparse.ArgumentParser(prog="homelab-deploy", description="Repo's bijhouden en deployen (F-018).")
    commands = top.add_subparsers(dest="cmd")
    commands.add_parser("status", help="per repo: commit, laatste sync en deploy")
    loop = commands.add_parser("run", help="de sync-lus (de dienst homelab-deploy)")
    loop.add_argument("--once", action="store_true", help="één ronde en stoppen")
    commands.add_parser("hint", help="vraag om meteen een controle van één repo (alleen de naam)").add_argument("repo")
    return top


def status(report):
    """Returns the exit code."""
    text, fine = report.text()
    print(text)
    return 0 if fine else 1


def hint(repo_list, hints, name):
    """Asks the loop to check one repo now. Returns the exit code."""
    try:
        known = name in {listed for listed, _, _ in repo_list.load()}
    except OSError as e:
        print(f"homelab-deploy: repo list not readable: {e}", file=sys.stderr)
        return 1
    if not known:
        print(f"homelab-deploy: {name!r} is not in config/repos.conf: nothing changed", file=sys.stderr)
        return 1
    hints.add(name)
    print(f"hint for {name} recorded")
    return 0
