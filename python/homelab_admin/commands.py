"""Running commands: always as a list of arguments, never through a shell."""
import subprocess

PATH = "/usr/sbin:/usr/bin:/sbin:/bin"


class CommandRunner:
    def run(self, command, timeout=1800, env=None, check=True):
        """Returns (exit code, output). With `check` an exit code other than 0 is a RuntimeError."""
        done = subprocess.run(command, capture_output=True, text=True, timeout=timeout,
                              env={"PATH": PATH, "LANG": "C.UTF-8", **(env or {})})
        output = (done.stdout + done.stderr).strip()
        if check and done.returncode != 0:
            last = " | ".join(output.splitlines()[-3:])
            raise RuntimeError(f"{' '.join(command[:3])} gaf exit {done.returncode}: {last}")
        return done.returncode, output

    def run_in_test_mode_too(self, command, **options):
        """For what only reads, for git in the clone, and for the changes and scripts themselves: a test wants to see
        those really run (PretendMachine)."""
        return self.run(command, **options)
