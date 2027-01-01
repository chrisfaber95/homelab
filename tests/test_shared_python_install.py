"""scripts/lib/shared-python.sh (HL-1): the shared Python code goes to the box in one step, or not at all.
Run: python3 -m unittest discover -s tests"""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent


class Install(unittest.TestCase):
    def setUp(self):
        self.root = Path(tempfile.mkdtemp(prefix="shared-python-"))
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        self.repo, self.dest = self.root / "repo", self.root / "dest"
        for folder in ("bin", "python", "config", "scripts/lib"):
            shutil.copytree(REPO / folder, self.repo / folder)
        (self.dest / "bin").mkdir(parents=True)

    def install(self):
        script = 'set -euo pipefail; source "$1/scripts/lib/shared-python.sh"; install_shared_python "$1" "$2"'
        return subprocess.run(["bash", "-c", script, "-", self.repo, self.dest], capture_output=True, text=True)

    def test_installed_programs_find_the_code(self):
        self.assertEqual(self.install().returncode, 0)
        shutil.copytree(self.repo / "config", self.dest / "config")
        for program in ("homelab-admin", "homelab-backup", "homelab-deploy", "homelab-monitor"):
            shutil.copy(self.repo / "bin" / program, self.dest / "bin")
            done = subprocess.run(["python3", self.dest / "bin" / program, "--help"], capture_output=True, text=True)
            self.assertEqual(done.returncode, 0, done.stderr)

    def test_installed_search_service_finds_the_code(self):
        self.assertEqual(self.install().returncode, 0)
        shutil.copytree(REPO / "search", self.dest / "search")
        done = subprocess.run(["python3", "-c", "import sys; sys.path[0] = sys.argv[1]; import server", self.dest / "search"],
                              capture_output=True, text=True)
        self.assertEqual(done.returncode, 0, done.stderr)

    def test_installed_llm_services_find_the_code(self):
        self.assertEqual(self.install().returncode, 0)
        for folder in ("llm", "config"):
            shutil.copytree(REPO / folder, self.dest / folder)
        done = subprocess.run(["python3", "-c", "import sys; sys.path[0] = sys.argv[1]; import helper, router", self.dest / "llm"],
                              capture_output=True, text=True)
        self.assertEqual(done.returncode, 0, done.stderr)

    def test_everyone_can_read_it_and_one_version_stays(self):
        self.install()
        self.assertEqual(self.install().returncode, 0)
        self.assertEqual(len(list(self.dest.glob(".python-*"))), 1)
        folder = (self.dest / "python").resolve()
        self.assertEqual(folder.stat().st_mode & 0o777, 0o755)
        self.assertEqual((folder / "homelab_shared" / "ci_gate.py").stat().st_mode & 0o777, 0o644)

    def test_broken_version_is_not_installed(self):
        self.install()
        before = (self.dest / "python").resolve()
        for module in ("homelab_shared/ci_gate.py", "homelab_admin/daily_summary.py", "homelab_admin/actions/port.py",
                       "homelab_deploy/kinds/compose.py", "homelab_shared/ntfy.py"):
            with self.subTest(module=module):
                file = self.repo / "python" / module
                good = file.read_text()
                file.write_text("this is not python")
                self.assertNotEqual(self.install().returncode, 0)
                self.assertEqual((self.dest / "python").resolve(), before)
                file.write_text(good)
        self.assertTrue((before / "homelab_shared" / "ci_gate.py").exists())


if __name__ == "__main__":
    unittest.main()
