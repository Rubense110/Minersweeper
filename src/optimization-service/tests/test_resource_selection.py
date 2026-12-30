import tempfile
import unittest
from pathlib import Path

from api.resource_selection import select_worker_resources
from preprocessing_constraints import XesProfile, read_xes_profile


class ResourceSelectionTests(unittest.TestCase):
    def config(self, *, workers=8, ceiling="4096m", adaptive=True, population=16, count=64):
        return {
            "n_workers": workers,
            "population_size": population,
            "max_evaluations": count,
            "prom_resource_settings": {"worker_heap": ceiling, "adaptive_worker_heap": adaptive, "effective_cpus": 8},
        }

    def test_scanner_reports_features_without_changing_variant_bounds(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "anything.xes"
            path.write_text('<log><trace><event><string key="concept:name" value="A"/></event>'
                            '<event/></trace><trace/></log>')
            profile = read_xes_profile(str(path))
            self.assertEqual((2, 2, 100), (profile.event_count, profile.trace_count, profile.variant_minimum))
            self.assertEqual(path.stat().st_size, profile.size_bytes)

    def test_dense_workloads_get_more_heap_without_identifier_based_rules(self):
        small = XesProfile("x", 10, 4_000_000, 20_000, 1_000)
        dense = XesProfile("x", 10, small.size_bytes, 1_000_000, 90_000)
        one = select_worker_resources(self.config(), small, "replay-token")
        two = select_worker_resources(self.config(), dense, "replay-token")
        self.assertEqual((4, 512), (one["workers"], one["worker_heap_mib"]))
        self.assertGreater(two["worker_heap_mib"], one["worker_heap_mib"])

    def test_token_replay_profiles_with_and_without_packed_support(self):
        for size, events, traces, legacy, packed in (
            (1, 2_351, 819, 512, 512),
            (71, 262_200, 13_087, 1024, 512),
            (167, 451_359, 100_000, 1280, 768),
            (553, 1_202_267, 31_509, 3072, 1536),
        ):
            xes = XesProfile("x", 10, size * 1024**2, events, traces)
            for flag in (None, False, True):
                with self.subTest(size=size, flag=flag):
                    config = self.config()
                    if flag is not None:
                        config["prom_resource_settings"]["packed_xes_enabled"] = flag
                    choice = select_worker_resources(config, xes, "replay-token")
                    self.assertEqual(packed if flag else legacy, choice["worker_heap_mib"])

    def test_expanded_pool_only_applies_within_packed_replay_budget(self):
        for workers in (2, 4):
            config = self.config(workers=workers)
            config["prom_resource_settings"].update(
                packed_xes_enabled=True, full_heap_workers=workers // 2, packed_worker_heap_mib=1536,
            )
            large = XesProfile("x", 10, 553 * 1024**2, 1_202_267, 31_509)
            larger = XesProfile("x", 10, 800 * 1024**2, 1_202_267, 31_509)
            for xes, mode, expected in (
                (large, "replay-token", workers),
                (larger, "replay-token", workers // 2),
                (large, "alignment", workers // 2),
                (None, "replay-token", workers // 2),
            ):
                self.assertEqual(expected, select_worker_resources(config, xes, mode)["workers"])

    def test_cpu_limit_applies_to_packed_and_full_heap_workers(self):
        config = self.config()
        config["prom_resource_settings"].update(
            effective_cpus=6, packed_xes_enabled=True, full_heap_workers=4, packed_worker_heap_mib=1536,
        )
        for size, mode in ((100, "replay-token"), (800, "replay-token"), (100, "alignment")):
            with self.subTest(size=size, mode=mode):
                profile = XesProfile("x", 10, size * 1024**2, 100_000, 1_000)
                self.assertEqual(3, select_worker_resources(config, profile, mode)["workers"])

    def test_packed_flag_keeps_full_heap_for_alignment(self):
        config = self.config()
        config["prom_resource_settings"]["packed_xes_enabled"] = True
        xes = XesProfile("x", 10, 4_000_000, 20_000, 1_000)
        choice = select_worker_resources(config, xes, "alignment")
        self.assertIsNone(choice["worker_heap_mib"])

    def test_small_job_and_fixed_heap_respect_deployment(self):
        choice = select_worker_resources(self.config(adaptive=False, population=2), None, "replay-token")
        self.assertEqual(2, choice["workers"])
        self.assertIsNone(choice["worker_heap_mib"])

    def test_null_population_uses_the_pool_and_evaluation_budget(self):
        choice = select_worker_resources(self.config(population=None, count=3), None, "replay-token")
        self.assertEqual(3, choice["workers"])

    def test_concurrency_scales_with_the_available_cpus(self):
        config = self.config(workers=16)
        config["prom_resource_settings"]["effective_cpus"] = 16
        self.assertEqual(8, select_worker_resources(config, None, "replay-token")["workers"])

    def test_excess_estimate_produces_an_actionable_error(self):
        xes = XesProfile("x", 10, 360_000_000, 1_000_000, 20_000)
        with self.assertRaisesRegex(ValueError, "can provide 1024 MiB"):
            select_worker_resources(self.config(ceiling="1024m"), xes, "replay-token")
