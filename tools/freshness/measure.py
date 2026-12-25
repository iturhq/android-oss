#!/usr/bin/env python3
# Itur © 2025 by Max Noé <code@itur.cat>
# SPDX-License-Identifier: GPL-3.0-or-later
"""Measures how long a participant's new position takes to appear on another member's map.

See README.adoc in this directory.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import secrets
import shutil
import signal
import string
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from analysis import DeviceClock, Grid, Injection, Projection, Sighting, evaluate
from devices import AndroidTools, Client, ClientStopped, Emulator, now_ms

ROOT = Path(__file__).resolve().parents[2]
TOOL = Path(__file__).resolve().parent
LOCAL_PROJECT = "itur-local"
LIMIT_MS = 15_000
REQUIRED_SHARE = 0.95
DRAIN_SECONDS = LIMIT_MS / 1_000 + 5
MAXIMUM_CAPTURE_GAP_MS = 1_000
TEST_CLASS = "cat.itur.app.freshness.FreshnessClientTest"
# The fused position approaches a distant one over about 6 s, and the viewer refreshes in between.
SETTLE_SECONDS = 10
STOP_PROPERTY = "debug.itur.freshness.stop"
# Fits the area that the application frames around a viewer who stands still, on the landscape
# screen of the emulators, with cells further apart than the size of a marker.
GRID = Grid(latitude=41.4, longitude=2.17, pitch=5.0, columns=15, rows=7)
CALIBRATION_CELLS = ((-5, 3), (5, -3), (5, 3))


def log(message: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {message}", flush=True)


class LocalBackend:
    """Firebase emulators with the fixture rules and functions of this directory."""

    def __init__(self, firebase: str, work: Path, logs: Path, source: Path):
        self.firebase, self.logs, self.source = firebase, logs, source
        self.directory = work / "backend"
        self.environment = {**os.environ, "HOME": str(work / "home"),
                            "XDG_CONFIG_HOME": str(work / "home" / ".config"),
                            "npm_config_cache": str(work / "npm-cache")}
        self.process: subprocess.Popen | None = None

    def start(self) -> None:
        shutil.copytree(self.source, self.directory, dirs_exist_ok=True)
        functions = self.directory / "functions"
        if not (functions / "node_modules").is_dir():
            subprocess.run(["npm", "install", "--no-audit", "--no-fund"], cwd=functions, check=True,
                           env=self.environment, stdout=subprocess.DEVNULL)
        log_path = self.logs / "backend.log"
        with open(log_path, "w", encoding="utf-8") as output:
            self.process = subprocess.Popen(
                [self.firebase, "emulators:start", "--project", LOCAL_PROJECT,
                 "--only", "auth,firestore,functions"],
                cwd=self.directory, env=self.environment, stdout=output, stderr=subprocess.STDOUT,
                start_new_session=True)
        deadline = time.monotonic() + 90
        while "All emulators ready" not in log_path.read_text(encoding="utf-8"):
            if self.process.poll() is not None or time.monotonic() > deadline:
                raise RuntimeError(f"the Firebase emulators did not start; see {log_path}")
            time.sleep(0.5)
        self._require_functions()

    @staticmethod
    def _require_functions() -> None:
        """The emulators report ready even when no function could be loaded."""
        for name in ("joinActivity", "leaveActivity"):
            request = urllib.request.Request(
                f"http://127.0.0.1:5001/{LOCAL_PROJECT}/us-central1/{name}", data=b'{"data": {}}',
                headers={"Content-Type": "application/json"})
            try:
                urllib.request.urlopen(request, timeout=30).close()
            except urllib.error.HTTPError as refusal:
                if refusal.code == 401:
                    continue
                raise RuntimeError(f"{name} is not served: HTTP {refusal.code}") from refusal
            raise RuntimeError(f"{name} accepted an unauthenticated request")

    @staticmethod
    def _document(path: str, method: str, body: dict | None = None) -> dict:
        request = urllib.request.Request(
            f"http://127.0.0.1:8080/v1/projects/{LOCAL_PROJECT}/databases/(default)/documents/{path}",
            data=json.dumps(body).encode() if body is not None else None, method=method,
            headers={"Authorization": "Bearer owner", "Content-Type": "application/json"})
        with urllib.request.urlopen(request, timeout=10) as response:
            return json.load(response)

    def create_activity(self) -> str:
        activity = "".join(secrets.choice(string.ascii_letters + string.digits) for _ in range(20))
        created = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        self._document(f"activities/{activity}", "PATCH", {"fields": {
            "id": {"stringValue": activity},
            "organizerId": {"stringValue": "freshness-organiser"},
            "participantIds": {"arrayValue": {}},
            "status": {"stringValue": "ONGOING"},
            "createdOn": {"timestampValue": created},
            "startTime": {"timestampValue": created},
            "listed": {"booleanValue": False},
        }})
        return activity

    def leftovers(self, activity: str) -> dict:
        members = self._document(f"activities/{activity}", "GET")["fields"]["participantIds"]["arrayValue"]
        return {"participants": len(members.get("values", [])),
                "positions": len(self._document("locations", "GET").get("documents", []))}

    def stall(self, seconds: float) -> None:
        """Freezes the Firestore emulator, so that requests queue instead of failing."""
        listening = subprocess.run(["ss", "-ltnpH", "sport = :8080"], capture_output=True, text=True, check=True)
        process = int(re.search(r"pid=(\d+)", listening.stdout)[1])
        os.kill(process, signal.SIGSTOP)
        try:
            time.sleep(seconds)
        finally:
            os.kill(process, signal.SIGCONT)

    def stop(self) -> None:
        if self.process and self.process.poll() is None:
            self.process.send_signal(signal.SIGINT)
            try:
                self.process.wait(30)
            except subprocess.TimeoutExpired:
                os.killpg(self.process.pid, signal.SIGKILL)


class Walk:
    """Feeds both receivers once a second, as a real receiver would report."""

    def __init__(self, sharer: Emulator, viewer: Emulator, viewer_has_fixes: bool):
        self.sharer, self.viewer = sharer, viewer
        self.viewer_has_fixes = viewer_has_fixes
        self.cell = CALIBRATION_CELLS[0]
        self.stopped = threading.Event()
        self.failure: Exception | None = None
        self.thread = threading.Thread(target=self._repeat, daemon=True)

    def start(self) -> None:
        self.thread.start()

    def _repeat(self) -> None:
        try:
            while not self.stopped.wait(1):
                self.sharer.send_fix(*GRID.position(self.cell))
                if self.viewer_has_fixes:
                    self.viewer.send_fix(GRID.latitude, GRID.longitude)
        except Exception as failure:  # Reported by the measuring thread.
            self.failure = failure

    def move_to(self, cell: tuple[int, int]) -> Injection:
        if self.failure:
            raise self.failure
        self.cell = cell
        injection = Injection(cell, now_ms())
        self.sharer.send_fix(*GRID.position(cell))
        return injection

    def stop(self) -> None:
        self.stopped.set()
        if self.thread.is_alive():
            self.thread.join(5)


def apk_paths(flavour: str) -> tuple[Path, Path]:
    outputs = ROOT / "app" / "build" / "outputs" / "apk"
    application = outputs / flavour / "debug" / f"app-{flavour}-debug.apk"
    driver = outputs / "androidTest" / flavour / "debug" / f"app-{flavour}-debug-androidTest.apk"
    for path in (application, driver):
        if not path.is_file():
            raise SystemExit(f"Missing {path.relative_to(ROOT)}; build it first (see README.adoc)")
    return application, driver


def firebase_project(tools: AndroidTools, application: Path) -> str:
    aapt = sorted((tools.sdk / "build-tools").glob("*/aapt2"))[-1]
    resources = tools.run(str(aapt), "dump", "resources", str(application))
    match = re.search(r"string/project_id\s+\(\) \"([^\"]+)\"", resources)
    if not match:
        raise SystemExit("The application does not name a Firebase project")
    return match[1]


def package_name(tools: AndroidTools, application: Path) -> str:
    aapt = sorted((tools.sdk / "build-tools").glob("*/aapt2"))[-1]
    return tools.run(str(aapt), "dump", "packagename", str(application)).strip()


class NothingAppeared(RuntimeError):
    """The viewer's map did not show the sharer, so there is nothing to time."""


