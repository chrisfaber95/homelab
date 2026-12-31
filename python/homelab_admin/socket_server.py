"""The local socket, for the command line and the inbox. Everyone may ask; who it is comes from the kernel."""
import grp
import pwd
import socket
import struct
import threading

from .requests import Peer


class SocketServer:
    def __init__(self, path, handler):
        self._path, self._handler = path, handler
        path.unlink(missing_ok=True)
        self._socket = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self._socket.bind(str(path))
        path.chmod(0o666)
        self._socket.listen(8)

    def serve_forever(self):
        while True:
            connection, _ = self._socket.accept()
            threading.Thread(target=self._serve, args=(connection,), daemon=True).start()

    def _serve(self, connection):
        with connection:
            self._handler.serve(connection, peer_of(connection))


def peer_of(connection):
    credentials = connection.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i"))
    _, uid, _ = struct.unpack("3i", credentials)
    name = pwd.getpwuid(uid).pw_name
    return Peer(name, uid == 0 or name in grp.getgrnam("sudo").gr_mem)
