"""The authorized_keys file of the account a new SSH key goes to."""
import os
import pwd
from pathlib import Path


class AuthorizedKeys:
    def __init__(self, path, owner=None):
        """`owner`: (uid, gid) the file must belong to; None leaves it to whoever runs this."""
        self._path, self._owner = path, owner

    @classmethod
    def of(cls, user):
        account = pwd.getpwnam(user)
        return cls(Path(account.pw_dir) / ".ssh" / "authorized_keys", (account.pw_uid, account.pw_gid))

    def has(self, line):
        """Is this key in the file, under any name?"""
        key = line.split()[1]
        try:
            return any(key in present.split() for present in self._path.read_text().splitlines())
        except FileNotFoundError:
            return False

    def add(self, line):
        """Append one line, never overwrite, with the permissions sshd asks for."""
        folder = self._path.parent
        for path in (folder, self._path):
            if path.is_symlink():
                raise RuntimeError(f"{path} is een symlink; niets toegevoegd")
        if not folder.exists():
            folder.mkdir(mode=0o700)
            if self._owner:
                os.chown(folder, *self._owner)
        fd = os.open(self._path, os.O_RDWR | os.O_APPEND | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, "r+") as file:
            if self._owner:
                os.fchown(fd, *self._owner)
            os.fchmod(fd, 0o600)
            old = file.read()
            file.write(("\n" if old and not old.endswith("\n") else "") + line + "\n")
