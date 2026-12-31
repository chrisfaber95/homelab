"""homelab-admin (HL-3): what the direct path and the SSH key page refuse, and who may ask.
Run: python3 -m unittest discover -s tests"""
import shutil
import subprocess
import unittest

from admin_box import AdminBox


class DirectPath(unittest.TestCase):
    def setUp(self):
        self.box = AdminBox(self)

    def refuse(self, *action, because, **who):
        reply = self.box.do(*action, **who)
        self.assertFalse(reply["ok"], reply)
        self.assertIn("geweigerd", reply["text"])
        self.assertIn(because, reply["text"])
        self.assertEqual(self.box.log("instant"), [])
        self.assertEqual(self.box.log("refused")[-1]["action"], action[0])

    def test_protected_services(self):
        for unit in ("ssh", "ssh.service", "tailscaled", "ufw", "systemd-networkd", "homelab-admin", "user@1001"):
            with self.subTest(unit=unit):
                self.refuse("service", "stop", unit, because="beschermd")

    def test_only_services_and_known_verbs(self):
        self.refuse("service", "stop", "ssh.socket", because="alleen .service-units")
        self.refuse("service", "mask", "cron", because="alleen start, stop of restart")
        self.refuse("service", "stop", "--now", because="ongeldige unitnaam")

    def test_ssh_port(self):
        for verb in ("open", "close"):
            for port in ("22", "22/tcp", "22/udp"):
                with self.subTest(verb=verb, port=port):
                    self.refuse("port", verb, port, because="beschermd")

    def test_port_of_someone_else_is_not_closed(self):
        self.refuse("port", "close", "8105", because="geen regel van homelab-admin")

    def test_invalid_port(self):
        for port in ("0", "70000", "80;reboot", "80/icmp"):
            with self.subTest(port=port):
                self.refuse("port", "open", port, because="ongeldige poort")

    def test_kernel_and_nvidia_packages(self):
        for package in ("linux-image-generic", "linux-headers-6.8.0-1", "nvidia-driver-580-server", "libnvidia-gl-580"):
            with self.subTest(package=package):
                self.refuse("package", "install", package, because="handwerk")

    def test_package_that_is_an_option_or_a_file(self):
        for package in ("--reinstall", "./evil.deb", "/tmp/evil.deb"):
            with self.subTest(package=package):
                self.refuse("package", "install", package, because="ongeldige pakketnaam")

    def test_action_that_is_not_on_the_list(self):
        self.refuse("shell", "id", because="niet op de lijst")
        self.refuse("package", "remove", "curl", because="niet op de lijst")

    def test_reason_is_needed(self):
        self.refuse("port", "open", "8150", because="reden", reason=" ")

    def test_other_accounts(self):
        self.refuse("port", "open", "8150", because="alleen claude", user="deploy")

    def test_an_allowed_action_is_done_and_logged(self):
        reply = self.box.do("port", "open", "8150")
        self.assertTrue(reply["ok"], reply)
        self.assertEqual(self.box.log("instant")[0]["args"], ["open", "8150"])


@unittest.skipUnless(shutil.which("ssh-keygen"), "needs ssh-keygen")
class SshKey(unittest.TestCase):
    def setUp(self):
        self.box = AdminBox(self)
        self.key_file = self.box.root / "new"
        subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", "", "-f", self.key_file], check=True)
        self.public = self.key_file.with_name("new.pub").read_text()
        self.authorized = self.box.keys / "authorized_keys"

    def request(self, user="inbox-runner", key=None, label="laptop"):
        return self.box.ask(user=user, cmd="sshkey", key=key or self.public, label=label, by="phone")

    def test_wrong_account_is_refused_and_logged(self):
        for user in ("claude", "inbox", "deploy"):
            with self.subTest(user=user):
                reply = self.request(user=user)
                self.assertFalse(reply["ok"])
                self.assertIn("geweigerd", reply["text"])
                self.assertEqual(self.box.log("refused")[-1]["user"], user)
        self.assertFalse(self.authorized.exists())
        self.assertEqual(self.box.messages, [])

    def test_added_only_after_confirming(self):
        reply = self.request()
        self.assertTrue(reply["ok"], reply)
        self.assertFalse(self.authorized.exists())
        self.assertFalse(self.box.ask(user="claude", cmd="confirm", change=reply["id"])["ok"])
        self.assertFalse(self.authorized.exists())
        self.assertTrue(self.box.ask(user="chris", admin=True, cmd="confirm", change=reply["id"])["ok"])
        self.assertIn(self.public.split()[1], self.authorized.read_text())

    def test_existing_keys_stay(self):
        self.authorized.write_text("ssh-ed25519 AAAAexisting old")
        reply = self.request()
        self.box.ask(user="chris", admin=True, cmd="confirm", change=reply["id"])
        self.assertEqual(self.authorized.read_text().splitlines()[0], "ssh-ed25519 AAAAexisting old")
        self.assertEqual(len(self.authorized.read_text().splitlines()), 2)

    def test_expired_request_adds_nothing(self):
        self.box = AdminBox(self, CONFIRM_SECONDS="0")
        reply = self.request()
        self.box.admin.check_deadlines()
        self.assertFalse(self.box.ask(user="chris", admin=True, cmd="confirm", change=reply["id"])["ok"])
        self.assertFalse((self.box.keys / "authorized_keys").exists())

    def test_private_key_and_options_are_refused(self):
        self.assertIn("privésleutel", self.request(key=self.key_file.read_text())["text"])
        self.assertIn("geen publieke sleutel", self.request(key='command="id" ' + self.public)["text"])


if __name__ == "__main__":
    unittest.main()
