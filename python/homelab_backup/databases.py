"""The PostgreSQL databases in config/backup.list. Each kind of line is a class; all of them answer the same questions."""
import os
import pwd
import re
import subprocess

NAME_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]*")
DOCKER_ACCOUNT = "deploy"  # runs the compose projects in its own rootless Docker (docs/projects.md)


class DumpError(Exception):
    """A database that is in the list could not be dumped."""


class Database:
    """A database to dump. `prefix` is how its line in backup.list starts; the words after it are the arguments."""

    prefix = None

    def __init__(self, name):
        self.name = name

    def exists(self):
        """False when the database was never made; a DumpError when that can't be found out."""
        raise NotImplementedError

    def dump_command(self):
        """The command that writes a dump in PostgreSQL's custom format to its standard output."""
        raise NotImplementedError


class LocalDatabase(Database):
    """`pg_dump: <database>`: in the box's own PostgreSQL, as its superuser over the unix socket."""

    prefix = "pg_dump:"

    def __init__(self, name):
        super().__init__(name)
        self._as_postgres = os.environ.get("PG_RUN", "runuser -u postgres --").split()

    def exists(self):
        found = _output([*self._as_postgres, "psql", "-AtXc", f"select 1 from pg_database where datname = '{self.name}'"])
        return found == "1"

    def dump_command(self):
        return [*self._as_postgres, "pg_dump", "--format=custom", "--dbname", self.name]


class ContainerDatabase(Database):
    """`docker_pg_dump: <project> <service> <user> <database>`: in a container of a compose project. pg_dump runs in
    that container, so its version always fits and the password is not needed: PostgreSQL trusts its own socket."""

    prefix = "docker_pg_dump:"

    def __init__(self, project, service, user, name):
        super().__init__(name)
        self._project, self._service, self._user = project, service, user
        self._docker = os.environ.get("DOCKER_RUN", "").split() or _docker_as(DOCKER_ACCOUNT)
        self._container = None

    def exists(self):
        """A container that isn't running is an error, not a missing database: the data is there and gets no dump."""
        self._container = _output([*self._docker, "ps", "--quiet", "--filter", "status=running",
                                   "--filter", f"label=com.docker.compose.project={self._project}",
                                   "--filter", f"label=com.docker.compose.service={self._service}"]).split("\n")[0]
        if not self._container:
            raise DumpError(f"{self.name}: container {self._project}/{self._service} is not running")
        return True

    def dump_command(self):
        return [*self._docker, "exec", self._container, "pg_dump", "--format=custom", "--username", self._user,
                "--dbname", self.name]


KINDS = (LocalDatabase, ContainerDatabase)


def database_of(line):
    """The database a line of backup.list names, or None when the line is a path."""
    for kind in KINDS:
        if line.startswith(kind.prefix):
            words = line[len(kind.prefix):].split()
            if not words or not all(NAME_RE.fullmatch(word) for word in words):
                raise DumpError(f"backup.list: not a valid line: {line!r}")
            try:
                return kind(*words)
            except TypeError:
                raise DumpError(f"backup.list: wrong number of words: {line!r}")
    return None


def _docker_as(account):
    socket = f"unix:///run/user/{pwd.getpwnam(account).pw_uid}/docker.sock"
    return ["runuser", "-u", account, "--", "env", f"DOCKER_HOST={socket}", "docker"]


def _output(command):
    done = subprocess.run(command, cwd="/", capture_output=True, text=True)
    if done.returncode != 0:
        raise DumpError(f"{command[-1][:60]}: {done.stderr.strip()}")
    return done.stdout.strip()