def release(walk: Walk, clients: dict[str, Client]) -> None:
    """Lets the clients leave and remove their data. Also runs after a failure or an interruption."""
    walk.stop()
    running = [client for client in clients.values() if client.process.poll() is None]
    if running:
        log("leaving the activity")
    # A fix that arrives while the application leaves would write a new position.
    for client in running:
        client.emulator.silence_receiver()
    time.sleep(3 if running else 0)
    for client in running:
        client.emulator.shell(f"setprop {STOP_PROPERTY} 1", check=False)
    for client in running:
        try:
            client.process.wait(180)
            client.reader.join(10)
        except subprocess.TimeoutExpired:
            log(f"the {client.role} did not finish")
    for client in clients.values():
        if client.named("signed-in") and "account" not in client.removed:
            log(f"cleaning up after the {client.role}")
            try:
                client.clean_up()
            except subprocess.TimeoutExpired:
                log(f"the data of the {client.role} may still be in the project")


def calibrate(walk: Walk, viewer: Client) -> Projection:
    """Finds the scale of the viewer's map from two positions and checks it with a third."""
    pixels = []
    for cell in CALIBRATION_CELLS:
        seen = len(viewer.named("marker")) if pixels else 0
        walk.move_to(cell)
        moved = time.monotonic()
        rested_since = float("inf")
        while True:
            time.sleep(0.2)
            if walk.failure:
                raise walk.failure
            if viewer.process.poll() is not None:
                raise ClientStopped(f"the viewer stopped: {viewer.reason}")
            markers = viewer.named("marker")
            if len(markers) > seen:
                seen = len(markers)
                # The last small steps towards the previous cell are not an arrival at this one.
                if not pixels or math.dist(pixels[-1], (markers[-1]["x"], markers[-1]["y"])) > 2 * markers[-1]["spread"]:
                    rested_since = time.monotonic()
            elif time.monotonic() - rested_since > SETTLE_SECONDS:
                break
            if time.monotonic() - moved > LIMIT_MS / 1_000 + 45:
                raise NothingAppeared("the sharer did not appear, or did not come to rest, on the viewer's map")
        pixels.append((markers[-1]["x"], markers[-1]["y"]))
    projection = Projection.fit(CALIBRATION_CELLS[0], pixels[0], CALIBRATION_CELLS[1], pixels[1])
    expected = projection.pixel(CALIBRATION_CELLS[2])
    error = ((expected[0] - pixels[2][0]) ** 2 + (expected[1] - pixels[2][1]) ** 2) ** 0.5
    if error > projection.pixels_per_cell / 8:
        raise RuntimeError(f"the map scale is inconsistent: markers at {pixels}")
    log(f"calibrated: {projection.pixels_per_cell:.1f} px per {GRID.pitch:g} m, check error {error:.1f} px")
    return projection


