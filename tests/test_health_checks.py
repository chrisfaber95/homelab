"""homelab-health (HL-5): every check says so when its part of the box is broken.
Run: python3 -m unittest discover -s tests"""
import unittest

from health_box import HealthBox, ago


class HealthChecks(unittest.TestCase):
    def setUp(self):
        self.box = HealthBox()
        self.addCleanup(self.box.close)

    def expect(self, check, status, *words):
        code, lines = self.box.run()
        self.assertEqual(lines[check][0], status, lines[check])
        for word in words:
            self.assertIn(word, lines[check][1])
        self.assertEqual(code, 1 if any(line[0] == "FAIL" for line in lines.values()) else 0)
        # Only this check may be broken, or a test would pass for the wrong reason.
        self.assertEqual([name for name, line in lines.items() if line[0] != "OK"], [] if status == "OK" else [check])

    def test_healthy_box_is_all_ok(self):
        code, lines = self.box.run()
        self.assertEqual({name: line for name, line in lines.items() if line[0] != "OK"}, {})
        self.assertEqual(code, 0)
        self.assertEqual(set(lines), {
            "gpu", "nvidia-mod", "wired", "route", "dns", "internet", "tailscale", "ssh", "disk", "swap", "reboot", "llm",
            "deploy", "svc:app", "svc:web", "svc:forge", "webhook", "webhook-miss", "forge", "inbox", "backup",
            "backup-disk", "voice"})  # a new check needs a test for its bad state here

    # --- machine
    def test_gpu(self):
        for body, word in (("echo no driver >&2; exit 9", "no driver"), ("echo 'Other, 1000, 1, 5'", "Other"),
                           ("echo 'Test GPU, 500, 1, 5'", "500 MiB")):
            with self.subTest(word):
                self.box.program("nvidia-smi", body)
                self.expect("gpu", "FAIL", word)

    def test_kernel_without_gpu_modules(self):
        self.box.program("dpkg-query", "exit 1")
        self.expect("nvidia-mod", "FAIL", "6.8.0-1-generic")

    def test_no_wired_address(self):
        self.box.program("ip", 'case "$*" in *route*) echo "default via 10.0.0.1 dev wl0";; esac')
        self.expect("wired", "FAIL")

    def test_no_route(self):
        self.box.program("ip", 'case "$*" in *addr*) echo "2: enp1    inet 10.0.0.2/24";; esac')
        self.expect("route", "FAIL")

    def test_no_dns(self):
        self.box.program("getent", "exit 2")
        self.expect("dns", "FAIL")

    def test_no_internet(self):
        self.box.silence("https://github.com")
        self.expect("internet", "FAIL")

    def test_tailscale_not_connected(self):
        self.box.program("tailscale", """echo '{"BackendState":"NeedsLogin"}'""")
        self.expect("tailscale", "FAIL", "NeedsLogin")

    def test_nothing_on_the_ssh_port(self):
        self.box.program("ss", '[[ "$*" == *:22* ]] || echo LISTEN')
        self.expect("ssh", "FAIL")

    def test_disk_filling_up(self):
        for used, status in ((85, "WARN"), (95, "FAIL")):
            with self.subTest(used):
                self.box.program("df", f'u=50; [[ "$*" == "-P /" ]] && u={used}; '
                                       "printf 'head\\n/dev/x 100 50 50000000 %s%% /\\n' $u")
                self.expect("disk", status, f"{used}%")

    def test_no_swap(self):
        (self.box.root / "sys/proc/meminfo").write_text("SwapTotal: 0 kB\n")
        self.expect("swap", "FAIL")

    def test_reboot_waiting(self):
        (self.box.root / "sys/run/reboot-required").touch()
        (self.box.root / "sys/run/reboot-required.pkgs").write_text("libc6\n")
        self.expect("reboot", "FAIL", "libc6")

    def test_newer_kernel_installed(self):
        (self.box.root / "sys/boot/vmlinuz-6.8.0-2-generic").touch()
        self.expect("reboot", "FAIL", "6.8.0-2-generic")

    # --- services
    def test_llm_helper_silent(self):
        self.box.silence("http://127.0.0.1:8017/health")
        self.expect("llm", "FAIL", "8017")

    def test_llm_helper_that_cannot_log(self):
        self.box.answer("http://127.0.0.1:8017/health", body={"model": "small", "log": {"ok": False, "error": "no server"}})
        self.expect("llm", "WARN", "cannot write its log: no server")

    def test_failed_deploy(self):
        self.box.program("homelab-deploy", "echo 'app mislukt: build'; exit 1")
        self.expect("deploy", "FAIL", "app mislukt")

    def test_stopped_service(self):
        self.box.stopped("homelab-app-app")
        self.expect("svc:app", "FAIL", "failed")

    def test_stopped_container(self):
        self.box.app("web", "compose", running=False, running_at=ago(minutes=1), running_detail="db exited")
        self.expect("svc:web", "FAIL", "db exited")

    def test_old_container_status(self):
        self.box.app("web", "compose", running=True, running_at=ago(hours=1), running_detail="fine")
        self.expect("svc:web", "FAIL")

    def test_running_service_that_answers_with_an_error(self):
        self.box.answer("http://app/", 500)
        self.expect("svc:app", "FAIL", "runs, but http://app/ answers with HTTP 500")

    def test_running_container_that_does_not_answer(self):
        self.box.silence("http://web/")
        self.expect("svc:web", "FAIL", "http://web/ does not answer")

    def test_app_with_an_expected_status(self):
        self.box.app("app", "service", url="http://app/", status=403)
        self.expect("svc:app", "FAIL", "HTTP 200")
        self.box.answer("http://app/", 403)
        self.expect("svc:app", "OK")

    def test_webhook_receiver_stopped(self):
        self.box.stopped("webhook")
        self.expect("webhook", "FAIL")

    def test_commit_without_a_webhook(self):
        self.box.app("app", "service", last_found={"at": ago(hours=1), "sha": "a" * 40, "trigger": "poll"})
        self.expect("webhook-miss", "WARN", "app aaaaaaa")

    def test_inbox_stopped(self):
        self.box.stopped("inbox-backend")
        self.expect("inbox", "FAIL", "failed")

    # --- forge
    def test_forge_paused_for_more_than_a_day(self):
        self.box.forge(paused=True, pause_reason="allowance not read", log=[f"{ago(hours=30)} paused: allowance not read"])
        self.expect("forge", "WARN", "allowance not read")

    def test_forge_paused_since_an_unknown_time(self):
        self.box.forge(paused=True, pause_reason="limit", log=[])
        self.expect("forge", "WARN", "unknown", "limit")

    def test_forge_paused_shortly(self):
        self.box.forge(paused=True, pause_reason="limit", log=[f"{ago(hours=2)} paused: limit"])
        self.expect("forge", "OK", "limit")

    def test_forge_with_a_fault(self):
        self.box.forge(paused=True, pause_reason="no gitleaks", fault="no gitleaks", log=[f"{ago(hours=1)} fault: no gitleaks"])
        self.expect("forge", "WARN", "no gitleaks", "solved")

    def test_forge_without_a_fault(self):
        self.box.forge(paused=False, fault=None)
        self.expect("forge", "OK", "not paused")

    def test_forge_state_unreadable(self):
        self.box.answer("http://forge/api/state", 500)
        self.expect("forge", "WARN")

    # --- stored results
    def test_backup(self):
        for fields, word in (({"ok": False, "error": "disk gone"}, "disk gone"),
                             ({"ok": True, "last_ok": ago(hours=30)}, "30 uur"),
                             ({"ok": False, "last_ok": ago(hours=1), "error": "dump failed"}, "dump failed")):
            with self.subTest(word):
                self.box.write("backup.json", **fields)
                self.expect("backup", "FAIL", word)

    def test_no_backup_yet(self):
        (self.box.root / "backup.json").unlink()
        self.expect("backup", "FAIL")

    def test_backup_disk_full_or_gone(self):
        self.box.program("df", 'u=50; [[ "$*" == "-P /" ]] || u=95; printf \'head\\n/dev/x 100 50 5 %s%% /\\n\' $u')
        self.expect("backup-disk", "FAIL", "5%")
        (self.box.root / "backup").rmdir()
        self.expect("backup-disk", "FAIL")

    def test_voice_check_failed(self):
        self.box.write("voice.json", ok=False, at=ago(hours=1), calls=[{"name": "list", "ok": False, "detail": "empty"}])
        self.expect("voice", "FAIL", "list: empty")

    def test_voice_result_too_old(self):
        self.box.write("voice.json", ok=True, at=ago(hours=49), calls=[])
        self.expect("voice", "WARN", "older than 48 hours")
        self.box.config("health.conf", 'EXPECTED_GPU="Test GPU, 1000 MiB"\nDISK_WARN_PCT=80\nDISK_FAIL_PCT=90\n'
                                       "VOICE_MAX_AGE_HOURS=72\n")
        self.expect("voice", "OK")

    def test_voice_result_without_a_time(self):
        self.box.write("voice.json", ok=True, calls=[])
        self.expect("voice", "WARN")

    def test_voice_result_unreadable(self):
        self.box.write("voice.json", nonsense=1)
        self.expect("voice", "FAIL")


if __name__ == "__main__":
    unittest.main()
