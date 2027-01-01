"""homelab-admin (HL-15): the parts the pretend box doesn't reach: the program itself, a new version of it, the Confirm
button and apt's plan. Run: python3 -m unittest discover -s tests"""
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace

from admin_box import ROOT, AdminBox
from homelab_admin.actions.apt import Apt
from homelab_admin.actions.package import PackageAction
from homelab_admin.actions.security_updates import SecurityUpdateAction
from homelab_admin.confirm_server import ConfirmServer
from homelab_admin.errors import Refused
from homelab_admin.program_version import ProgramVersion


class OneConfirmationAtATime(unittest.TestCase):
    def test_the_next_change_also_waits_in_later_rounds(self):
        box = AdminBox(self)
        box.write_change("0001-lan", f"echo after > {box.network}/lan.yaml")
        box.write_change("0002-next", f"touch {box.root}/next")
        box.round()
        box.round()
        self.assertFalse((box.root / "next").exists())
        box.start()
        box.round()
        self.assertFalse((box.root / "next").exists())


class NewVersion(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="admin-version-"))
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        shutil.copytree(ROOT / "python", self.root / "v1", ignore=shutil.ignore_patterns("__pycache__"))
        (self.root / "python").symlink_to("v1")
        self.program = Path(shutil.copy(ROOT / "bin" / "homelab-admin", self.root))
        self.version = ProgramVersion(self.program, self.root / "python")

    def test_same_files_are_no_new_version(self):
        self.assertFalse(self.version.is_replaced())

    def test_a_change_in_any_module_is_a_new_version(self):
        modules = sorted((self.root / "v1" / "homelab_admin").rglob("*.py"))
        self.assertGreater(len(modules), 20)
        for module in modules:
            with self.subTest(module=module.name):
                before = module.read_text()
                module.write_text(before + "\n# changed\n")
                self.assertTrue(self.version.is_replaced())
                module.write_text(before)

    def test_another_folder_behind_the_link_is_a_new_version(self):
        shutil.copytree(self.root / "v1", self.root / "v2")
        (self.root / "v2" / "homelab_admin" / "extra.py").write_text("")
        (self.root / "python").unlink()
        (self.root / "python").symlink_to("v2")
        self.assertTrue(self.version.is_replaced())


class CommandLine(unittest.TestCase):
    """The service and the command as separate processes, over the real socket."""

    def setUp(self):
        self.box = AdminBox(self)
        self.env = {**os.environ, "SOCKET": str(self.box.root / "s"), "CONFIRM_PORT": "0", "TOKEN_FILE": "/nonexistent"}

    def run_command(self, *args):
        return subprocess.run([sys.executable, "-B", ROOT / "bin" / "homelab-admin", *args], env=self.env,
                              capture_output=True, text=True, timeout=30)

    def serve(self):
        service = subprocess.Popen([sys.executable, "-B", ROOT / "bin" / "homelab-admin", "serve"], env=self.env,
                                   stdout=subprocess.DEVNULL)
        self.addCleanup(service.wait)
        self.addCleanup(service.terminate)
        end = time.monotonic() + 20
        while time.monotonic() < end:
            with socket.socket(socket.AF_UNIX) as connection:
                if connection.connect_ex(self.env["SOCKET"]) == 0:  # the file alone is there before anyone listens
                    return
            time.sleep(0.05)
        self.fail("the service did not start listening")

    def test_service_answers_the_command(self):
        self.serve()
        status = self.run_command("status")
        self.assertIn("Dienst: laatste ronde", status.stdout, status.stderr)
        self.assertEqual((self.box.root / "state").stat().st_mode & 0o777, 0o700)

    def test_without_a_service(self):
        done = self.run_command("status")
        self.assertEqual(done.returncode, 1)
        self.assertIn("draait niet", done.stderr)


