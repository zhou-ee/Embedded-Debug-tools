"""Validate the two release archives and start the bundled Agent on loopback."""

import io
import json
import queue
import re
import socket
import subprocess
import tempfile
import threading
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path


READY = re.compile(rb"CLION_AGENT_READY port=(\d+) pid=(\d+) proto=(\d+) token=([0-9a-f]+)")
HANDSHAKE_TIMEOUT = 8


def archive_files(archive):
    names = [entry.filename for entry in archive.infolist() if not entry.is_dir()]
    if len(names) != len(set(names)):
        raise ValueError(f"Duplicate ZIP entries in {archive.filename}")
    damaged = archive.testzip()
    if damaged is not None:
        raise ValueError(f"Corrupt ZIP entry {damaged} in {archive.filename}")
    return set(names)


def read_plugin_descriptor(archive, version):
    jar_name = f"embedded-debug-plugin/lib/embedded-debug-plugin-{version}.jar"
    try:
        with zipfile.ZipFile(io.BytesIO(archive.read(jar_name))) as jar:
            descriptor = ET.fromstring(jar.read("META-INF/plugin.xml"))
    except (KeyError, ET.ParseError) as error:
        raise ValueError("The plugin JAR has no valid META-INF/plugin.xml") from error
    actual_version = descriptor.findtext("version")
    if actual_version != version:
        raise ValueError(f"Plugin descriptor version {actual_version!r} does not match {version}")
    return descriptor


def verify_packages(base_path, standalone_path, version, executable_name, protocol):
    jar_name = f"embedded-debug-plugin/lib/embedded-debug-plugin-{version}.jar"
    agent_name = f"embedded-debug-plugin/bin/{executable_name}"
    with zipfile.ZipFile(base_path) as base, zipfile.ZipFile(standalone_path) as standalone:
        base_files = archive_files(base)
        if jar_name not in base_files or agent_name in base_files:
            raise ValueError("The standard package must contain the versioned plugin JAR and no bundled Agent")
        if archive_files(standalone) != base_files | {agent_name}:
            raise ValueError("The standalone package has unexpected or missing files")
        for name in sorted(base_files):
            if base.read(name) != standalone.read(name):
                raise ValueError(f"Packages differ at {name}")
        read_plugin_descriptor(base, version)

        with tempfile.TemporaryDirectory(prefix="edt-release-") as folder:
            executable = Path(folder) / executable_name
            executable.write_bytes(standalone.read(agent_name))
            executable.chmod(0o755)
            verify_agent(executable, version.removeprefix("V"), protocol)

    print(f"[+] Package contents, versions and Agent handshake verified ({version})")


def verify_agent(executable, version, expected_protocol):
    result = subprocess.run(
        [str(executable), "--version"],
        capture_output=True,
        check=True,
        timeout=HANDSHAKE_TIMEOUT,
    )
    version_line = f"embedded-clion-agent {version}".encode("ascii")
    if result.stdout.strip() != version_line:
        raise ValueError(f"Bundled Agent version does not match {version}")

    with subprocess.Popen(
        [str(executable), "--host", "127.0.0.1", "--port", "0"],
        cwd=executable.parent,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
    ) as process:
        ready_lines = queue.Queue(maxsize=1)

        def read_ready():
            try:
                ready_lines.put(process.stdout.readline(1024))
            except OSError:
                ready_lines.put(b"")

        threading.Thread(target=read_ready, daemon=True).start()
        try:
            try:
                line = ready_lines.get(timeout=HANDSHAKE_TIMEOUT)
            except queue.Empty as error:
                raise ValueError("Bundled Agent did not report readiness") from error
            match = READY.fullmatch(line.strip())
            if match is None or int(match[2]) != process.pid:
                raise ValueError("Bundled Agent sent an invalid readiness signal")
            port, protocol = int(match[1]), int(match[3])
            if not 1 <= port <= 65535 or protocol != expected_protocol:
                raise ValueError("Bundled Agent reported an invalid port or unsupported protocol")

            with socket.create_connection(("127.0.0.1", port), timeout=HANDSHAKE_TIMEOUT) as conn:
                hello = {"id": 1, "method": "hello", "params": {"token": match[4].decode("ascii")}}
                conn.sendall(json.dumps(hello).encode("ascii") + b"\n")
                with conn.makefile("rb") as reader:
                    try:
                        reply = json.loads(reader.readline(4096))
                    except (UnicodeError, ValueError) as error:
                        raise ValueError("Bundled Agent sent an invalid handshake response") from error
                expected = {"proto": protocol, "name": "embedded-clion-agent", "version": version}
                if not isinstance(reply, dict) or reply.get("id") != 1 or reply.get("ok") is not True:
                    raise ValueError("Bundled Agent rejected the startup handshake")
                if reply.get("result") != expected:
                    raise ValueError("Bundled Agent handshake version or protocol does not match")
            if process.wait(timeout=HANDSHAKE_TIMEOUT) != 0:
                raise ValueError("Bundled Agent did not exit cleanly after the startup check")
        finally:
            if process.poll() is None:
                process.kill()
