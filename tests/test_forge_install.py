"""What scripts/25-forge.sh gives forge (H-015): gitleaks, and its GitHub login in a folder of its own. And that the unit,
the script and the backup mean the same folder.
Run: python3 -m unittest discover -s tests"""
import hashlib
import os
import re
import subprocess
import tarfile
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
UNIT = (ROOT / "deploy" / "forge.service").read_text()
SCRIPT = (ROOT / "scripts" / "25-forge.sh").read_text()
LOGIN = re.search(r"^LOGIN=(\S+)", SCRIPT, re.M)[1]


class Folder(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)

    def call(self, library, *command, **env):
        """Runs a function of scripts/lib/<library> as the scripts do, under `set -e`."""
        script = f'set -euo pipefail; source "{ROOT}/scripts/lib/{library}"; "$@"'
        return subprocess.run(["bash", "-c", script, "-", *map(str, command)], env=os.environ | env,
                              capture_output=True, text=True)

    def program(self, name, body):
        path = self.root / name
        path.write_text(f"#!/bin/sh\n{body}\n")
        path.chmod(0o755)
        return path


class MovingTheLogin(Folder):
    def setUp(self):
        super().setUp()
        self.old, self.new = self.root / "old", self.root / "new"
        self.old.mkdir()
        self.new.mkdir()

    def write(self, folder, login, age=0):
        for file, text in (("config.yml", "git_protocol: https\n"), ("hosts.yml", login)):
            (folder / file).write_text(text)
            stamp = (folder / file).stat().st_mtime - age
            os.utime(folder / file, (stamp, stamp))

    def copy(self, **env):
        return self.call("forge-login.sh", "forge_login_copy", self.old, self.new, **env).returncode

    def drop_old(self):
        return self.call("forge-login.sh", "forge_login_drop_old", self.old, self.new).returncode

    def logins(self):
        return [p.read_text() if (p := folder / "hosts.yml").exists() else None for folder in (self.old, self.new)]

    def test_first_a_copy_and_then_the_old_one_goes(self):
        self.write(self.old, "login")
        self.assertEqual(self.copy(), 0)
        self.assertEqual(self.logins(), ["login", "login"])
        self.assertEqual((self.new / "hosts.yml").stat().st_mode & 0o777, 0o600)
        self.assertEqual(self.drop_old(), 0)
        self.assertEqual(self.logins(), [None, "login"])

    def test_the_script_hands_the_function_to_forge_whole(self):
        self.write(self.old, "login")
        step = re.search(r"^login_step\(\).*$", SCRIPT, re.M)[0]
        script = (f'set -euo pipefail; source "{ROOT}/scripts/lib/forge-login.sh"; OLD_LOGIN={self.old}; LOGIN={self.new}\n'
                  f'as_forge() {{ "$@"; }}\n{step}\nlogin_step forge_login_copy; login_step forge_login_drop_old')
        done = subprocess.run(["bash", "-c", script], capture_output=True, text=True)
        self.assertEqual((done.returncode, done.stderr), (0, ""))
        self.assertEqual(self.logins(), [None, "login"])

    def test_running_it_again_changes_nothing(self):
        self.write(self.old, "login")
        for _ in range(2):
            self.assertEqual((self.copy(), self.drop_old()), (0, 0))
        self.assertEqual(self.logins(), [None, "login"])
        self.assertEqual(sorted(p.name for p in self.new.iterdir()), ["config.yml", "hosts.yml"])

    def test_without_any_login_nothing_happens(self):
        self.assertEqual((self.copy(), self.drop_old()), (0, 0))
        self.assertEqual(self.logins(), [None, None])

    def test_a_stop_halfway_leaves_a_whole_login_and_the_next_run_finishes(self):
        self.write(self.old, "login")
        self.program("mv", 'case "$*" in *hosts.yml*) exit 1;; esac; exec /bin/mv "$@"')
        self.assertNotEqual(self.copy(PATH=f"{self.root}:{os.environ['PATH']}"), 0)
        self.assertEqual(self.drop_old(), 0)
        self.assertEqual(self.logins(), ["login", None])
        self.assertEqual(self.copy(), 0)
        self.assertEqual(self.logins(), ["login", "login"])

    def test_the_login_in_use_is_not_overwritten_by_an_older_one(self):
        self.write(self.old, "from a backup", age=100)
        self.write(self.new, "login")
        self.assertEqual(self.copy(), 0)
        self.assertEqual(self.logins()[1], "login")

    def test_a_later_login_in_the_old_place_is_taken_over(self):
        self.write(self.new, "expired", age=100)
        self.write(self.old, "again")
        self.assertEqual(self.copy(), 0)
        self.assertEqual(self.logins()[1], "again")


class WhoUsesTheNewFolder(Folder):
    def uses(self, pid, unit="", environ=None):
        (self.root / "unit").write_text(unit)
        if environ is not None:
            (self.root / str(pid)).mkdir()
            (self.root / str(pid) / "environ").write_text("\0".join(environ) + "\0")
        done = self.call("forge-login.sh", "forge_uses_login", "/login", pid, self.root / "unit", self.root)
        return done.returncode == 0

    def test_a_running_forge_is_asked_and_not_its_unit_file(self):
        setting = "GH_CONFIG_DIR=/login"
        self.assertFalse(self.uses(7, unit=f"Environment={setting}\n", environ=["HOME=/x"]))
        self.assertTrue(self.uses(8, unit="", environ=["HOME=/x", setting]))

    def test_a_forge_that_is_down_uses_what_its_unit_says(self):
        self.assertTrue(self.uses(0, unit="[Service]\nEnvironment=GH_CONFIG_DIR=/login\n"))
        self.assertFalse(self.uses(0, unit="[Service]\nEnvironment=HOME=/x\n"))