def measure(options, project: str, flavour: str, backend: LocalBackend | None, run: Path,
            tools: AndroidTools) -> dict:
    application, driver = apk_paths(flavour)
    package = package_name(tools, application)
    emulators = {role: Emulator(tools, f"freshness-{role}", port, run)
                 for role, port in (("sharer", options.port), ("viewer", options.port + 2))}
    sharer, viewer = emulators["sharer"], emulators["viewer"]
    clients: dict[str, Client] = {}
    walk = Walk(sharer, viewer, viewer_has_fixes=True)
    stall: threading.Thread | None = None

    def prepare(emulator: Emulator) -> None:
        emulator.wait_until_booted()
        emulator.adb("install", "-r", "-g", str(application), timeout=180)
        emulator.adb("install", "-r", "-g", "-t", str(driver), timeout=180)
        emulator.shell(f"settings put global stay_on_while_plugged_in 3; setprop {STOP_PROPERTY} 0; "
                       "cmd location set-location-enabled true; wm dismiss-keyguard")

    try:
        log("starting the emulators")
        tools.start_server()
        for emulator in emulators.values():
            emulator.start()
        if backend:
            backend.start()
        with ThreadPoolExecutor() as pool:
            list(pool.map(prepare, emulators.values()))
        activity = options.activity or backend.create_activity()
        walk.start()

        log("joining the activity")
        arguments = {"freshnessActivity": activity, "freshnessProject": project}
        for role, emulator in emulators.items():
            clients[role] = Client(emulator, role, f"{package}.test/cat.itur.app.freshness.FreshnessRunner",
                                   TEST_CLASS, arguments)
        for client in clients.values():
            client.wait_for("ready", 180)
        projection = calibrate(walk, clients["viewer"])
        if not options.viewer_fixes:
            walk.viewer_has_fixes = False
            viewer.silence_receiver()

        clocks = {role: [emulator.read_clock()] for role, emulator in emulators.items()}
        log(f"sending {options.positions} positions, one every {options.interval:g} s")
        if options.stall:
            after, seconds = options.stall
            stall = threading.Timer(after, backend.stall, (seconds,))
            stall.start()
        # Backwards, so that the walk continues close to the last calibration position: the fused
        # position passes through others on its way to a distant one.
        path = GRID.cells()[::-1]
        injections = []
        start = time.monotonic()
        # One more position than is scored, so that the last scored one is superseded like the rest.
        for index in range(options.positions + 1):
            time.sleep(max(0.0, start + index * options.interval - time.monotonic()))
            injections.append(walk.move_to(path[index % len(path)]))
        time.sleep(DRAIN_SECONDS)
        observed_until = now_ms()
        if stall:
            stall.join()
        for role, emulator in emulators.items():
            clocks[role].append(emulator.read_clock())
        screenshot(viewer, run / "viewer.png")

        release(walk, clients)
        leftovers = backend.leftovers(activity) if backend else None
    except (NothingAppeared, ClientStopped) as failure:
        screenshot(viewer, run / "viewer.png")
        release(walk, clients)
        return {
            "valid": False,
            "problems": [str(failure), *client_problems(clients)],
            "meets_target": None,
            "positions_obtained_by_sharer": len(clients["sharer"].named("fix")),
            "markers_seen_by_viewer": len(clients["viewer"].named("marker")),
            **client_facts(clients),
            "leftovers": backend.leftovers(activity) if backend else None,
        }
    finally:
        release(walk, clients)
        for role, client in clients.items():
            (run / f"{role}-events.jsonl").write_text(
                "".join(json.dumps(event) + "\n" for event in client.named(*{e["event"] for e in client.events})),
                encoding="utf-8")
            (run / f"{role}-instrumentation.txt").write_text("\n".join(client.output), encoding="utf-8")
        with ThreadPoolExecutor() as pool:
            list(pool.map(Emulator.stop, emulators.values()))

    return report(options, run, injections, clients, projection,
                  {role: DeviceClock(samples) for role, samples in clocks.items()},
                  observed_until, leftovers)


