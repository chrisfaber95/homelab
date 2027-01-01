"""Root's own clone of the homelab repo: what runs as root comes from here."""


class Clone:
    def __init__(self, folder, token_file, git_home, runner):
        self.folder = folder
        helper = ('!f() { test "$1" = get && echo username=x-access-token && '
                  f'echo "password=$(cat {token_file})"; }}; f')
        self._git = ["git", "-c", "credential.helper=", "-c", f"credential.helper={helper}", "-C", str(folder)]
        self._env = {"GIT_TERMINAL_PROMPT": "0", "HOME": git_home}
        self._runner = runner

    def git(self, *args):
        return self._runner.run_in_test_mode_too([*self._git, *args], timeout=120, env=self._env)[1]