class Gitleaks(Folder):
    def setUp(self):
        super().setUp()
        self.dest = self.root / "dest"
        self.dest.mkdir()
        program = self.program("gitleaks", "echo 9.9.9")
        archive = self.root / "archive"
        with tarfile.open(archive, "w:gz") as tar:
            tar.add(program, "gitleaks")
        program.unlink()
        self.sha = hashlib.sha256(archive.read_bytes()).hexdigest()
        self.program("curl", f'echo "$4" >> {self.root}/asked; cp {archive} "$3"')

    def install(self, sha=None):
        done = self.call("gitleaks.sh", "install_gitleaks", self.dest, "9.9.9", sha or self.sha,
                         PATH=f"{self.root}:{os.environ['PATH']}")
        return done.returncode

    def asked(self):
        file = self.root / "asked"
        return file.read_text().splitlines() if file.exists() else []

    def test_installs_the_pinned_version_once(self):
        self.assertEqual((self.install(), self.install()), (0, 0))
        self.assertEqual(self.asked(), ["https://github.com/gitleaks/gitleaks/releases/download/v9.9.9/"
                                        "gitleaks_9.9.9_linux_x64.tar.gz"])
        self.assertEqual([p.name for p in self.dest.iterdir()], ["gitleaks"])
        self.assertEqual((self.dest / "gitleaks").stat().st_mode & 0o777, 0o755)

    def test_another_hash_is_refused_and_the_old_one_stays(self):
        (self.dest / "gitleaks").write_text("#!/bin/sh\necho 1.0.0\n")
        (self.dest / "gitleaks").chmod(0o755)
        self.assertNotEqual(self.install(sha="0" * 64), 0)
        self.assertIn("1.0.0", (self.dest / "gitleaks").read_text())

    def test_both_scripts_use_this_function_and_the_same_version(self):
        for name in ("18-claude.sh", "25-forge.sh"):
            text = (ROOT / "scripts" / name).read_text()
            self.assertIn('"$GITLEAKS_VERSION" "$GITLEAKS_SHA256"', text)
            self.assertNotIn("gitleaks/releases", text)
            rerun = next(line for line in text.splitlines() if line.startswith("# homelab-rerun: "))
            self.assertLessEqual({"config/claude.conf", "scripts/lib/gitleaks.sh"}, set(rerun.split()))


class TheUnit(unittest.TestCase):
    def setting(self, name):
        return re.findall(rf"^{name}=(.*)$", UNIT, re.M)

    def test_the_login_is_outside_the_home_folder(self):
        env = dict(line.split("=", 1) for line in self.setting("Environment"))
        self.assertEqual(env["GH_CONFIG_DIR"], LOGIN)
        self.assertNotIn(Path(env["HOME"]), [Path(LOGIN), *Path(LOGIN).parents])
        self.assertIn(Path(LOGIN).name, self.setting("StateDirectory")[0].split())
        self.assertEqual(self.setting("StateDirectoryMode"), ["0700"])
        self.assertIn(f'/config/forge.gitconfig" {env["GIT_CONFIG_GLOBAL"]}', SCRIPT)

    def test_programs_of_the_system_come_first(self):
        path = next(line for line in self.setting("Environment") if line.startswith("PATH=")).removeprefix("PATH=")
        self.assertEqual(path.split(":")[-1], "/var/lib/forge/.local/bin")
        self.assertIn("/usr/local/bin", path.split(":"))

    def test_a_wrong_setting_or_state_file_is_not_retried(self):
        self.assertEqual(self.setting("RestartPreventExitStatus"), ["2"])

    def test_the_account_and_login_are_there_before_the_unit(self):
        projects = (ROOT / "scripts" / "18-projects.sh").read_text()
        self.assertLess(projects.index("scripts/25-forge.sh\""), projects.index("/etc/systemd/system/homelab-app-$name"))
        self.assertLess(SCRIPT.index("login_step forge_login_copy"), SCRIPT.index("login_step forge_login_drop_old"))

    def test_the_backup_has_the_login(self):
        lines = (ROOT / "config" / "backup.list").read_text().splitlines()
        self.assertIn(LOGIN, lines)
        self.assertNotIn("/var/lib/forge/.config/gh", lines)


class GitOfForge(Folder):
    def test_git_gets_the_login_from_gh_and_from_the_new_folder(self):
        if not Path("/usr/bin/gh").exists():
            self.skipTest("no gh here")
        (self.root / "hosts.yml").write_text("github.com:\n    oauth_token: fake\n    user: forge\n    git_protocol: https\n")
        env = {"PATH": "/usr/bin:/bin", "HOME": "/nonexistent", "GH_CONFIG_DIR": str(self.root), "GIT_TERMINAL_PROMPT": "0",
               "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": str(ROOT / "config" / "forge.gitconfig")}
        done = subprocess.run(["git", "credential", "fill"], input="protocol=https\nhost=github.com\n\n", env=env,
                              cwd=self.root, capture_output=True, text=True)
        self.assertIn("password=fake", done.stdout.splitlines(), done.stderr)


if __name__ == "__main__":
    unittest.main()
