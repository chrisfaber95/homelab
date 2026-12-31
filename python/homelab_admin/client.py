"""The command line's side of the socket."""
import json
import socket


class AdminClient:
    def __init__(self, path):
        self._path = path

    def ask(self, **request):
        """Returns the answer: {"ok", "text", ...}. OSError when the service isn't there."""
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as connection:
            connection.connect(str(self._path))
            connection.sendall(json.dumps(request).encode() + b"\n")
            with connection.makefile() as answer:
                return json.loads(answer.readline())
