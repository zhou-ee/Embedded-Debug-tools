"""Graceful shutdown for a script-owned OpenOCD only.

Never call this for a shared CLion server. Forced termination prevents adapter
cleanup; on timeout leave the process alive and report its PID for diagnosis.
"""
import socket
import time


def graceful_openocd_shutdown(tcl_port: int = 16666, proc=None, wait_secs: float = 5.0):
    deadline = time.monotonic() + wait_secs
    error = None
    while time.monotonic() < deadline:
        if proc is not None and proc.poll() is not None:
            return
        try:
            with socket.create_connection(("127.0.0.1", tcl_port), timeout=0.5) as sock:
                sock.sendall(b"shutdown\x1a")
        except OSError as exc:
            error = exc
        if proc is None:
            return
        try:
            proc.wait(timeout=min(0.5, max(0.01, deadline - time.monotonic())))
            return
        except __import__("subprocess").TimeoutExpired:
            pass
    raise RuntimeError(f"OpenOCD graceful shutdown timed out: pid={getattr(proc, 'pid', None)} port={tcl_port}, last_error={error}; process retained")
