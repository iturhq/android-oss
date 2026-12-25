# Itur © 2025 by Max Noé <code@itur.cat>
# SPDX-License-Identifier: GPL-3.0-or-later
"""Pure calculations of the location-freshness harness: clocks, screen decoding and verdicts."""

from __future__ import annotations

import math
from bisect import bisect_right
from dataclasses import dataclass

METRES_PER_DEGREE = 111_319.49


@dataclass(frozen=True)
class ClockSample:
    """One reading of a device's boot clock, with the host time and its uncertainty in ms."""

    device: float
    host: float
    uncertainty: float


class DeviceClock:
    """Converts a device's boot clock to host time, following linear drift between readings."""

    def __init__(self, samples: list[ClockSample]):
        if not samples:
            raise ValueError("a clock needs at least one reading")
        self.samples = sorted(samples, key=lambda sample: sample.device)
        self.uncertainty = max(sample.uncertainty for sample in samples)

    def to_host(self, device: float) -> float:
        samples = self.samples
        if len(samples) == 1:
            return device + samples[0].host - samples[0].device
        index = bisect_right([sample.device for sample in samples], device)
        first = samples[min(max(index - 1, 0), len(samples) - 2)]
        second = samples[samples.index(first) + 1]
        rate = (second.host - first.host) / (second.device - first.device)
        return first.host + (device - first.device) * rate

    @property
    def drift(self) -> float:
        offsets = [sample.host - sample.device for sample in self.samples]
        return max(offsets) - min(offsets)


@dataclass(frozen=True)
class Grid:
    """Distinguishable positions around the viewer, visited in turn along a continuous path."""

    latitude: float
    longitude: float
    pitch: float
    columns: int
    rows: int

    def cells(self) -> list[tuple[int, int]]:
        """Column and row offsets from the viewer, without the cells its own marker covers."""
        half_columns, half_rows = self.columns // 2, self.rows // 2
        path = []
        for row in range(-half_rows, half_rows + 1):
            line = range(-half_columns, half_columns + 1)
            path += [(column, row) for column in (line if row % 2 else reversed(line))]
        return [cell for cell in path if max(abs(cell[0]), abs(cell[1])) > 1]

    def position(self, cell: tuple[int, int]) -> tuple[float, float]:
        latitude = self.latitude + cell[1] * self.pitch / METRES_PER_DEGREE
        scale = METRES_PER_DEGREE * math.cos(math.radians(self.latitude))
        return latitude, self.longitude + cell[0] * self.pitch / scale

    def cell_at(self, latitude: float, longitude: float) -> tuple[int, int] | None:
        scale = METRES_PER_DEGREE * math.cos(math.radians(self.latitude))
        return _nearest(
            (longitude - self.longitude) * scale / self.pitch,
            (latitude - self.latitude) * METRES_PER_DEGREE / self.pitch,
        )


@dataclass(frozen=True)
class Projection:
    """Where grid cells are on the viewer's screen."""

    x: float
    y: float
    pixels_per_cell: float

    @classmethod
    def fit(cls, first, first_pixel, second, second_pixel) -> "Projection":
        cells = math.dist(first, second)
        if cells == 0:
            raise ValueError("calibration needs two different cells")
        scale = math.dist(first_pixel, second_pixel) / cells
        return cls(first_pixel[0] - first[0] * scale, first_pixel[1] + first[1] * scale, scale)

    def pixel(self, cell: tuple[int, int]) -> tuple[float, float]:
        return self.x + cell[0] * self.pixels_per_cell, self.y - cell[1] * self.pixels_per_cell

    def cell_at(self, x: float, y: float) -> tuple[int, int] | None:
        return _nearest((x - self.x) / self.pixels_per_cell, (self.y - y) / self.pixels_per_cell)


def _nearest(column: float, row: float) -> tuple[int, int] | None:
    """The nearest cell, or None when the point is too far from every cell to be sure."""
    cell = round(column), round(row)
    return cell if math.dist(cell, (column, row)) <= 1 / 3 else None


@dataclass(frozen=True)
class Injection:
    """One position given to the sharer, in order."""

    cell: tuple[int, int]
    sent: float


@dataclass(frozen=True)
class Sighting:
    """The marker was first seen on `cell` in a capture taken between `before` and `after`."""

    cell: tuple[int, int] | None
    before: float
    after: float


def evaluate(
    injections: list[Injection],
    fixes: list[tuple[tuple[int, int] | None, float]],
    sightings: list[Sighting],
    *,
    scored: int,
    limit: float,
    observed_until: float,
    clock_uncertainty: float = 0.0,
) -> dict:
    """Judges the first `scored` positions; later injections only supersede them.

    A position counts from the moment the sharer's device obtained it. It is on time when it was
    itself seen within `limit`; seeing a newer position instead is reported but does not count.
    All times are host milliseconds. Latencies are upper bounds: the end of the first capture
    that shows the position, plus the uncertainty of the clock conversion.
    """
    positions = []
    for index, injection in enumerate(injections):
        # The same cell returns once per lap of the grid; its next visit ends this one.
        next_visit = next(
            (later.sent for later in injections[index + 1:] if later.cell == injection.cell),
            math.inf,
        )
        obtained = min(
            (at for cell, at in fixes if cell == injection.cell and injection.sent - 1_000 <= at < next_visit),
            default=None,
        )
        seen = None
        if obtained is not None:
            seen = next(
                (s for s in sightings if s.cell == injection.cell and obtained <= s.after < next_visit),
                None,
            )
        positions.append({"index": index, "cell": injection.cell, "sent": injection.sent,
                          "obtained": obtained, "seen": seen})

    results = []
    for position in positions[:scored]:
        obtained, seen = position["obtained"], position["seen"]
        entry = {"index": position["index"], "cell": list(position["cell"]), "sent": position["sent"],
                 "obtained": obtained, "latency": None, "newer_on_time": False}
        if obtained is None:
            entry["outcome"] = "not_obtained"
        elif obtained + limit > observed_until:
            entry["outcome"] = "unobserved"
        else:
            entry["newer_on_time"] = any(
                newer["seen"] is not None
                and newer["seen"].after + clock_uncertainty - obtained <= limit
                for newer in positions[position["index"] + 1:]
            )
            if seen is None:
                entry["outcome"] = "missing"
            else:
                entry["latency"] = seen.after - obtained + clock_uncertainty
                entry["earliest"] = max(0.0, seen.before - obtained - clock_uncertainty)
                entry["outcome"] = "on_time" if entry["latency"] <= limit else "late"
        results.append(entry)

    counts = {name: sum(entry["outcome"] == name for entry in results)
              for name in ("on_time", "late", "missing", "not_obtained", "unobserved")}
    eligible = counts["on_time"] + counts["late"] + counts["missing"]
    current = sum(entry["outcome"] == "on_time" or entry["newer_on_time"] for entry in results)
    latencies = sorted(entry["latency"] for entry in results if entry["latency"] is not None)
    return {
        "eligible": eligible,
        **counts,
        "on_time_share": counts["on_time"] / eligible if eligible else None,
        "same_or_newer_on_time_share": current / eligible if eligible else None,
        "latency_ms": {
            "p50": percentile(latencies, 0.50),
            "p95": percentile(latencies, 0.95),
            "max": latencies[-1] if latencies else None,
        },
        "positions": results,
    }


def percentile(ordered: list[float], fraction: float) -> float | None:
    """Nearest-rank percentile of sorted values."""
    return ordered[max(0, math.ceil(fraction * len(ordered)) - 1)] if ordered else None
