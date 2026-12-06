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
