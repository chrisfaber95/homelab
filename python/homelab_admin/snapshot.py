"""A copy of the firewall, network and SSH configuration from before a change, and the way back to it."""
import filecmp
import shutil

# What has to load its configuration again when a path is put back.
RELOAD = {"/etc/ufw": ["ufw", "reload"], "/etc/netplan": ["netplan", "apply"],
          "/etc/systemd/network": ["netplan", "apply"], "/etc/ssh": ["systemctl", "restart", "ssh.service"],
          "/etc/systemd/resolved.conf": ["systemctl", "restart", "systemd-resolved"],
          "/etc/systemd/resolved.conf.d": ["systemctl", "restart", "systemd-resolved"]}


class Snapshots:
    """One per change, kept until the next run of that change."""

    def __init__(self, folder, paths, changes_folder, runner):
        self._folder, self._paths, self._changes_folder, self._runner = folder, paths, changes_folder, runner

    def of(self, change):
        return Snapshot(self._folder / change, self._paths, self._changes_folder / change / "revert.sh", self._runner)


class Snapshot:
    def __init__(self, folder, paths, revert_script, runner):
        self._folder, self._paths, self._revert_script, self._runner = folder, paths, revert_script, runner

    def take(self):
        shutil.rmtree(self._folder, ignore_errors=True)
        self._folder.mkdir(parents=True)
        for path in self._paths:
            if path.exists():
                self._saved(path).parent.mkdir(parents=True, exist_ok=True)
                copy(path, self._saved(path))

    def changed(self):
        """The paths that are different now."""
        return [path for path in self._paths if path.exists() != self._saved(path).exists()
                or (path.exists() and differ(path, self._saved(path)))]

    def restore(self, revert):
        """Put back what changed and reload only that; with `revert` also run the change's revert.sh, if it has one.
        Returns errors."""
        changed = self.changed()
        for path in changed:
            if path.is_dir():
                shutil.rmtree(path)
            elif path.exists():
                path.unlink()
            if self._saved(path).exists():
                copy(self._saved(path), path)
        errors = []
        for command in unique(RELOAD[str(path)] for path in changed if str(path) in RELOAD):
            errors += self._failure(command, self._runner.run(command, timeout=300, check=False))
        if revert and self._revert_script.is_file():
            command = ["bash", str(self._revert_script)]
            errors += self._failure(command, self._runner.run_in_test_mode_too(command, timeout=300, check=False))
        return errors

    def _saved(self, path):
        return self._folder / path.relative_to("/")

    @staticmethod
    def _failure(command, done):
        code, output = done
        return [f"{' '.join(command)}: {output[-200:]}"] if code != 0 else []


def copy(source, target):
    if source.is_dir():
        shutil.copytree(source, target, symlinks=True)
    else:
        shutil.copy2(source, target)


def differ(one, other):
    if one.is_dir() != other.is_dir():
        return True
    if one.is_file():
        return not filecmp.cmp(one, other, shallow=False)
    both = filecmp.dircmp(one, other)
    return bool(both.left_only or both.right_only or both.funny_files) or \
        any(not filecmp.cmp(one / name, other / name, shallow=False) for name in both.common_files) or \
        any(differ(one / name, other / name) for name in both.common_dirs)


def unique(commands):
    seen = []
    for command in commands:
        if command not in seen:
            seen.append(command)
    return seen