def screenshot(emulator: Emulator, path: Path) -> None:
    with open(path, "wb") as image:
        subprocess.run([emulator.tools.adb, "-s", emulator.serial, "exec-out", "screencap", "-p"],
                       env=emulator.tools.environment, stdout=image, check=True, timeout=30)


def client_problems(clients: dict[str, Client]) -> list[str]:
    return [f"the {role} did not finish cleanly" for role, client in clients.items() if not client.passed] + [
        f"data of the {role} is still in the project: {client.named('remove-failed')}"
        for role, client in clients.items() if client.named("signed-in") and "account" not in client.removed]


def client_facts(clients: dict[str, Client]) -> dict:
    return {
        "accounts": {role: event["account"] for role, client in clients.items()
                     for event in client.named("signed-in")},
        "application_exit_completed": {role: event["completed"] for role, client in clients.items()
                                       for event in client.named("application-exit")},
    }


def report(options, run: Path, injections, clients, projection, clocks, observed_until, leftovers) -> dict:
    fixes = [(GRID.cell_at(event["latitude"], event["longitude"]), clocks["sharer"].to_host(event["obtained"]))
             for event in clients["sharer"].named("fix")]
    sightings, undecoded = [], 0
    for event in clients["viewer"].named("marker", "marker-gone"):
        cell = projection.cell_at(event["x"], event["y"]) if event["event"] == "marker" else None
        before, after = (clocks["viewer"].to_host(event[key]) for key in ("before", "after"))
        if injections[0].sent <= after <= observed_until:
            undecoded += event["event"] == "marker" and cell is None
            sightings.append(Sighting(cell, before, after))
    result = evaluate(injections, fixes, sightings, scored=options.positions, limit=LIMIT_MS,
                      observed_until=observed_until,
                      clock_uncertainty=sum(clock.uncertainty for clock in clocks.values()))
    gaps = [event["longestGap"] for event in clients["viewer"].named("captures")
            if injections[0].sent <= clocks["viewer"].to_host(event["at"]) <= observed_until]
    problems = []
    if not gaps or max(gaps) > MAXIMUM_CAPTURE_GAP_MS:
        problems.append(f"the viewer's screen went unread for {max(gaps, default=0)} ms")
    if undecoded:
        problems.append(f"{undecoded} marker positions matched no cell")
    if result["unobserved"]:
        problems.append(f"{result['unobserved']} positions were not watched for the whole limit")
    if not result["eligible"]:
        problems.append("the sharer's device obtained no position")
    problems += client_problems(clients)
    if leftovers and any(leftovers.values()):
        problems.append(f"data was left behind: {leftovers}")
    (run / "timeline.json").write_text(json.dumps({
        "injections": [vars(item) for item in injections], "fixes": fixes,
        "sightings": [vars(item) for item in sightings],
        "clocks": {role: [vars(sample) for sample in clock.samples] for role, clock in clocks.items()},
        "projection": vars(projection),
    }, indent=1), encoding="utf-8")
    share = result["on_time_share"]
    return {
        "valid": not problems,
        "problems": problems,
        "meets_target": share >= REQUIRED_SHARE if share is not None and not problems else None,
        "clock_uncertainty_ms": {role: round(clock.uncertainty, 1) for role, clock in clocks.items()},
        "clock_drift_ms": {role: round(clock.drift, 1) for role, clock in clocks.items()},
        "longest_capture_gap_ms": max(gaps, default=None),
        **client_facts(clients),
        "leftovers": leftovers,
        **result,
    }