class ConfirmButton(unittest.TestCase):
    PHONE = "100.64.0.7"

    def setUp(self):
        self.box = AdminBox(self)
        self.box.write_change("0001-lan", f"echo after > {self.box.network}/lan.yaml")
        self.box.round()
        self.key = self.box.admin.key_of("0001-lan")
        self.server = ConfirmServer(0, self.box.admin, ["100.64.0.1"])
        self.addCleanup(self.server.server_close)

    def press(self, ip=PHONE, key=None, change="0001-lan"):
        return self.server.answer(ip, f"/confirm/{change}/{key or self.key}")[0]

    def test_from_the_phone(self):
        self.assertEqual(self.press(), 200)
        self.assertEqual(self.box.log("confirmed")[0]["user"], f"knop ({self.PHONE})")
        self.assertEqual(self.press(), 404)

    def test_not_from_the_box_itself_the_lan_or_the_internet(self):
        for ip in ("127.0.0.1", "::1", "100.64.0.1", "192.168.1.20", "203.0.113.9"):
            with self.subTest(ip=ip):
                self.assertEqual(self.press(ip=ip), 403)
        self.assertEqual(self.box.log("confirmed"), [])

    def test_wrong_secret_or_change(self):
        self.assertEqual(self.press(key="wrong"), 404)
        self.assertEqual(self.press(change="0002-other"), 404)
        self.assertEqual(self.press(change="key-12345678"), 404)
        self.assertEqual(self.box.log("confirmed"), [])


class Package:
    def __init__(self, name, site="archive.ubuntu.com", archive="noble-security", upgradable=False):
        origin = SimpleNamespace(origin="Ubuntu", site=site, archive=archive, trusted=True)
        self.name, self.candidate, self.is_upgradable = name, SimpleNamespace(origins=[origin]), upgradable
        self.marked, self.marked_delete = False, False

    def mark_install(self):
        self.marked = True

    mark_upgrade = mark_install


class Packages(dict):
    """apt's list: marking a package also marks what it `brings` along."""

    def __init__(self, *packages, brings=()):
        super().__init__({package.name: package for package in packages})
        self._brings = list(brings)

    def __iter__(self):
        return iter(self.values())

    def get_changes(self):
        marked = [package for package in self.values() if package.marked]
        return marked + self._brings if marked else []


class PretendApt(Apt):
    def __init__(self, packages):
        self.commands, self._packages = [], packages
        super().__init__(SimpleNamespace(run=lambda command, **options: self.commands.append(command)))

    def packages(self):
        return self._packages

    @staticmethod
    def is_security_update(package):
        return package.is_upgradable and package.candidate.origins[0].archive.endswith("-security")


class AptPlan(unittest.TestCase):
    def install(self, *names, packages):
        self.apt = PretendApt(packages)
        return PackageAction(self.apt).perform(["install", *names])

    def assert_refused(self, because, *names, packages):
        with self.assertRaisesRegex(Refused, because):
            self.install(*names, packages=packages)
        self.assertEqual(self.apt.commands, [["apt-get", "update", "-q"]])

    def test_installs_from_ubuntu(self):
        result = self.install("htop", packages=Packages(Package("htop"), brings=[Package("libnl")]))
        self.assertEqual(result, ("geïnstalleerd: htop libnl", True))
        self.assertEqual(self.apt.commands[-1][-3:], ["install", "--", "htop"])

    def test_already_installed(self):
        package = Package("htop")
        package.mark_install = lambda: None
        self.assertEqual(self.install("htop", packages=Packages(package)), ("al geïnstalleerd: htop", False))

    def test_refuses_what_is_not_ubuntus(self):
        self.assert_refused("bestaat niet", "htop", packages=Packages())
        self.assert_refused("eigen repo's", "code", packages=Packages(Package("code", site="packages.microsoft.com")))
        other = Package("libx", site="ppa.example.net")
        self.assert_refused("libx komt niet", "htop", packages=Packages(Package("htop"), brings=[other]))

    def test_refuses_a_plan_that_removes_something_or_brings_a_kernel(self):
        gone = Package("openssh-server")
        gone.marked_delete = True
        self.assert_refused("verwijderen", "htop", packages=Packages(Package("htop"), brings=[gone]))
        self.assert_refused("handwerk", "htop", packages=Packages(Package("htop"), brings=[Package("linux-image-1")]))

    def test_security_updates_leave_the_kernel_and_nvidia(self):
        apt = PretendApt(Packages(Package("curl", upgradable=True), Package("linux-image-1", upgradable=True),
                                  Package("vim", archive="noble-updates", upgradable=True), Package("htop")))
        result, _ = SecurityUpdateAction(apt).perform([])
        self.assertEqual(result, "bijgewerkt: curl; overgeslagen (handwerk): linux-image-1")
        self.assertEqual(apt.commands[-1][-4:], ["install", "--only-upgrade", "--", "curl"])


if __name__ == "__main__":
    unittest.main()
