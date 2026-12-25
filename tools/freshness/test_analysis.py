# Itur © 2025 by Max Noé <code@itur.cat>
# SPDX-License-Identifier: GPL-3.0-or-later
import unittest

from analysis import ClockSample, DeviceClock, Grid, Injection, Projection, Sighting, evaluate

GRID = Grid(41.4, 2.17, 5.0, 7, 15)


def judge(injections, fixes, sightings, **options):
    settings = {"scored": len(injections), "limit": 15_000, "observed_until": 1_000_000, **options}
    return evaluate(injections, fixes, sightings, **settings)


def outcomes(result):
    return [position["outcome"] for position in result["positions"]]


class EvaluateTest(unittest.TestCase):
    A, B, C = (2, 0), (3, 0), (3, 1)

    def test_latency_starts_when_the_device_obtains_the_position(self):
        result = judge([Injection(self.A, 0)], [(self.A, 900)], [Sighting(self.A, 2_800, 3_000)])
        self.assertEqual(outcomes(result), ["on_time"])
        self.assertEqual(result["positions"][0]["latency"], 2_100)

    def test_counts_late_and_missing_positions_against_the_share(self):
        result = judge(
            [Injection(self.A, 0), Injection(self.B, 2_000), Injection(self.C, 4_000)],
            [(self.A, 100), (self.B, 2_100), (self.C, 4_100)],
            [Sighting(self.A, 900, 1_000), Sighting(self.C, 19_100, 19_200)],
        )
        self.assertEqual(outcomes(result), ["on_time", "missing", "late"])
        self.assertAlmostEqual(result["on_time_share"], 1 / 3)

    def test_the_limit_is_inclusive_and_uses_the_upper_bound(self):
        at_limit = [Sighting(self.A, 14_900, 15_000)]
        self.assertEqual(outcomes(judge([Injection(self.A, 0)], [(self.A, 0)], at_limit)), ["on_time"])
        self.assertEqual(
            outcomes(judge([Injection(self.A, 0)], [(self.A, 0)], at_limit, clock_uncertainty=1)),
            ["late"],
        )

    def test_a_newer_position_is_reported_without_excusing_the_missing_one(self):
        result = judge(
            [Injection(self.A, 0), Injection(self.B, 2_000)],
            [(self.A, 100), (self.B, 2_100)],
            [Sighting(self.B, 3_000, 3_100)],
        )
        self.assertEqual(outcomes(result), ["missing", "on_time"])
        self.assertEqual(result["on_time_share"], 0.5)
        self.assertEqual(result["same_or_newer_on_time_share"], 1.0)

    def test_an_earlier_lap_never_satisfies_a_later_visit(self):
        result = judge(
            [Injection(self.A, 0), Injection(self.B, 2_000), Injection(self.A, 60_000)],
            [(self.A, 100), (self.B, 2_100), (self.A, 60_100)],
            [Sighting(self.A, 900, 1_000), Sighting(self.B, 2_900, 3_000)],
        )
        self.assertEqual(outcomes(result), ["on_time", "on_time", "missing"])

    def test_positions_the_device_never_obtained_are_reported_apart(self):
        result = judge([Injection(self.A, 0), Injection(self.B, 2_000)], [(self.B, 2_100)],
                       [Sighting(self.B, 2_900, 3_000)])
        self.assertEqual(outcomes(result), ["not_obtained", "on_time"])
        self.assertEqual(result["eligible"], 1)

    def test_a_position_not_watched_for_the_whole_limit_is_not_judged(self):
        result = judge([Injection(self.A, 0)], [(self.A, 100)], [], observed_until=10_000)
        self.assertEqual(outcomes(result), ["unobserved"])
        self.assertIsNone(result["on_time_share"])

    def test_only_scored_positions_count(self):
        result = judge([Injection(self.A, 0), Injection(self.B, 2_000)], [(self.A, 100), (self.B, 2_100)],
                       [Sighting(self.A, 900, 1_000)], scored=1)
        self.assertEqual(outcomes(result), ["on_time"])


class GeometryTest(unittest.TestCase):
    def test_every_cell_survives_the_round_trip_to_coordinates_and_pixels(self):
        projection = Projection.fit((-3, 5), (270.0, 510.0), (3, -5), (810.0, 1410.0))
        cells = GRID.cells()
        self.assertEqual(len(cells), len(set(cells)))
        for cell in cells:
            self.assertEqual(GRID.cell_at(*GRID.position(cell)), cell)
            self.assertEqual(projection.cell_at(*projection.pixel(cell)), cell)

    def test_a_point_between_cells_is_not_guessed(self):
        self.assertIsNone(Projection(500, 900, 90).cell_at(545, 900))


class DeviceClockTest(unittest.TestCase):
    def test_follows_offset_and_drift(self):
        clock = DeviceClock([ClockSample(1_000, 51_000, 5), ClockSample(2_000, 52_010, 8)])
        self.assertAlmostEqual(clock.to_host(1_500), 51_505)
        self.assertAlmostEqual(clock.to_host(3_000), 53_020)
        self.assertEqual(clock.uncertainty, 8)
        self.assertEqual(clock.drift, 10)


if __name__ == "__main__":
    unittest.main()