def digest(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def stall_window(text: str) -> tuple[float, float]:
    after, seconds = text.split(":")
    return float(after), float(seconds)


def parse_arguments() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("--positions", type=int, default=30, help="positions to score (default: %(default)s)")
    common.add_argument("--interval", type=float, default=2.0, help="seconds between positions (default: %(default)s)")
    common.add_argument("--viewer-fixes", action=argparse.BooleanOptionalAction, default=True,
                        help="whether the viewer's own receiver keeps reporting; without it only the periodic refresh remains")
    common.add_argument("--work", type=Path, default=ROOT / "build" / "freshness", help="ignored working directory")
    common.add_argument("--port", type=int, default=5570, help="first of four emulator ports (default: %(default)s)")
    common.add_argument("--adb-port", type=int, default=5147, help="port of the harness's own ADB server")
    modes = parser.add_subparsers(dest="mode", required=True)
    local = modes.add_parser("local", parents=[common], help="qualify the harness against Firebase emulators")
    local.add_argument("--firebase", default="firebase", help="Firebase CLI to run")
    local.add_argument("--backend", type=Path, default=TOOL / "backend",
                       help="emulator configuration to use instead of the fixture, such as one with a deployment's rules")
    local.add_argument("--stall", type=stall_window, metavar="AFTER:SECONDS",
                       help="freeze the backend during the run, to prove that late positions are counted")
    deployed = modes.add_parser("deployed", parents=[common], help="measure a deployed test project")
    deployed.add_argument("--project", required=True, help="Firebase project that the prod build must target")
    deployed.add_argument("--activity", required=True, help="ongoing activity prepared for this run")
    deployed.add_argument("--confirm-hosted-traffic", action="store_true", required=True,
                          help="confirm that traffic to this project is permitted")
    options = parser.parse_args()
    if options.positions < 1 or options.interval <= 0:
        parser.error("positions and interval must be positive")
    if options.positions >= len(GRID.cells()) and options.interval * len(GRID.cells()) < 2 * DRAIN_SECONDS:
        parser.error("the interval is too short to tell a repeated position from a late one")
    return options


def main() -> int:
    options = parse_arguments()
    local = options.mode == "local"
    flavour = "local" if local else "prod"
    if local:
        options.activity = None
    else:
        options.stall = None
    work = options.work.resolve()
    tools = AndroidTools(work, options.adb_port)
    application, driver = apk_paths(flavour)
    expected = LOCAL_PROJECT if local else options.project
    actual = firebase_project(tools, application)
    if actual != expected:
        raise SystemExit(f"The build targets Firebase project {actual}, not {expected}; nothing was started")
    digests = {"application_sha256": digest(application), "driver_sha256": digest(driver)}
    run = work / "runs" / f"{time.strftime('%Y%m%dT%H%M%S')}-{os.getpid()}"
    run.mkdir(parents=True)
    backend = LocalBackend(options.firebase, work, run, options.backend) if local else None
    started = time.time()
    try:
        result = measure(options, expected, flavour, backend, run, tools)
    finally:
        if backend:
            backend.stop()
        tools.stop_server()
    result = {
        "environment": "local emulators; not evidence about a deployed system" if local else f"deployed: {expected}",
        "revision": subprocess.run(["git", "rev-parse", "HEAD"], cwd=ROOT, capture_output=True, text=True,
                                   check=True).stdout.strip(),
        **digests,
        "positions_requested": options.positions,
        "interval_seconds": options.interval,
        "viewer_fixes": options.viewer_fixes,
        "stall": options.stall,
        "duration_seconds": round(time.time() - started, 1),
        **result,
    }
    (run / "result.json").write_text(json.dumps(result, indent=1), encoding="utf-8")
    print(json.dumps({key: value for key, value in result.items() if key != "positions"}, indent=1))
    log(f"evidence: {run}")
    return 0 if result["valid"] else 2


if __name__ == "__main__":
    sys.exit(main())
