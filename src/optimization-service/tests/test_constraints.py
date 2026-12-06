import math
import itertools
import unittest


import test_support  # Configure isolation before importing application modules.

from constraints import (
    BPMN_METRICS,
    PETRI_METRICS,
    SUPPORTED_METRICS,
    collect_required_metrics,
    evaluate_constraints,
    is_feasible_constraint_values,
    normalize_constraints,
    normalize_metric_names,
    split_required_metrics,
    summarize_constraints,
)


class ConstraintsTest(unittest.TestCase):
    def test_normalize_metric_names_deduplicates(self):
        metrics = normalize_metric_names(["fitness", "precision", "fitness"])
        self.assertEqual(["fitness", "precision"], metrics)

    def test_normalize_constraints_accepts_all_supported_operators(self):
        constraints = normalize_constraints(
            [
                {"metric": "fitness", "operator": ">=", "value": 0.7},
                {"metric": "places", "operator": "<=", "value": 10},
                {"metric": "precision", "operator": ">", "value": 0.5},
                {"metric": "arcs", "operator": "<", "value": 20},
                {"metric": "simplicity", "operator": "==", "value": 0.3},
            ]
        )
        self.assertEqual(5, len(constraints))

    def test_collect_required_metrics_includes_constraint_metrics(self):
        required = collect_required_metrics(
            ["fitness", "precision"],
            [{"metric": "places", "operator": "<=", "value": 25.0}],
        )
        self.assertEqual(["fitness", "precision", "places"], required)

    def test_evaluate_constraints_returns_non_negative_for_satisfied(self):
        values = evaluate_constraints(
            {"fitness": 0.9, "places": 10.0},
            [
                {"metric": "fitness", "operator": ">=", "value": 0.8},
                {"metric": "places", "operator": "<=", "value": 12.0},
            ],
        )
        self.assertTrue(is_feasible_constraint_values(values))

    def test_evaluate_constraints_returns_negative_for_violations(self):
        values = evaluate_constraints(
            {"fitness": 0.7, "places": 15.0},
            [
                {"metric": "fitness", "operator": ">=", "value": 0.8},
                {"metric": "places", "operator": "<=", "value": 12.0},
            ],
        )
        self.assertEqual(2, len(values))
        self.assertLess(values[0], 0.0)
        self.assertLess(values[1], 0.0)

    def test_equality_tolerance_accepts_boundary_and_rejects_adjacent_outside(self):
        tolerance = 1e-9
        rule = [{"metric": "fitness", "operator": "==", "value": 0}]
        for value in (0, tolerance, -tolerance, math.nextafter(tolerance, 0)):
            with self.subTest(value=value):
                self.assertTrue(is_feasible_constraint_values(evaluate_constraints({"fitness": value}, rule)))
        for value in (math.nextafter(tolerance, math.inf), math.nextafter(-tolerance, -math.inf)):
            with self.subTest(value=value):
                self.assertLess(evaluate_constraints({"fitness": value}, rule)[0], 0)
        self.assertEqual([0.], evaluate_constraints({"fitness": .01}, rule, equality_tolerance=.01))

    def test_extreme_finite_margins_keep_sign_without_json_infinity(self):
        for operator, expected_sign in ((">=", 1), ("<=", -1), ("==", -1)):
            with self.subTest(operator=operator):
                margin = evaluate_constraints({"fitness": 1e308}, [
                    {"metric": "fitness", "operator": operator, "value": -1e308}
                ])[0]
                self.assertTrue(math.isfinite(margin))
                self.assertEqual(expected_sign, math.copysign(1, margin))

    def test_tree_limits_accept_exact_boundary_and_reject_one_more(self):
        leaf = {"metric": "fitness", "operator": ">=", "value": 0}
        deepest = leaf
        for _ in range(7): deepest = {"all": [deepest]}
        self.assertEqual([deepest], normalize_constraints([deepest]))
        with self.assertRaises(ValueError): normalize_constraints([{"all": [deepest]}])
        leaves = [{**leaf, "value": index} for index in range(256)]
        self.assertEqual(256, len(normalize_constraints(leaves)))
        with self.assertRaises(ValueError): normalize_constraints(leaves + [{**leaf, "value": 256}])


