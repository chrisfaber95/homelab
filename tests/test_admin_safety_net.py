"""homelab-admin (HL-3): approved changes and the safety net around them. Nothing runs as root and the network
configuration is a folder of the test. Run: python3 -m unittest discover -s tests"""
import unittest

from admin_box import AdminBox


class ApprovedChange(unittest.TestCase):
    def test_runs_once(self):
        box = AdminBox(self)
        box.write_change("0001-count", f"echo run >> {box.root}/runs")
        box.round()
        box.start()
        box.round()
        self.assertEqual((box.root / "runs").read_text(), "run\n")
        self.assertTrue(box.log("approved")[0]["ok"])

    def test_failed_change_is_put_back(self):
        box = AdminBox(self)
        box.write_change("0001-broken", f"echo after > {box.network}/lan.yaml\ntouch {box.network}/new.yaml\nexit 3")
        box.round()
        self.assertEqual(box.lan(), "before")
        self.assertFalse((box.network / "new.yaml").exists())
        entry = box.log("approved")[0]
        self.assertFalse(entry["ok"])
        self.assertIn("teruggezet", entry["result"])
        self.assertIn("Change 0001-broken failed", box.messages)

    def test_failed_change_is_not_tried_again_until_it_changes(self):
        box = AdminBox(self)
        box.write_change("0001-broken", f"echo run >> {box.root}/runs\nexit 3")
        box.round()
        box.round()
        self.assertEqual((box.root / "runs").read_text(), "run\n")
        script = box.repo / "changes" / "0001-broken" / "apply.sh"
        script.write_text(script.read_text().replace("exit 3", "exit 0"))
        box.round()
        self.assertEqual((box.root / "runs").read_text(), "run\nrun\n")

    def test_change_that_cuts_off_the_box_is_put_back_at_once(self):
        box = AdminBox(self, FAKE_REACHABLE="0")
        box.write_change("0001-cut-off", f"echo after > {box.network}/lan.yaml", revert=f"touch {box.root}/reverted")
        box.round()
        self.assertEqual(box.lan(), "before")
        self.assertTrue((box.root / "reverted").exists())
        self.assertIn("0001-cut-off rolled back", box.messages[-1])


class NetworkChange(unittest.TestCase):
    """A change to the network waits for Chris."""

    def box(self, seconds):
        box = AdminBox(self, CONFIRM_SECONDS=seconds)
        box.write_change("0001-lan", f"echo after > {box.network}/lan.yaml", revert=f"touch {box.root}/reverted")
        box.write_change("0002-next", f"touch {box.root}/next")
        box.round()
        self.assertEqual(box.lan(), "after")
        return box

    def test_put_back_when_nobody_confirms(self):
        box = self.box(seconds=0)
        box.admin.check_deadlines()
        self.assertEqual(box.lan(), "before")
        self.assertTrue((box.root / "reverted").exists())
        self.assertEqual(box.log("rollback")[0]["change"], "0001-lan")
        self.assertIn("0001-lan rolled back", box.messages)

    def test_put_back_also_after_a_restart(self):
        box = self.box(seconds=0)
        box.start()
        box.admin.check_deadlines()
        self.assertEqual(box.lan(), "before")

    def test_stays_after_confirming(self):
        box = self.box(seconds=300)
        reply = box.ask(user="chris", admin=True, cmd="confirm", change="0001-lan")
        self.assertTrue(reply["ok"])
        box.admin.check_deadlines()
        self.assertEqual(box.lan(), "after")
        self.assertEqual(box.log("confirmed")[0]["user"], "chris")

    def test_claude_cannot_confirm(self):
        box = self.box(seconds=300)
        reply = box.ask(user="claude", cmd="confirm", change="0001-lan")
        self.assertFalse(reply["ok"])
        self.assertIn("geweigerd", reply["text"])
        self.assertEqual(box.log("confirmed"), [])

    def test_the_next_change_waits(self):
        box = self.box(seconds=300)
        self.assertFalse((box.root / "next").exists())
        box.ask(user="chris", admin=True, cmd="confirm", change="0001-lan")
        box.round()
        self.assertTrue((box.root / "next").exists())


class InstallScript(unittest.TestCase):
    """scripts/ with a homelab-rerun line run again after a merge that changes them or their files."""

    def setUp(self):
        self.box = AdminBox(self)
        self.script = self.box.repo / "scripts" / "10-app.sh"
        self.write("exit 0")
        (self.box.repo / "app").write_text("one")

    def write(self, end, account="root"):
        self.script.write_text(f"#!/usr/bin/env bash\n# homelab-rerun: {account} app\necho run >> {self.box.root}/runs\n{end}\n")

    def runs(self):
        path = self.box.root / "runs"
        return len(path.read_text().splitlines()) if path.exists() else 0

    def test_only_when_an_input_changes(self):
        self.box.round()
        self.assertEqual(self.runs(), 0)  # the first time it only remembers what is there
        (self.box.repo / "app").write_text("two")
        self.box.round()
        self.box.round()
        self.assertEqual(self.runs(), 1)

    def test_failure_is_reported_and_not_repeated(self):
        self.box.round()
        self.write("exit 1")
        self.box.round()
        self.box.round()
        self.assertEqual(self.runs(), 1)
        self.assertIn("Change script-10-app failed", self.box.messages)
        self.assertIn("MISLUKT: script 10-app.sh", self.box.ask(cmd="status")["text"])

    def test_manual_script_only_sends_a_message(self):
        self.box.round()
        self.write("exit 0", account="manual")
        self.box.round()
        self.assertEqual(self.runs(), 0)
        self.assertIn("Run 10-app.sh yourself", self.box.messages)


if __name__ == "__main__":
    unittest.main()
