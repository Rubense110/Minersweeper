import unittest

import numpy as np
from pymoo.decomposition.asf import ASF

import test_support  # Configure isolation before importing application modules.

from model_selection import ModelSelectionUnavailable, normalize_slider_weights, select_weighted_model


class ModelSelectionTest(unittest.TestCase):
    def test_normalize_slider_weights_defaults_missing_metrics_to_fifty(self):
        slider_weights, normalized = normalize_slider_weights(
            ["fitness", "precision", "simplicity"],
            {"fitness": 80},
        )

        self.assertEqual({"fitness": 80.0, "precision": 50.0, "simplicity": 50.0}, slider_weights)
        self.assertAlmostEqual(80.0 / 180.0, normalized["fitness"])
        self.assertAlmostEqual(50.0 / 180.0, normalized["precision"])
        self.assertAlmostEqual(50.0 / 180.0, normalized["simplicity"])

    def test_normalize_slider_weights_uses_uniform_distribution_when_all_are_zero(self):
        slider_weights, normalized = normalize_slider_weights(
            ["fitness", "precision"],
            {"fitness": 0, "precision": 0},
        )

        self.assertEqual({"fitness": 0.0, "precision": 0.0}, slider_weights)
        self.assertEqual({"fitness": 0.5, "precision": 0.5}, normalized)

    def test_select_weighted_model_returns_best_candidate_using_asf(self):
        experiment = {
            "experiment_id": "exp-1",
            "metrics": ["fitness", "precision"],
        }
        solutions = [
            {"solution_id": 1, "objectives": [-0.80, -0.70], "is_pareto": True},
            {"solution_id": 2, "objectives": [-0.90, -0.40], "is_pareto": True},
            {"solution_id": 3, "objectives": [-0.30], "is_pareto": True},
        ]

        payload = select_weighted_model(
            experiment=experiment,
            solutions=solutions,
            raw_weights={"fitness": 80, "precision": 20},
            scope="pareto",
        )

        expected_matrix = np.asarray([[-0.80, -0.70], [-0.90, -0.40]], dtype=float)
        ideal = expected_matrix.min(axis=0)
        nadir = expected_matrix.max(axis=0)
        normalized = (expected_matrix - ideal) / np.where((nadir - ideal) != 0.0, (nadir - ideal), 1.0)
        expected_score = float(ASF().do(normalized, 1.0 / np.asarray([0.8, 0.2], dtype=float))[1])

        self.assertEqual("exp-1", payload["experiment_id"])
        self.assertEqual("pareto", payload["scope"])
        self.assertEqual("asf", payload["selection_method"])
        self.assertEqual(2, payload["candidate_count"])
        self.assertEqual(2, payload["selected_solution_id"])
        self.assertAlmostEqual(expected_score, payload["scalarized_objective"])
        self.assertEqual(ideal.tolist(), payload["approx_ideal"])
        self.assertEqual(nadir.tolist(), payload["approx_nadir"])

    def test_select_weighted_model_rejects_experiment_without_metrics(self):
        with self.assertRaises(ModelSelectionUnavailable):
            select_weighted_model(
                experiment={"experiment_id": "exp-1", "metrics": []},
                solutions=[{"solution_id": 1, "objectives": [-0.8]}],
                raw_weights={"fitness": 80},
                scope="pareto",
            )

    def test_select_weighted_model_rejects_when_no_valid_candidates_exist(self):
        with self.assertRaises(ModelSelectionUnavailable):
            select_weighted_model(
                experiment={"experiment_id": "exp-1", "metrics": ["fitness", "precision"]},
                solutions=[{"solution_id": 1, "objectives": [-0.8]}],
                raw_weights={"fitness": 80},
                scope="pareto",
            )

    def test_select_weighted_model_excludes_explicitly_infeasible_v2_candidates(self):
        payload = select_weighted_model(
            experiment={"experiment_id": "exp-1", "metrics": ["fitness", "precision"]},
            solutions=[
                {"solution_id": 1, "objectives": [-0.8, -0.8], "is_feasible": True},
                {"solution_id": 2, "objectives": [-1.0, -1.0], "is_feasible": False},
            ],
            raw_weights={"fitness": 50, "precision": 50},
            scope="all",
        )

        self.assertEqual(1, payload["candidate_count"])
        self.assertEqual(1, payload["selected_solution_id"])


    def test_select_weighted_model_tolerates_zero_slider_weight_for_asf(self):
        payload = select_weighted_model(
            experiment={"experiment_id": "exp-1", "metrics": ["fitness", "precision"]},
            solutions=[
                {"solution_id": 1, "objectives": [-0.9, -0.5]},
                {"solution_id": 2, "objectives": [-0.6, -0.9]},
            ],
            raw_weights={"fitness": 100, "precision": 0},
            scope="pareto",
        )

        self.assertEqual("asf", payload["selection_method"])
        self.assertEqual(1, payload["selected_solution_id"])

    def test_select_weighted_model_excludes_errors_before_normalizing_objectives(self):
        for failure in ({"evaluation_error": "invalid metric"}, {"evaluation_error": ""}, {"evaluation_status": "error"}):
            for scope in ("all", "pareto"):
                with self.subTest(failure=failure, scope=scope):
                    failed = {"solution_id": 2, "objectives": [-1.0, -1.0], "is_feasible": True, **failure}
                    payload = select_weighted_model(
                        experiment={"experiment_id": "exp-1", "metrics": ["fitness", "precision"]},
                        solutions=[{"solution_id": 1, "objectives": [-0.5, -0.5]}, failed],
                        raw_weights={}, scope=scope,
                    )
                    self.assertEqual(1, payload["selected_solution_id"])
                    self.assertEqual(1, payload["candidate_count"])
                    self.assertEqual([-0.5, -0.5], payload["approx_ideal"])
                    with self.assertRaises(ModelSelectionUnavailable):
                        select_weighted_model(
                            experiment={"experiment_id": "exp-1", "metrics": ["fitness", "precision"]},
                            solutions=[failed], raw_weights={}, scope=scope,
                        )

    def test_select_weighted_model_evaluates_v2_bpmn_constraints(self):
        from familiarity import YINYANG_RULE

        experiment = {
            "experiment_id": "exp-v2",
            "metrics": ["fitness", "precision"],
            "constraints": [YINYANG_RULE, {"metric": "bpmn_nodes", "operator": "<=", "value": 31}],
        }
        good = {
            "solution_id": 1,
            "objectives": [-0.9, -0.8],
            "is_feasible": True,
            "metrics": {
                "elc": 289.96, "cfc": 20, "transitions": 40,
                "bpmn_elc": 43.06, "bpmn_cfc_yinyang": 10, "bpmn_flows": 25, "bpmn_nodes": 22,
            },
            "familiarity": {"mode": "yinyang_bpmn", "status": "computed", "classification": "GOOD"},
        }
        too_large = {
            "solution_id": 2,
            "objectives": [-1.0, -1.0],
            "is_feasible": True,
            "metrics": {
                "elc": 10.0, "cfc": 5, "transitions": 12,
                "bpmn_elc": 40.0, "bpmn_cfc_yinyang": 10, "bpmn_flows": 45, "bpmn_nodes": 35,
            },
            "familiarity": {"mode": "yinyang_bpmn", "status": "computed", "classification": "GOOD"},
        }
        payload = select_weighted_model(
            experiment=experiment,
            solutions=[good, too_large],
            raw_weights={"fitness": 50, "precision": 50},
            scope="pareto",
        )
        self.assertEqual(1, payload["candidate_count"])
        self.assertEqual(1, payload["selected_solution_id"])

    def test_select_weighted_model_evaluates_legacy_v1_yinyang_against_bpmn_metrics(self):
        from familiarity import LEGACY_YINYANG_RULE

        experiment = {
            "experiment_id": "exp-legacy-v1",
            "metrics": ["fitness", "precision"],
            "constraints": [LEGACY_YINYANG_RULE, {"metric": "places", "operator": "<=", "value": 20}],
        }
        # Regression for issue #21: Petri elc=289.96 > 137.5, but BPMN elc=43.06 <= 137.5.
        valid_bpmn = {
            "solution_id": 10,
            "objectives": [-0.88, -0.85],
            "is_feasible": True,
            "metrics": {"elc": 289.96, "cfc": 20.0, "transitions": 40.0, "places": 12.0},
            "familiarity": {
                "mode": "yinyang_bpmn",
                "status": "computed",
                "classification": "GOOD",
                "metrics": {"elc": 43.06, "cfc": 10, "t": 25},
            },
        }
        # Fails BPMN Yin Yang even though Petri elc=50 <= 137.5.
        bad_bpmn = {
            "solution_id": 11,
            "objectives": [-0.99, -0.99],
            "is_feasible": True,
            "metrics": {"elc": 50.0, "cfc": 2.0, "transitions": 10.0, "places": 8.0},
            "familiarity": {
                "mode": "yinyang_bpmn",
                "status": "computed",
                "classification": "BAD",
                "metrics": {"elc": 160.0, "cfc": 10, "t": 200},
            },
        }
        # Passes BPMN Yin Yang, but fails the additional Petri constraint (places > 20).
        fails_petri = {
            "solution_id": 12,
            "objectives": [-0.95, -0.95],
            "is_feasible": True,
            "metrics": {"elc": 100.0, "cfc": 2.0, "transitions": 10.0, "places": 25.0},
            "familiarity": {
                "mode": "yinyang_bpmn",
                "status": "computed",
                "classification": "GOOD",
                "metrics": {"elc": 20.0, "cfc": 2, "t": 10},
            },
        }
        # Failed familiarity status must be excluded even if Petri metrics look good.
        failed_fam = {
            "solution_id": 13,
            "objectives": [-0.98, -0.98],
            "is_feasible": True,
            "metrics": {"elc": 10.0, "cfc": 1.0, "transitions": 5.0, "places": 4.0},
            "familiarity": {"mode": "yinyang_bpmn", "status": "error", "classification": None},
        }
        payload = select_weighted_model(
            experiment=experiment,
            solutions=[valid_bpmn, bad_bpmn, fails_petri, failed_fam],
            raw_weights={"fitness": 50, "precision": 50},
            scope="pareto",
        )
        self.assertEqual(1, payload["candidate_count"])
        self.assertEqual(10, payload["selected_solution_id"])


if __name__ == "__main__":
    unittest.main()
