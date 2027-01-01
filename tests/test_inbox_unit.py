"""The inbox's systemd unit holds every setting of the live inbox itself, so a rebuilt box gets the same one."""
import re
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
UNIT = (REPO / "systemd/homelab-inbox-backend.service").read_text()
SCRIPT = (REPO / "scripts/27-backend.sh").read_text()
CONF = (REPO / "config/inbox.conf").read_text()


def environment():
    return dict(line.split("=", 1) for line in re.findall(r'^Environment="?([^"\n]*)"?$', UNIT, re.MULTILINE))


class InboxUnit(unittest.TestCase):
    def test_tasks_run_and_the_scheduler_starts_them(self):
        env = environment()
        self.assertEqual((env["CORE_EFFECTS"], env["CORE_SCHEDULER_ENABLED"]), ("live", "true"))

    def test_the_page_and_the_kitt_gate_are_on_behind_the_owner_check(self):
        env = environment()
        self.assertEqual((env["INBOX_FRONT_DOOR_ENABLED"], env["KITT_GATE_ENABLED"]), ("true", "true"))

    def test_the_doors_are_on_loopback_and_the_page_on_the_tailnet_with_one_port(self):
        env = environment()
        port = re.search(r"^INBOX_PORT=(\d+)$", CONF, re.MULTILINE).group(1)
        self.assertEqual((env["BACKEND_HOST"], env["BACKEND_PORT"]), ("127.0.0.1", port))
        self.assertEqual((env["INBOX_PUBLIC_INTERFACE"], env["INBOX_PUBLIC_PORT"]), ("tailscale0", port))

    def test_nothing_stops_a_task_from_starting_through_sudo(self):
        for line in ("NoNewPrivileges=yes", "RestrictSUIDSGID=yes", "ProtectSystem=strict", "PrivateTmp=yes"):
            self.assertNotIn(f"\n{line}\n", UNIT)
        self.assertIn("\nCapabilityBoundingSet=CAP_SETUID CAP_SETGID CAP_AUDIT_WRITE CAP_SYS_RESOURCE\n", UNIT)
        self.assertIn("\nMemoryMax=infinity\n", UNIT)

    def test_the_install_removes_the_old_drop_ins_before_it_restarts(self):
        removal = SCRIPT.index('for old in "${OLD_DROPINS[@]}"')
        self.assertIn("10-cutover.conf", SCRIPT)
        self.assertIn("20-scheduler.conf", SCRIPT)
        self.assertLess(removal, SCRIPT.index('systemctl restart "$SERVICE"'))

    def test_the_voice_check_starts_again_once_the_backend_answers(self):
        again = SCRIPT.index("systemctl start --no-block homelab-voice-check.service")
        self.assertGreater(again, SCRIPT.index('[[ $body == *\'"status":"ok"\'* ]]'))
        self.assertGreater(again, SCRIPT.index("do voice_check_busy || break"))
        self.assertNotIn("touch /srv/homelab/state/_voice-check-request", SCRIPT)


if __name__ == "__main__":
    unittest.main()
