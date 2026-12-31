"""The command line of homelab-admin. Everything is imported here, so `--help` already fails when a part can't load:
scripts/lib/shared-python.sh does not install such a version."""
import argparse
import logging
import os
import sys

from .client import AdminClient
from .config import AdminConfig
from .machine import Machine, PretendMachine
from .program_version import FixedVersion, ProgramVersion
from .service import AdminService


def main(program):
    """`program`: the start file in bin/, with config/ and python/ next to that folder."""
    root = program.parent.parent
    config = AdminConfig.load(root / "config", os.environ)
    options = parser().parse_args()
    if options.cmd == "serve":
        serve(config, program, root / "python")
    else:
        sys.exit(ask(config, options))


def parser():
    top = argparse.ArgumentParser(prog="homelab-admin", description="Machinewijzigingen (F-019).")
    commands = top.add_subparsers(dest="cmd", required=True)
    for name, count in (("service", 2), ("package", "+"), ("port", 2), ("security-updates", 0)):
        action = commands.add_parser(name)
        if count:
            action.add_argument("args", nargs=count)
        action.add_argument("--reason", required=True)
    commands.add_parser("changes").add_argument("-n", type=int, default=20)
    commands.add_parser("status")
    commands.add_parser("confirm").add_argument("change")
    skip = commands.add_parser("skip-ci", help="emergency, sudo only: run a commit of main without waiting for its CI")
    skip.add_argument("commit")
    skip.add_argument("--reason", required=True)
    commands.add_parser("serve")
    return top


def ask(config, options):
    """Returns the exit code."""
    request = vars(options)
    if options.cmd in ("service", "package", "port", "security-updates"):
        request = {"cmd": "instant", "action": options.cmd, "args": request.get("args", []), "reason": options.reason}
    try:
        answer = AdminClient(config.socket).ask(**request)
    except OSError as e:
        sys.exit(f"homelab-admin draait niet ({e}).")
    print(answer["text"])
    return 0 if answer["ok"] else 1


def serve(config, program, python_folder):
    logging.basicConfig(stream=sys.stdout, level=logging.INFO, format="%(message)s")
    if config.test_mode:
        AdminService(config, PretendMachine(config), FixedVersion()).serve()
    elif os.geteuid() != 0:
        sys.exit("homelab-admin serve draait als root (systemd-unit homelab-admin).")
    else:
        AdminService(config, Machine(config), ProgramVersion(program, python_folder)).serve()
