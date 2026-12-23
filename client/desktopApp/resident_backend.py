"""Private pipe-controlled launcher for the Windows desktop app, not a service CLI."""

from __future__ import annotations

import os
from pathlib import Path
import socket
import sys
import threading

HOST = "127.0.0.1"
PORT = 8000


def main() -> int:
    root = Path(__file__).resolve().parents[2]
    if (
        sys.platform != "win32"
        or sys.version_info[:2] != (3, 11)
        or Path(sys.prefix).resolve() != (root / ".venv").resolve()
        or Path.cwd().resolve() != root
        or sys.stdin.isatty()
        or os.read(sys.stdin.fileno(), 1) != b"S"
    ):
        return 20

    stopped = threading.Event()

    def watch_owner() -> None:
        # EOF on this private pipe also covers an unexpected desktop exit.
        try:
            os.read(sys.stdin.fileno(), 1)
        finally:
            stopped.set()

    threading.Thread(target=watch_owner, daemon=True).start()
    # Only a fixed readiness marker goes to the desktop. Backend output is discarded.
    control_out = os.dup(sys.stdout.fileno())
    os.dup2(sys.stderr.fileno(), sys.stdout.fileno())
    sys.path.insert(0, str(root))  # Python -I: only the explicitly selected project.
    import uvicorn
    from server.app import create_app
    from server.config import load_settings

    try:
        settings = load_settings(
            load_env_file=False, backend_host=HOST, backend_port=PORT, api_auth_mode="bearer"
        )
        if settings.validate_runtime_security() != "bearer":
            return 21
    except ValueError:
        return 21

    class ManagedServer(uvicorn.Server):
        async def on_tick(self, counter: int) -> bool:
            return stopped.is_set() or await super().on_tick(counter)

        async def startup(self, sockets=None):
            await super().startup(sockets=sockets)
            if self.started and not self.should_exit and not stopped.is_set():
                try:
                    os.write(control_out, b"MUZIMI_READY\n")
                except OSError:
                    self.should_exit = True

    # Hold the same exclusive socket through startup. No probe, takeover or fallback port.
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        try:
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            listener.bind((HOST, PORT))
        except OSError:
            return 22

        server = ManagedServer(uvicorn.Config(
            create_app(settings), host=HOST, port=PORT, workers=1, proxy_headers=False,
            access_log=False, timeout_graceful_shutdown=15,
        ))

        if not stopped.is_set():
            server.run(sockets=[listener])
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
