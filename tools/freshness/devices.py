# Itur © 2025 by Max Noé <code@itur.cat>
# SPDX-License-Identifier: GPL-3.0-or-later
"""Android emulators owned by one harness run."""

from __future__ import annotations

import json
import os
import re
import socket
import subprocess
import threading
import time
from pathlib import Path

from analysis import ClockSample

SYSTEM_IMAGE = "system-images/android-35/google_apis/x86_64/"
AVD_CONFIG = {
    "PlayStore.enabled": "no",
    "abi.type": "x86_64",
    "disk.dataPartition.size": "4G",
    "hw.cpu.arch": "x86_64",
    "hw.cpu.ncore": "3",
    "hw.gps": "yes",
    "hw.keyboard": "yes",
    "hw.lcd.density": "160",
    "hw.lcd.height": "720",
    "hw.lcd.width": "1280",
    "hw.ramSize": "3072",
    "image.sysdir.1": SYSTEM_IMAGE,
    "tag.id": "google_apis",
}


def now_ms() -> float:
    """Host time: monotonic, so a clock correction cannot distort a latency."""
    return time.monotonic() * 1_000


class AndroidTools:
    """SDK commands isolated from other emulators and ADB servers on the host."""

    def __init__(self, work: Path, adb_port: int):
        self.sdk = Path(os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"])
        self.work = work
        home = work / "home"
        (home / ".android").mkdir(parents=True, exist_ok=True)
        self.avds = work / "avd"
        self.avds.mkdir(exist_ok=True)
        self.environment = {
            **os.environ,
            "HOME": str(home),
            "ANDROID_USER_HOME": str(home / ".android"),
            "ANDROID_AVD_HOME": str(self.avds),
            "ANDROID_HOME": str(self.sdk),
            "ANDROID_SDK_ROOT": str(self.sdk),
            "ANDROID_ADB_SERVER_PORT": str(adb_port),
        }
        self.adb = str(self.sdk / "platform-tools" / "adb")

    def run(self, *command: str, timeout: float = 60, check: bool = True) -> str:
        result = subprocess.run(command, env=self.environment, capture_output=True, text=True,
                                timeout=timeout, check=False)
        if check and result.returncode:
            raise RuntimeError(f"{' '.join(command)} failed: {result.stdout}{result.stderr}")
        return result.stdout

    def start_server(self) -> None:
        self.run(self.adb, "start-server")

    def stop_server(self) -> None:
        self.run(self.adb, "kill-server", check=False)


class Emulator:
    """A headless emulator that this run creates, controls and stops."""

    def __init__(self, tools: AndroidTools, name: str, port: int, logs: Path):
        self.tools, self.name, self.port, self.logs = tools, name, port, logs
        self.serial = f"emulator-{port}"
        self.process: subprocess.Popen | None = None
        self.logcat: subprocess.Popen | None = None
        self.console: socket.socket | None = None
        self.console_lock = threading.Lock()

    def start(self) -> None:
        for port in (self.port, self.port + 1):
            with socket.socket() as probe:
                if probe.connect_ex(("127.0.0.1", port)) == 0:
                    raise RuntimeError(f"port {port} is already in use")
        avd = self.tools.avds / f"{self.name}.avd"
        avd.mkdir(exist_ok=True)
        (self.tools.avds / f"{self.name}.ini").write_text(
            f"avd.ini.encoding=UTF-8\npath={avd}\ntarget=android-35\n", encoding="utf-8")
        (avd / "config.ini").write_text(
            "".join(f"{key}={value}\n" for key, value in {**AVD_CONFIG, "AvdId": self.name}.items()),
            encoding="utf-8")
        with open(self.logs / f"{self.name}-emulator.log", "w", encoding="utf-8") as log:
            self.process = subprocess.Popen(
                [str(self.tools.sdk / "emulator" / "emulator"), "-avd", self.name, "-port", str(self.port),
                 "-no-window", "-no-audio", "-no-boot-anim", "-no-snapshot", "-wipe-data",
                 "-camera-back", "none", "-camera-front", "none", "-gpu", "swiftshader_indirect"],
                env=self.tools.environment, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)

    def adb(self, *arguments: str, timeout: float = 60, check: bool = True) -> str:
        return self.tools.run(self.tools.adb, "-s", self.serial, *arguments, timeout=timeout, check=check)

    def shell(self, command: str, timeout: float = 60, check: bool = True) -> str:
        return self.adb("shell", command, timeout=timeout, check=check)

    def wait_until_booted(self, timeout: float = 240) -> None:
        deadline = time.monotonic() + timeout
        while self.shell("getprop sys.boot_completed", check=False).strip() != "1":
            if self.process.poll() is not None:
                raise RuntimeError(f"{self.name} exited while booting; see its emulator log")
            if time.monotonic() > deadline:
                raise RuntimeError(f"{self.name} did not boot in {timeout:.0f} s")
            time.sleep(1)
        with open(self.logs / f"{self.name}-logcat.txt", "w", encoding="utf-8") as log:
            self.logcat = subprocess.Popen(
                [self.tools.adb, "-s", self.serial, "logcat", "-v", "threadtime"],
                env=self.tools.environment, stdout=log, stderr=subprocess.STDOUT)
        self._open_console()

    def _open_console(self) -> None:
        console = socket.create_connection(("127.0.0.1", self.port), timeout=10)
        greeting = self._reply(console)
        token = re.search(r"'([^']+emulator_console_auth_token)'", greeting)
        if token:
            console.sendall(f"auth {Path(token[1]).read_text(encoding='utf-8').strip()}\n".encode())
            self._reply(console)
        self.console = console

    @staticmethod
    def _reply(console: socket.socket) -> str:
        text = ""
        while not re.search(r"^(OK|KO.*)\r?$", text, re.MULTILINE):
            chunk = console.recv(4096)
            if not chunk:
                raise RuntimeError("the emulator console closed")
            text += chunk.decode()
        if re.search(r"^KO", text, re.MULTILINE):
            raise RuntimeError(f"emulator console: {text.strip()}")
        return text

    def send_fix(self, latitude: float, longitude: float) -> None:
        with self.console_lock:
            self.console.sendall(f"geo fix {longitude:.8f} {latitude:.8f}\n".encode())
            self._reply(self.console)

    def silence_receiver(self) -> None:
        """Puts an idle test provider in front of the receiver; unlike switching location off, this shows no dialog."""
        self.shell("appops set com.android.shell android:mock_location allow; "
                   "cmd location providers add-test-provider gps", check=False)

    def read_clock(self, attempts: int = 8) -> ClockSample:
        """Reads the boot clock; half the shortest round trip bounds the error."""
        best = None
        for _ in range(attempts):
            before = now_ms()
            uptime = float(self.shell("cat /proc/uptime").split()[0]) * 1_000
            after = now_ms()
            # /proc/uptime has a resolution of 10 ms.
            sample = ClockSample(uptime + 5, (before + after) / 2, (after - before) / 2 + 5)
            if best is None or sample.uncertainty < best.uncertainty:
                best = sample
        return best

    def stop(self) -> None:
        if self.console:
            self.console.close()
        if self.process and self.process.poll() is None:
            self.adb("emu", "kill", check=False)
            try:
                self.process.wait(30)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(10)
        if self.logcat:
            self.logcat.terminate()
            self.logcat.wait(10)


class ClientStopped(RuntimeError):
    """A client ended, or never got as far as expected."""


class Client:
    """The device driver on one emulator, and the events it streams back."""

    def __init__(self, emulator: Emulator, role: str, runner: str, test_class: str, arguments: dict[str, str]):
        self.emulator, self.role = emulator, role
        self.runner, self.test_class, self.arguments = runner, test_class, arguments
        self.events: list[dict] = []
        self.output: list[str] = []
        self.condition = threading.Condition()
        extras = [item for key, value in arguments.items() for item in ("-e", key, value)]
        self.process = subprocess.Popen(
            [emulator.tools.adb, "-s", emulator.serial, "shell", "am", "instrument", "-w", "-r",
             "-e", "class", test_class, "-e", "freshnessRole", role, *extras, runner],
            env=emulator.tools.environment, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()

    def _read(self) -> None:
        prefix = "INSTRUMENTATION_STATUS: freshness="
        for line in self.process.stdout:
            with self.condition:
                if line.startswith(prefix):
                    self.events.append(json.loads(line[len(prefix):]))
                else:
                    self.output.append(line.rstrip())
                self.condition.notify_all()
        with self.condition:
            self.condition.notify_all()

    def wait_for(self, name: str, timeout: float) -> dict:
        deadline = time.monotonic() + timeout
        with self.condition:
            while True:
                for event in self.events:
                    if event["event"] == name:
                        return event
                remaining = deadline - time.monotonic()
                if remaining <= 0 or (self.process.poll() is not None and not self.reader.is_alive()):
                    raise ClientStopped(f"the {self.role} did not report '{name}': {self.reason}")
                self.condition.wait(min(remaining, 1))

    def named(self, *names: str) -> list[dict]:
        with self.condition:
            return [event for event in self.events if event["event"] in names]

    @property
    def reason(self) -> str:
        """The most telling line of the output so far."""
        for pattern in ("INSTRUMENTATION_RESULT: shortMsg=", "INSTRUMENTATION_STATUS: stack="):
            for line in self.output:
                if line.startswith(pattern):
                    return line.removeprefix(pattern)
        return "still running" if self.process.poll() is None else "no reason given"

    @property
    def removed(self) -> set[str]:
        return {event["what"] for event in self.named("removed")}

    def clean_up(self, timeout: float = 120) -> None:
        """Removes what a client left that ended before it could do so; its session is still on the device."""
        cleaner = Client(self.emulator, "cleanup", self.runner, self.test_class, self.arguments)
        try:
            cleaner.process.wait(timeout)
        finally:
            cleaner.reader.join(10)
            with self.condition:
                self.events += cleaner.events

    @property
    def passed(self) -> bool:
        return self.process.poll() is not None and any(line.startswith("OK (1 test)") for line in self.output)