class CompoundConstraintsTest(unittest.TestCase):
    familiarity = [{"any": [
        {"metric": "elc", "operator": "<=", "value": 137.5},
        {"all": [
            {"metric": "cfc", "operator": ">", "value": 69},
            {"metric": "transitions", "operator": "<=", "value": 178},
        ]},
    ]}]

    def test_familiarity_boundaries_and_adjacent_values(self):
        rules = normalize_constraints(self.familiarity)
        points = [[0., math.nextafter(t, -math.inf), t, math.nextafter(t, math.inf), 2*t]
                  for t in (137.5, 69., 178.)]
        for elc, cfc, transitions in itertools.product(*points):
            expected = elc <= 137.5 or (cfc > 69 and transitions <= 178)
            metrics = dict(elc=elc, cfc=cfc, transitions=transitions)
            with self.subTest(**metrics):
                margins = evaluate_constraints(metrics, rules)
                self.assertEqual(1, len(margins))
                self.assertEqual(expected, is_feasible_constraint_values(margins))

    def test_required_metrics_and_description_traverse_all_branches(self):
        self.assertEqual(['fitness', 'elc', 'cfc', 'transitions'], collect_required_metrics(['fitness'], self.familiarity))
        self.assertEqual('(elc<=137.5 OR (cfc>69 AND transitions<=178))', summarize_constraints(self.familiarity))

    def test_normalization_deduplicates_and_preserves_tree(self):
        duplicate = {'any': [self.familiarity[0], self.familiarity[0]]}
        self.assertEqual([{'any': normalize_constraints(self.familiarity)}], normalize_constraints([duplicate, duplicate]))

    def test_bad_or_unbounded_groups_are_rejected(self):
        for node in ({'any': []}, {'all': None}, {'any': {}}, {'all': [], 'any': []},
                     {'any': self.familiarity, 'metric': 'elc'}, {'unknown': []},
                     {'metric': 'elc', 'operator': '<', 'value': 5, 'any': []}):
            with self.subTest(node=node), self.assertRaises(ValueError):
                normalize_constraints([node])
        deep = self.familiarity[0]
        for _ in range(9): deep = {'all': [deep]}
        with self.assertRaises(ValueError): normalize_constraints([deep])
        with self.assertRaises(ValueError): normalize_constraints(self.familiarity * 256)

    def test_missing_metric_in_otherwise_passing_or_is_not_masked(self):
        for missing in (None, math.nan, math.inf, 'not a number'):
            values = {'elc': 0, 'cfc': missing, 'transitions': 1}
            self.assertLess(evaluate_constraints(values, self.familiarity)[0], 0)

    def test_group_margins_use_fixed_scales_and_flat_rules_stay_raw(self):
        leaves = [{'metric': 'elc', 'operator': '<=', 'value': 100},
                  {'metric': 'transitions', 'operator': '<=', 'value': 10}]
        metrics = {'elc': 150, 'transitions': 20}
        self.assertEqual([-50, -10], evaluate_constraints(metrics, leaves))
        self.assertEqual([-.5], evaluate_constraints(metrics, [{'any': leaves}]))
        self.assertEqual([-1.], evaluate_constraints(metrics, [{'all': leaves}]))

    def test_scaling_preserves_subnormal_violation(self):
        leaf = {'metric': 'elc', 'operator': '<=', 'value': 0}
        self.assertLess(evaluate_constraints({'elc': math.ulp(0.)}, [{'any': [leaf]}])[0], 0)

    def test_petri_and_bpmn_metric_namespaces_are_disjoint(self):
        self.assertFalse(PETRI_METRICS & BPMN_METRICS)
        self.assertEqual(PETRI_METRICS | BPMN_METRICS, SUPPORTED_METRICS)
        with self.assertRaisesRegex(ValueError, "unsupported metric: bpmn_nodes"):
            normalize_metric_names(["fitness", "bpmn_nodes"])
        self.assertEqual(
            ["fitness", "bpmn_nodes"],
            normalize_metric_names(["fitness", "bpmn_nodes"], allow_bpmn=True),
        )
        rules = normalize_constraints([
            {"metric": "places", "operator": "<=", "value": 20},
            {"metric": "bpmn_nodes", "operator": "<=", "value": 31},
        ])
        required = collect_required_metrics(["fitness"], rules)
        petri_only, bpmn_only = split_required_metrics(required)
        self.assertEqual(["fitness", "places"], petri_only)
        self.assertEqual(["bpmn_nodes"], bpmn_only)


if __name__ == "__main__":
    unittest.main()
