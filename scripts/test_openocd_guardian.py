"""Offline process-lifecycle regression. This launches only Python fake servers.
Usage: python scripts/test_openocd_guardian.py [agent.exe]
"""
import argparse
import json
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time


def fake_server(port, token, marker, delay):
    time.sleep(delay)
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", port))
        listener.listen(4)
        Path(marker + ".ready").write_text(str(__import__("os").getpid()))
        while True:
            stream, _ = listener.accept()
            with stream:
                stream.settimeout(2)
                request = bytearray()
                while True:
                    try:
                        data = stream.recv(1024)
                    except (OSError, TimeoutError):
                        break
                    if not data:
                        break
                    request.extend(data)
                    while b"\x1a" in request:
                        cmd, _, rest = request.partition(b"\x1a")
                        request = bytearray(rest)
                        if cmd == b"set edt_owner_token":
                            stream.sendall(token.encode() + b"\x1a")
                        elif cmd == b"shutdown":
                            Path(marker + ".shutdown").write_text("graceful")
                            return
                        else:
                            stream.sendall(b"\x1a")


def run_case(agent, mode, delay=0, close_stderr=False):
    with tempfile.TemporaryDirectory(prefix="edt-guardian-") as directory:
        marker = str(Path(directory) / "fake")
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0)); port = s.getsockname()[1]
        parent = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)"], creationflags=0x08000000)
        guardian = subprocess.Popen([str(agent), "--openocd-guardian", str(parent.pid), str(port), "test_owner",
            sys.executable, str(Path(__file__).resolve()), "--fake-server", str(port), "test_owner", marker, str(delay)],
            stdin=subprocess.PIPE, stderr=subprocess.PIPE, creationflags=0x08000000)
        try:
            if not delay:
                deadline = time.monotonic() + 5
                while not Path(marker + ".ready").exists() and time.monotonic() < deadline:
                    if guardian.poll() is not None: raise AssertionError("guardian exited before server startup")
                    time.sleep(0.05)
                assert Path(marker + ".ready").exists(), "fake server did not start"
            if close_stderr: guardian.stderr.close()
            if mode == "parent_death":
                parent.terminate(); parent.wait(timeout=3) # Only dummy parent, no hardware owner.
            else:
                guardian.stdin.close()
            code = guardian.wait(timeout=10)
            errors = "" if guardian.stderr.closed else guardian.stderr.read().decode(errors="replace")
            assert code == 0, errors
            assert Path(marker + ".shutdown").read_text() == "graceful", errors
            return {"mode": mode, "startup_delay": delay, "stderr_reader_closed": close_stderr,
                "guardian_exit": code, "graceful_shutdown": True}
        finally:
            if parent.poll() is None:
                parent.terminate(); parent.wait(timeout=3)
            # Never kill the guardian/server; it owns the graceful cleanup.
            if guardian.poll() is None:
                if guardian.stdin and not guardian.stdin.closed: guardian.stdin.close()
                guardian.wait(timeout=10)


if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] == "--fake-server":
        fake_server(int(sys.argv[2]), sys.argv[3], sys.argv[4], float(sys.argv[5]))
    else:
        parser = argparse.ArgumentParser()
        parser.add_argument("agent", nargs="?", default=str(Path(__file__).resolve().parents[1] / "agent/target/release/embedded-clion-agent.exe"))
        args = parser.parse_args()
        results = [run_case(Path(args.agent), "pipe_eof"), run_case(Path(args.agent), "parent_death"),
            run_case(Path(args.agent), "parent_death", 1.5), run_case(Path(args.agent), "pipe_eof", close_stderr=True)]
        print(json.dumps(results, indent=2))
